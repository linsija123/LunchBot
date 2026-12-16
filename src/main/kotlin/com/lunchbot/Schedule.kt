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
    println("========== [SCHEDULE] START ==========")

    val date = today()
    val now = botNow()
    val currentTime = now.toLocalTime()

    println("[SCHEDULE] date=$date")
    println("[SCHEDULE] botNow=$now")
    println("[SCHEDULE] currentTime=$currentTime")
    println("[SCHEDULE] adminId=$adminId")

    val holidaysUntil = database.getHolidaysUntil()
    println("[SCHEDULE] holidaysUntil=$holidaysUntil")

    if (holidaysUntil != null) {
        if (date.isBefore(holidaysUntil)) {
            println("[SCHEDULE] STOP: holiday period, date=$date, holidaysUntil=$holidaysUntil")
            return
        } else {
            println("[SCHEDULE] Holiday period ended. Calling stopHolidays()")
            database.stopHolidays()
            println("[SCHEDULE] stopHolidays() completed")
        }
    }

    val weekend = isWeekend(date)
    println("[SCHEDULE] isWeekend=$weekend")

    if (weekend) {
        println("[SCHEDULE] STOP: weekend")
        return
    }

    val closeTime = database.getCloseTime()
    val existingStatus = database.getListStatus(date)

    println("[SCHEDULE] closeTime=$closeTime")
    println("[SCHEDULE] existingStatus=$existingStatus")

    // Закрытие существующего списка
    if (existingStatus == "OPEN" && !currentTime.isBefore(closeTime)) {
        println("[SCHEDULE] Closing OPEN list")

        val closed = database.closeDailyList(date)
        println("[SCHEDULE] closeDailyList result=$closed")

        runCatching {
            println("[SCHEDULE] Calling updateListMessage()")
            updateListMessage(client, token, database, date)
            println("[SCHEDULE] updateListMessage() completed")
        }.onFailure {
            println("[SCHEDULE] updateListMessage() FAILED: ${it.message}")
            it.printStackTrace()
        }
    } else {
        println("[SCHEDULE] Close condition not met")
    }

    val statusAfterClosing = database.getListStatus(date)
    println("[SCHEDULE] statusAfterClosing=$statusAfterClosing")

    // Відправлення списків вихователям
    if (statusAfterClosing == "CLOSED") {
        println("[SCHEDULE] CLOSED branch ENTERED")
        println("[SCHEDULE] Calling sendEducatorLists()")

        try {
            sendEducatorLists(client, token, database, date, adminId)
            println("[SCHEDULE] sendEducatorLists() RETURNED")
        } catch (e: Exception) {
            println("[SCHEDULE] sendEducatorLists() FAILED: ${e.message}")
            e.printStackTrace()
        }

        val finalizeTimeReached =
            !currentTime.isBefore(EDUCATOR_FINALIZE_TIME)

        val alreadyFinalized = database.isEducatorFinalized(date)

        println("[SCHEDULE] finalizeTimeReached=$finalizeTimeReached")
        println("[SCHEDULE] alreadyFinalized=$alreadyFinalized")

        if (finalizeTimeReached && !alreadyFinalized) {
            println("[SCHEDULE] Calling finalizeEducatorEditing()")

            try {
                finalizeEducatorEditing(client, token, database, date)
                println("[SCHEDULE] finalizeEducatorEditing() completed")
            } catch (e: Exception) {
                println("[SCHEDULE] finalizeEducatorEditing() FAILED: ${e.message}")
                e.printStackTrace()
            }
        }
    } else {
        println("[SCHEDULE] CLOSED branch SKIPPED: status=$statusAfterClosing")
    }

    val paused = database.isPaused()
    println("[SCHEDULE] isPaused=$paused")

    if (paused) {
        println("[SCHEDULE] STOP: bot is paused")
        return
    }

    val startTime = database.getStartTime()
    println("[SCHEDULE] startTime=$startTime")

    if (currentTime.isBefore(startTime)) {
        println("[SCHEDULE] STOP: before start time")
        return
    }

    val targetChatId = database.getTargetChatId()
    println("[SCHEDULE] targetChatId=$targetChatId")

    if (targetChatId == null) {
        println("[SCHEDULE] STOP: target chat is not configured")
        return
    }

    println("[SCHEDULE] Calling createDailyList()")

    database.createDailyList(
        date,
        cleanupHistory = testDateTime == null
    )

    println("[SCHEDULE] createDailyList() completed")
    println("[SCHEDULE] current status=${database.getListStatus(date)}")

    val existingTelegramMessage = database.getTelegramMessage(date)
    println("[SCHEDULE] existingTelegramMessage=$existingTelegramMessage")

    if (existingTelegramMessage == null) {
        println("[SCHEDULE] No public message found. Creating one")

        val children = sortChildren(database.getChildren(date))
        val closed = database.getListStatus(date) == "CLOSED"

        println("[SCHEDULE] children count=${children.size}")
        println("[SCHEDULE] closed=$closed")

        val response = sendMessage(
            client,
            token,
            targetChatId,
            renderList(date, database),
            createListKeyboard(children, closed)
        )

        println("[SCHEDULE] Public message sent")

        val messageId = response["result"]
            ?.jsonObject
            ?.get("message_id")
            ?.jsonPrimitive
            ?.long
            ?: error("Could not get message ID")

        println("[SCHEDULE] public messageId=$messageId")

        database.saveTelegramMessage(date, targetChatId, messageId)
        println("[SCHEDULE] Public message saved to database")
    } else {
        println("[SCHEDULE] Public message already exists")
    }

    // Закрытие списка, если он был создан после времени закрытия
    val finalStatus = database.getListStatus(date)
    println("[SCHEDULE] finalStatus before late-close check=$finalStatus")

    if (
        !currentTime.isBefore(closeTime) &&
        finalStatus == "OPEN"
    ) {
        println("[SCHEDULE] LATE-CLOSE branch ENTERED")

        val closed = database.closeDailyList(date)
        println("[SCHEDULE] late closeDailyList result=$closed")

        println("[SCHEDULE] Calling updateListMessage() in late-close branch")
        updateListMessage(client, token, database, date)
        println("[SCHEDULE] updateListMessage() completed in late-close branch")

        println("[SCHEDULE] Calling sendEducatorLists() in late-close branch")
        sendEducatorLists(client, token, database, date, adminId)
        println("[SCHEDULE] sendEducatorLists() returned in late-close branch")

        if (
            !currentTime.isBefore(EDUCATOR_FINALIZE_TIME) &&
            !database.isEducatorFinalized(date)
        ) {
            println("[SCHEDULE] Calling finalizeEducatorEditing() in late-close branch")
            finalizeEducatorEditing(client, token, database, date)
            println("[SCHEDULE] finalizeEducatorEditing() completed in late-close branch")
        }
    } else {
        println("[SCHEDULE] LATE-CLOSE branch SKIPPED")
    }

    println("========== [SCHEDULE] FINISHED ==========")
}


