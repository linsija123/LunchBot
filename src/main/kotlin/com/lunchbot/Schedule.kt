package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

// Щоденне автоматичне створення та закриття списку
internal suspend fun processSchedule(
    client: HttpClient,
    token: String,
    database: Database,
    adminId: Long
) {
    if (database.isPaused()) return
    val date = today()
    if (isWeekend(date)) return
    val currentTime = botNow().toLocalTime()
    val startTime = database.getStartTime()
    val closeTime = database.getCloseTime()
    if (currentTime.isBefore(startTime)) return
    val targetChatId = database.getTargetChatId() ?: return

    database.createDailyList(date, cleanupHistory = testDateTime == null)
    if (database.getTelegramMessage(date) == null) {
        val children = sortChildren(database.getChildren(date))
        val response = sendMessage(
            client, token, targetChatId, renderList(date, database),
            createListKeyboard(children, database.getListStatus(date) == "CLOSED")
        )
        val messageId = response["result"]?.jsonObject?.get("message_id")?.jsonPrimitive?.long
            ?: error("Could not get message ID")
        database.saveTelegramMessage(date, targetChatId, messageId)
    }

    if (currentTime.isBefore(closeTime)) return

    if (database.getListStatus(date) == "OPEN") {
        database.closeDailyList(date)
        try {
            updateListMessage(client, token, database, date)
        } catch (e: Exception) {
            println("Could not update closed list: ${e.message}")
        }
    }

    // Надсилаємо редагований список адміністратору та всім вихователям-отримувачам.
    sendEducatorLists(client, token, database, date, adminId)

    // О 18:00 автоматично завершуємо редагування без додаткових повідомлень.
    if (!currentTime.isBefore(EDUCATOR_FINALIZE_TIME) && !database.isEducatorFinalized(date)) {
        finalizeEducatorEditing(client, token, database, date)
    }
}
