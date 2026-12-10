package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

// Спільна логіка видалення для батьківського та виховательського сценаріїв.
// Різниця між ними залишається лише в перевірці/методі видалення в Database.
private suspend fun removeChildAndSync(
    client: HttpClient,
    token: String,
    database: Database,
    date: java.time.LocalDate,
    childId: Long,
    actor: String,
    notificationChatId: Long?,
    remove: () -> Boolean
) {
    val childName = database.getChildren(date).find { it.id == childId }?.name
    if (!remove()) return

    if (childName != null) {
        database.recordActivity(date, "REMOVE", childName, actor)
    }

    // Спроба оновити збережене повідомлення групи та незалежно від цього —
    // особисті списки вихователів. Нове повідомлення зі списком не створюється.
    syncChangedList(client, token, database, date)

    if (notificationChatId != null && childName != null) {
        sendMessage(
            client, token, notificationChatId,
            "➖ Видалено зі списку: $childName"
        )
    }
}

// Обробка натискання inline-кнопок
internal suspend fun handleCallback(
    client: HttpClient,
    token: String,
    database: Database,
    callback: JsonObject,
    adminId: Long
) {
    val callbackId = callback["id"]?.jsonPrimitive?.content ?: return
    val data = callback["data"]?.jsonPrimitive?.content ?: return
    val message = callback["message"]?.jsonObject ?: return
    val chatId = message["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.long ?: return
    val messageId = message["message_id"]?.jsonPrimitive?.long ?: return
    val userId = callback["from"]?.jsonObject?.get("id")?.jsonPrimitive?.long ?: return
    val date = today()
    val actor = actorLabel(callback["from"]?.jsonObject, userId)
    answerCallback(client, token, callbackId)

    // Редагування після закриття доступне лише адміністратору та /setrecipient.
    if (data.startsWith("edu_")) {
        if (!isEducator(userId, database, adminId) || chatId != userId) {
            sendMessage(client, token, chatId, "Ця дія доступна лише вихователям.")
            return
        }
        if (data != "edu_add_cancel" && !isEducatorEditingAllowed(date, database)) {
            sendMessage(client, token, chatId, "Час редагування списку завершено.")
            updateEducatorMessages(client, token, database, date)
            return
        }
        when {
            data == "edu_add" -> {
                beginAdd(client, token, chatId, userId, flow = AddFlow.EDUCATOR_PRIVATE)
            }

            data == "edu_add_cancel" -> {
                cancelAdd(client, token, chatId, userId)
            }

            data == "edu_del_open" || data.startsWith("edu_del_page:") -> {
                val children = sortChildren(database.getChildren(date))
                val page =
                    if (data.startsWith("edu_del_page:")) data.substringAfter(":").toIntOrNull()
                        ?: 0 else 0
                val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
                val safePage = page.coerceIn(0, pageCount - 1)
                val subset = children.drop(safePage * DELETE_PAGE_SIZE).take(DELETE_PAGE_SIZE)
                val keyboard = buildJsonArray {
                    subset.chunked(2).forEach { pair ->
                        add(buildJsonArray {
                            pair.forEach { child ->
                                add(buildJsonObject {
                                    put("text", child.name); put(
                                    "callback_data",
                                    "edu_del_pick:${child.id}"
                                )
                                })
                            }
                        })
                    }
                    if (pageCount > 1) add(buildJsonArray {
                        if (safePage > 0) add(buildJsonObject {
                            put(
                                "text",
                                "⬅️"
                            ); put("callback_data", "edu_del_page:${safePage - 1}")
                        })
                        add(buildJsonObject {
                            put(
                                "text",
                                "${safePage + 1}/$pageCount"
                            ); put("callback_data", "edu_del_page:$safePage")
                        })
                        if (safePage < pageCount - 1) add(buildJsonObject {
                            put(
                                "text",
                                "➡️"
                            ); put("callback_data", "edu_del_page:${safePage + 1}")
                        })
                    })
                    add(buildJsonArray {
                        add(buildJsonObject {
                            put(
                                "text",
                                "↩️ Назад"
                            ); put("callback_data", "edu_del_back")
                        })
                    })
                }
                editMessage(
                    client, token, chatId, messageId,
                    if (children.isEmpty()) "У списку поки немає дітей." else "Оберіть дитину для видалення (${children.size}):\nСторінка ${safePage + 1} з $pageCount",
                    buildJsonObject { put("inline_keyboard", keyboard) }.toString()
                )
            }

            data.startsWith("edu_del_pick:") -> {
                val childId = data.substringAfter(":").toLongOrNull() ?: return
                val child = database.getChildren(date).find { it.id == childId } ?: return
                val keyboard = buildJsonObject {
                    put("inline_keyboard", buildJsonArray {
                        add(buildJsonArray {
                            add(buildJsonObject {
                                put("text", "Так, видалити"); put(
                                "callback_data",
                                "edu_del_confirm:$childId"
                            )
                            })
                            add(buildJsonObject {
                                put("text", "Скасувати"); put(
                                "callback_data",
                                "edu_del_open"
                            )
                            })
                        })
                    })
                }.toString()
                editMessage(client, token, chatId, messageId, "Видалити ${child.name}?", keyboard)
            }

            data.startsWith("edu_del_confirm:") -> {
                val childId = data.substringAfter(":").toLongOrNull() ?: return
                removeChildAndSync(
                    client, token, database, date, childId, actor,
                    notificationChatId = database.getTargetChatId(),
                    remove = { database.removeChildAfterClose(date, childId) }
                )
            }

            data == "edu_del_back" -> {
                editMessage(
                    client, token, chatId, messageId, renderEducatorList(date, database),
                    createEducatorKeyboard(
                        database.getChildren(date),
                        isEducatorEditingAllowed(date, database)
                    )
                )
            }

            data == "edu_finalize" -> {
                finalizeEducatorEditing(client, token, database, date)
            }
        }
        return
    }

    // Скасування доступне навіть після закриття списку.
    if (data == "add_cancel") {
        cancelAdd(client, token, chatId, userId)
        return
    }

    // Спільні кнопки групи однакові для батьків і вихователя;
// працюють до часу закриття голосування.
    if (
        database.getListStatus(date)?.startsWith("OPEN |") != true ||
        !botNow().toLocalTime().isBefore(database.getCloseTime())
    ) {
        sendMessage(
            client,
            token,
            chatId,
            "Голосування вже завершено. Зміни більше не приймаються."
        )
        return
    }

    when {
        data == "add" -> {
            beginAdd(client, token, chatId, userId, flow = AddFlow.GROUP)
        }

        data == "del_open" -> showDeleteMenu(client, token, database, chatId, messageId)
        data.startsWith("del_page:") -> showDeleteMenu(
            client, token, database, chatId, messageId,
            data.substringAfter(":").toIntOrNull() ?: 0
        )

        data.startsWith("del_pick:") -> {
            val childId = data.substringAfter(":").toLongOrNull() ?: return
            val child = database.getChildren(date).find { it.id == childId } ?: return
            editMessage(
                client,
                token,
                chatId,
                messageId,
                "Ви впевнені, що хочете видалити ${child.name}?",
                createConfirmationKeyboard(childId)
            )
        }

        data.startsWith("del_confirm:") -> {
            val childId = data.substringAfter(":").toLongOrNull() ?: return
            removeChildAndSync(
                client, token, database, date, childId, actor,
                notificationChatId = database.getTargetChatId() ?: chatId,
                remove = { database.removeChild(date, childId) }
            )
        }

        data == "del_cancel" -> showDeleteMenu(client, token, database, chatId, messageId)
        data == "del_back" -> updateListMessage(client, token, database, date)
    }
}
