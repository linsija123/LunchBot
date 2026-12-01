package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Клавіатура основного списку — без окремих кнопок біля кожної дитини
internal fun createListKeyboard(
    children: List<ChildEntry>,
    closed: Boolean
): String {
    val rows = buildJsonArray {
        if (!closed) {
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "➕ Додати дитину")
                    put("callback_data", "add")
                })
            })
            if (children.isNotEmpty()) {
                add(buildJsonArray {
                    add(buildJsonObject {
                        put("text", "🗑 Видалити дитину")
                        put("callback_data", "del_open")
                    })
                })
            }
        }
    }

    return buildJsonObject {
        put("inline_keyboard", rows)
    }.toString()
}

internal const val DELETE_PAGE_SIZE = 8

// Окреме меню вибору дитини для видалення
internal fun createDeleteKeyboard(
    children: List<ChildEntry>,
    page: Int
): String {
    val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
    val safePage = page.coerceIn(0, pageCount - 1)
    val pageChildren = children.drop(safePage * DELETE_PAGE_SIZE).take(DELETE_PAGE_SIZE)

    val rows = buildJsonArray {
        pageChildren.chunked(2).forEach { pair ->
            add(buildJsonArray {
                pair.forEach { child ->
                    add(buildJsonObject {
                        put("text", child.name)
                        put("callback_data", "del_pick:${child.id}")
                    })
                }
            })
        }

        if (pageCount > 1) {
            add(buildJsonArray {
                if (safePage > 0) {
                    add(buildJsonObject {
                        put("text", "⬅️")
                        put("callback_data", "del_page:${safePage - 1}")
                    })
                }
                add(buildJsonObject {
                    put("text", "${safePage + 1}/$pageCount")
                    put("callback_data", "del_page:$safePage")
                })
                if (safePage < pageCount - 1) {
                    add(buildJsonObject {
                        put("text", "➡️")
                        put("callback_data", "del_page:${safePage + 1}")
                    })
                }
            })
        }

        add(buildJsonArray {
            add(buildJsonObject {
                put("text", "↩️ Назад")
                put("callback_data", "del_back")
            })
        })
    }

    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}

internal suspend fun showDeleteMenu(
    client: HttpClient,
    token: String,
    database: Database,
    chatId: Long,
    messageId: Long,
    page: Int = 0
) {
    val children = sortChildren(database.getChildren(today()))
    val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
    val safePage = page.coerceIn(0, pageCount - 1)

    val text = if (children.isEmpty()) {
        "У списку поки немає дітей."
    } else {
        "Оберіть дитину для видалення (${children.size}):\nСторінка ${safePage + 1} з $pageCount"
    }

    editMessage(
        client, token, chatId, messageId, text,
        createDeleteKeyboard(children, safePage)
    )
}

// Клавіатура підтвердження видалення
internal fun createConfirmationKeyboard(childId: Long): String {
    val rows = buildJsonArray {
        add(buildJsonArray {
            add(buildJsonObject {
                put("text", "Так, видалити")
                put("callback_data", "del_confirm:$childId")
            })
            add(buildJsonObject {
                put("text", "Скасувати")
                put("callback_data", "del_cancel")
            })
        })
    }
    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}

// Клавіатура приватного списку вихователя
internal fun createEducatorKeyboard(children: List<ChildEntry>, editable: Boolean): String {
    val rows = buildJsonArray {
        if (editable) {
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "➕ Додати дитину")
                    put("callback_data", "edu_add")
                })
            })
            if (children.isNotEmpty()) {
                add(buildJsonArray {
                    add(buildJsonObject {
                        put("text", "🗑 Видалити дитину")
                        put("callback_data", "edu_del_open")
                    })
                })
            }
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "✅ Підтвердити список")
                    put("callback_data", "edu_finalize")
                })
            })
        }
    }
    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}
