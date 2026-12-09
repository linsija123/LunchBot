package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.time.LocalDate
import java.time.format.DateTimeFormatter

// Формування тексту списку
internal fun renderList(
    date: LocalDate,
    database: Database
): String {
    val children = sortChildren(database.getChildren(date))
    val closed = database.getListStatus(date) == "CLOSED"

    val childrenText = if (children.isEmpty()) {
        "Поки що дітей у списку немає."
    } else {
        children.mapIndexed { index, child ->
            "${index + 1}. ${child.name}"
        }.joinToString("\n")
    }

    return buildString {
        appendLine("🍽 Список дітей на обід")
        appendLine("📅 ${date.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}")
        appendLine()

        if (!closed) {
            appendLine(
                "✏️ Зміни до списку можна вносити до ${
                    database.getCloseTime().format(DateTimeFormatter.ofPattern("HH:mm"))
                }. Після цього список буде закрито, а обід замовлено."
            )
            appendLine()
        }

        appendLine(childrenText)
        appendLine()
        appendLine("👥 Усього дітей: ${children.size}")

        if (closed) {
            appendLine()
            append("🔒 Голосування завершено")
        }
    }
}

// Оновлення основного повідомлення
internal suspend fun updateListMessage(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate
) {
    val savedMessage = database.getTelegramMessage(date) ?: return

    val children = sortChildren(database.getChildren(date))
    val closed = database.getListStatus(date) == "CLOSED"

    editMessage(
        client = client,
        token = token,
        chatId = savedMessage.first,
        messageId = savedMessage.second,
        text = renderList(date, database),
        replyMarkup = createListKeyboard(children, closed)
    )
}


// Синхронізація після будь-якої успішної зміни: групове повідомлення
// редагуємо лише за наявності збереженого message_id; нове не створюємо.
// Помилка редагування в групі не повинна заважати оновленню вихователів.
internal suspend fun syncChangedList(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate
) {
    try {
        updateListMessage(client, token, database, date)
    } catch (e: Exception) {
        println("Could not update parent group list: ${e.message}")
    }

    try {
        updateEducatorMessages(client, token, database, date)
    } catch (e: Exception) {
        println("Could not update educator lists: ${e.message}")
    }
}

// Створення або відкриття списку вручну
internal suspend fun showList(
    client: HttpClient,
    token: String,
    database: Database,
    chatId: Long,
    groupChat: Boolean
) {
    val date = today()

    if (isWeekend(date)) {
        sendMessage(
            client,
            token,
            chatId,
            "Сьогодні вихідний. Список на обід не створюється."
        )
        return
    }

    if (groupChat) {
        database.setTargetChatId(chatId)
    }

    database.createDailyList(date, cleanupHistory = testDateTime == null)

    // Після встановленого часу закриття список одразу закривається
    if (!botNow().toLocalTime().isBefore(database.getCloseTime())) {
        database.closeDailyList(date)
    }

    val savedMessage = database.getTelegramMessage(date)

    if (savedMessage != null && savedMessage.first == chatId) {
        updateListMessage(client, token, database, date)
        return
    }

    val children = sortChildren(database.getChildren(date))
    val closed = database.getListStatus(date) == "CLOSED"

    val response = sendMessage(
        client,
        token,
        chatId,
        renderList(date, database),
        createListKeyboard(children, closed)
    )

    val messageId = response["result"]
        ?.jsonObject
        ?.get("message_id")
        ?.jsonPrimitive
        ?.long ?: error("Could not get message ID")

    database.saveTelegramMessage(
        date,
        chatId,
        messageId
    )
}
