package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

// Обробка звичайних повідомлень
internal suspend fun handleMessage(
    client: HttpClient,
    token: String,
    database: Database,
    message: JsonObject,
    adminId: Long
) {
    val chatId = message["chat"]
        ?.jsonObject
        ?.get("id")
        ?.jsonPrimitive
        ?.long ?: return

    val fromId = message["from"]
        ?.jsonObject
        ?.get("id")
        ?.jsonPrimitive
        ?.long

    val text = message["text"]
        ?.jsonPrimitive
        ?.content ?: return

    val actor = actorLabel(message["from"]?.jsonObject, fromId)

    val date = today()

    val repliedMessageId = message["reply_to_message"]
        ?.jsonObject
        ?.get("message_id")
        ?.jsonPrimitive
        ?.long

    // Ім’я приймається окремим повідомленням — Reply до запиту не потрібен.
    if (fromId != null) {
        val pending = pendingAdds[fromId]
        if (pending != null && pending.chatId == chatId && !text.startsWith("/")) {
            val parsed = parseChildNames(text)
            val names = parsed.names
            if (names == null) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "${parsed.error ?: "Не вдалося розпізнати імена."} Запит ще активний — можете спробувати знову."
                )
                return
            }

            if (pendingAdds.remove(fromId, pending)) {
                addTimeoutJobs.remove(fromId)?.cancel()
                val beforeNames = database.getChildren(date).map { it.name }.toSet()
                val added = when (pending.flow) {
                    AddFlow.GROUP -> {
                        // У груповому чаті батьки та вихователь мають однакові права до часу закриття.
                        if (isGroupListEditingAllowed(date, database)) {
                            database.addChildren(date, names, cleanupHistory = testDateTime == null)
                        } else 0
                    }

                    AddFlow.EDUCATOR_PRIVATE -> {
                        if (isEducator(fromId, database, adminId) && isEducatorEditingAllowed(
                                date,
                                database
                            )
                        ) {
                            database.addChildrenAfterClose(date, names)
                        } else 0
                    }
                }

                val actuallyAdded = if (added > 0) {
                    database.getChildren(date)
                        .map { it.name }
                        .filter { it !in beforeNames }
                } else {
                    emptyList()
                }

                if (added > 0) {
                    actuallyAdded.forEach {
                        database.recordActivity(date, "ADD", it, actor)
                    }
                    // Якщо повідомлення в батьківській групі не знайдено або Telegram
                    // не дозволив його редагувати, нове повідомлення зі списком не створюємо.
                    // Особисті списки вихователів усе одно синхронізуємо.
                    syncChangedList(client, token, database, date)
                }
                val resultText = when {
                    added > 0 -> "✅ Додано: ${actuallyAdded.joinToString(", ")}."
                    pending.flow == AddFlow.EDUCATOR_PRIVATE && !isEducatorEditingAllowed(
                        date,
                        database
                    ) -> "Час редагування списку завершено. Зміни не внесено."

                    pending.flow == AddFlow.GROUP && !isGroupListEditingAllowed(
                        date,
                        database
                    ) -> "Голосування вже завершено. Зміни не внесено."

                    else -> {
                        val alreadyExists = names.filter { name ->
                            database.getChildren(date).any { child ->
                                child.name.equals(name, ignoreCase = true)
                            }
                        }

                        if (alreadyExists.isNotEmpty()) {
                            "ℹ️ ${alreadyExists.joinToString(", ")} вже є у списку. Повторно додавати не потрібно."
                        } else {
                            "Не вдалося додати дітей до списку. Зміни не внесено."
                        }
                    }
                }
                editMessage(
                    client,
                    token,
                    chatId,
                    pending.promptMessageId,
                    resultText,
                    "{\"inline_keyboard\":[]}"
                )
                return
            }
        }
    }

    // Відповідь на запит початкового списку (адміністраторська команда).
    val replyText = message["reply_to_message"]
        ?.jsonObject
        ?.get("text")
        ?.jsonPrimitive
        ?.content

    if (
        replyText?.startsWith(DEFAULT_PROMPT) == true &&
        fromId == adminId &&
        pendingDefault.containsKey(adminId)
    ) {
        val names = text
            .split("\n", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val count = database.setDefaultChildren(names)
        pendingDefault.remove(adminId)

        sendMessage(
            client,
            token,
            chatId,
            "Початковий список збережено. Дітей: $count."
        )
        return
    }

    val command = text
        .substringBefore(" ")
        .substringBefore("@")

    when (command) {

        "/start" -> {
            sendMessage(
                client,
                token,
                chatId,
                """
                Вітаю! Я LunchBot.

                Допомагаю формувати щоденний список дітей на обід.

                Для перегляду списку використовуйте /list.
                """.trimIndent()
            )
        }

        "/log" -> {
            if (fromId != adminId) {
                sendMessage(client, token, chatId, "Ця команда доступна лише адміністратору.")
                return
            }
            if (isGroupChat(message)) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Надішліть команду /log в особистому чаті з ботом."
                )
                return
            }

            val entries = database.getRecentActivity(20)
            val logText = if (entries.isEmpty()) {
                "Журнал поки порожній. Дії з додавання та видалення дітей з’являтимуться тут."
            } else {
                "📋 Останні ${entries.size} дій LunchBot:\n\n" + entries.joinToString("\n") { entry ->
                    val icon = if (entry.action == "ADD") "➕" else "➖"
                    val actionText = if (entry.action == "ADD") "додано" else "видалено"
                    "$icon ${entry.occurredAt} — $actionText: ${entry.childName}\n   Хто: ${entry.actor}"
                }
            }
            sendMessage(client, token, chatId, logText)
        }

        "/list" -> {
            showList(
                client,
                token,
                database,
                chatId,
                isGroupChat(message)
            )
        }

        "/testtime" -> {
            if (fromId != adminId) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (isGroupChat(message)) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Надішліть команду /testtime в особистому чаті з ботом."
                )
                return
            }

            val testTimeText = text.substringAfter(" ", "").trim()

            if (testTimeText.isBlank()) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Вкажіть дату й час у форматі: /testtime 2026-11-24 07:00"
                )
                return
            }

            try {
                val parsed = LocalDateTime.parse(
                    testTimeText,
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                )
                testDateTime = parsed

                sendMessage(
                    client,
                    token,
                    chatId,
                    "⏱ Тестовий час встановлено: ${parsed.format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))} (Europe/Tirane). Розклад перевіриться в наступному циклі."
                )
            } catch (_: DateTimeParseException) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Не вдалося розпізнати дату. Формат: /testtime 2026-11-24 07:00"
                )
            }
        }

        "/realtime" -> {
            if (fromId != adminId) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (isGroupChat(message)) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Надішліть команду /realtime в особистому чаті з ботом."
                )
                return
            }

            testDateTime = null

            sendMessage(
                client,
                token,
                chatId,
                "▶ Повернув реальний час: ${botNow().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))} (Europe/Tirane)."
            )
        }

        "/setdefault" -> {
            if (fromId != adminId) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (!isGroupChat(message)) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Виконайте цю команду в груповому чаті."
                )
                return
            }

            database.setTargetChatId(chatId)
            pendingDefault[adminId] = chatId

            sendMessage(
                client,
                token,
                chatId,
                "$DEFAULT_PROMPT Відповідайте на це повідомлення."
            )
        }

        "/settime" -> {
            if (fromId != adminId) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (isGroupChat(message)) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Надішліть команду /settime в особистому чаті з ботом."
                )
                return
            }

            val parts = text.trim().split(Regex("\\s+"))
            if (parts.size != 3) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Формат: /settime 07:30 09:15\nПерше значення — час публікації, друге — час закриття."
                )
                return
            }

            try {
                val startTime = LocalTime.parse(parts[1])
                val closeTime = LocalTime.parse(parts[2])

                if (!closeTime.isAfter(startTime)) {
                    sendMessage(
                        client,
                        token,
                        chatId,
                        "Час закриття має бути пізніше за час публікації."
                    )
                    return
                }

                database.setScheduleTimes(startTime, closeTime)
                sendMessage(
                    client,
                    token,
                    chatId,
                    "✅ Розклад оновлено. Публікація: ${
                        startTime.format(
                            DateTimeFormatter.ofPattern(
                                "HH:mm"
                            )
                        )
                    }, закриття: ${closeTime.format(DateTimeFormatter.ofPattern("HH:mm"))} (Europe/Tirane)."
                )
            } catch (_: DateTimeParseException) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Не вдалося розпізнати час. Використовуйте формат HH:mm, наприклад: /settime 07:30 09:15."
                )
            }
        }

        "/setrecipient" -> {
            if (fromId != adminId) {
                sendMessage(client, token, chatId, "Ця команда доступна лише адміністратору.")
                return
            }

            if (isGroupChat(message)) {
                sendMessage(client, token, chatId, "Надішліть команду в особистому чаті з ботом.")
                return
            }

            val rawIds = text.substringAfter(" ", "").trim()
            val idParts = rawIds.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }
            val recipientIds = idParts.mapNotNull { it.toLongOrNull() }

            if (idParts.isEmpty() || recipientIds.size != idParts.size || recipientIds.any { it <= 0L }) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Вкажіть один або кілька додатних Telegram ID. Приклад: /setrecipient 123456789 987654321"
                )
                return
            }

            val addedCount = database.addAdditionalRecipients(recipientIds)
            val recipients = database.getAdditionalRecipients()

            sendMessage(
                client,
                token,
                chatId,
                "Додано отримувачів: $addedCount. Загалом отримувачів: ${recipients.size}.\nID: ${
                    recipients.joinToString(
                        ", "
                    )
                }"
            )
        }

        "/clearrecipients", "/clearrecipient" -> {
            if (fromId != adminId) {
                sendMessage(client, token, chatId, "Ця команда доступна лише адміністратору.")
                return
            }

            if (isGroupChat(message)) {
                sendMessage(client, token, chatId, "Надішліть команду в особистому чаті з ботом.")
                return
            }

            val removedCount = database.clearAdditionalRecipients()
            sendMessage(
                client,
                token,
                chatId,
                "Список додаткових отримувачів очищено. Видалено: $removedCount."
            )
        }

        "/delete" -> {
            if (fromId != adminId) return

            if (repliedMessageId == null) {
                sendMessage(
                    client,
                    token,
                    chatId,
                    "Відповідайте командою /delete на повідомлення, яке потрібно видалити."
                )
                return
            }

            telegramRequest(
                client,
                token,
                "deleteMessage",
                mapOf(
                    "chat_id" to chatId.toString(),
                    "message_id" to repliedMessageId.toString()
                )
            )
        }

        "/pause" -> {
            if (fromId != adminId) return

            database.setPaused(true)

            sendMessage(
                client,
                token,
                chatId,
                "⏸ Роботу бота призупинено. Розклад і списки збережено."
            )
        }

        "/resume" -> {
            if (fromId != adminId) return

            database.setPaused(false)

            sendMessage(
                client,
                token,
                chatId,
                "▶ Роботу бота відновлено."
            )

            processSchedule(
                client,
                token,
                database,
                adminId
            )
        }

        "/status" -> {
            if (fromId != adminId) return

            val paused = database.isPaused()
            val count = database.getChildrenCount(date)
            val status = database.getListDisplayStatus(date) ?: "NOT_CREATED"
            val startTime = database.getStartTime()
            val closeTime = database.getCloseTime()

            sendMessage(
                client,
                token,
                chatId,
                """
                📊 Статус LunchBot

                Стан: ${if (paused) "Призупинено" else "Працює"}
                Список: $status
                Дітей сьогодні: $count
                Час: ${botNow().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))}
                Режим часу: ${if (testDateTime != null) "Тестовий" else "Реальний"}
                Публікація: ${startTime.format(DateTimeFormatter.ofPattern("HH:mm"))}
                Закриття: ${closeTime.format(DateTimeFormatter.ofPattern("HH:mm"))}
                Часовий пояс: Europe/Tirane
                """.trimIndent()
            )
        }

        "/holidays" -> {
            if (fromId != adminId) {
                sendMessage(
                    client, token, chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (isGroupChat(message)) {
                sendMessage(
                    client, token, chatId,
                    "Надішліть команду /holidays в особистому чаті з ботом."
                )
                return
            }

            val rawDate = text.substringAfter(" ", "").trim()

            if (rawDate.isBlank()) {
                sendMessage(
                    client, token, chatId,
                    "Формат команди: /holidays 01.01.2027"
                )
                return
            }

            val holidayDate = try {
                LocalDate.parse(
                    rawDate,
                    DateTimeFormatter.ofPattern("dd.MM.uuuu")
                )
            } catch (_: DateTimeParseException) {
                sendMessage(
                    client, token, chatId,
                    "Не вдалося розпізнати дату. Формат: /holidays 01.01.2027"
                )
                return
            }

            if (holidayDate.isBefore(date)) {
                sendMessage(
                    client, token, chatId,
                    "Дата завершення канікул не може бути в минулому."
                )
                return
            }

            database.setHolidaysUntil(holidayDate)

            sendMessage(
                client,
                token,
                chatId,
                """
        🏖 Бот іде на канікули!

        Розсилку обідніх списків призупинено.
        Нагадую заповнити списки на обід ${holidayDate.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}.
        """.trimIndent()
            )
        }

        "/stopholidays" -> {
            if (fromId != adminId) {
                sendMessage(
                    client, token, chatId,
                    "Ця команда доступна лише адміністратору."
                )
                return
            }

            if (isGroupChat(message)) {
                sendMessage(
                    client, token, chatId,
                    "Надішліть команду /stopholidays в особистому чаті з ботом."
                )
                return
            }

            if (database.getHolidaysUntil() == null) {
                sendMessage(
                    client, token, chatId,
                    "Бот зараз не перебуває на канікулах."
                )
                return
            }

            database.stopHolidays()

            sendMessage(
                client,
                token,
                chatId,
                """
        ▶ Канікули завершено достроково!
        Звичайний розклад обідніх списків відновлено.
        """.trimIndent()
            )

            processSchedule(client, token, database, adminId)
        }
    }
}
