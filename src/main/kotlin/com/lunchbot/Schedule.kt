package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

// Щоденне автоматичне створення, закриття та фіналізація списку.

// Щоденне автоматичне створення, закриття та фіналізація списку.
internal suspend fun processSchedule(
    client: HttpClient,
    token: String,
    database: Database,
    adminId: Long
) {
    val date = today()
    val holidaysUntil = database.getHolidaysUntil()

    // Канікули: до вказаної дати включно списки не створюються.
    // У саму дату завершення канікул робота відновлюється.
    if (holidaysUntil != null) {
        if (date.isBefore(holidaysUntil)) {
            return
        } else {
            database.stopHolidays()
            println("Holidays ended. Lunch schedule resumed.")
        }
    }

    if (isWeekend(date)) return

    val currentTime = botNow().toLocalTime()
    val closeTime = database.getCloseTime()

    // Закриття та фіналізація не залежать від паузи, часу публікації
    // або наявності цільового групового чату.
    val existingStatus = database.getListStatus(date)

    if (existingStatus?.startsWith("OPEN") == true && !currentTime.isBefore(closeTime)) {
        database.closeDailyList(date)

        runCatching {
            updateListMessage(client, token, database, date)
        }.onFailure {
            println("Could not update closed list: ${it.message}")
        }
    }

    if (database.getListStatus(date) == "CLOSED") {
        sendEducatorLists(client, token, database, date, adminId)

        if (
            !currentTime.isBefore(EDUCATOR_FINALIZE_TIME) &&
            !database.isEducatorFinalized(date)
        ) {
            finalizeEducatorEditing(client, token, database, date)
        }
    }

    if (database.isPaused()) return
    if (currentTime.isBefore(database.getStartTime())) return

    val targetChatId = database.getTargetChatId() ?: return

    database.createDailyList(
        date,
        cleanupHistory = testDateTime == null
    )

    if (database.getTelegramMessage(date) == null) {
        val children = sortChildren(database.getChildren(date))
        val closed = database.getListStatus(date) == "CLOSED"

        val response = sendMessage(
            client,
            token,
            targetChatId,
            renderList(date, database),
            createListKeyboard(children, closed)
        )

        val messageId = response["result"]
            ?.jsonObject
            ?.get("message_id")
            ?.jsonPrimitive
            ?.long
            ?: error("Could not get message ID")

        database.saveTelegramMessage(date, targetChatId, messageId)
    }

    // Якщо список створено після часу закриття, закриваємо його одразу.
    if (
        !currentTime.isBefore(closeTime) &&
        database.getListStatus(date)?.startsWith("OPEN |") == true
    ) {
        database.closeDailyList(date)
        updateListMessage(client, token, database, date)
        sendEducatorLists(client, token, database, date, adminId)

        if (
            !currentTime.isBefore(EDUCATOR_FINALIZE_TIME) &&
            !database.isEducatorFinalized(date)
        ) {
            finalizeEducatorEditing(client, token, database, date)
        }
    }
}

