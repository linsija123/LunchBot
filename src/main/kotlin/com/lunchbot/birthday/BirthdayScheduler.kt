package com.lunchbot.birthday

import com.lunchbot.Database
import com.lunchbot.telegramRequest
import io.ktor.client.HttpClient
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

private val birthdayZone = ZoneId.of("Europe/Tirane")

private data class BirthdayState(
    var monthlyListMonth: String? = null,
    val publishedBirthdays: MutableSet<String> = mutableSetOf(),
    var educatorReminderDate: String? = null,
    val educatorRecipientsSent: MutableSet<Long> = mutableSetOf()
)

private fun birthdayStatePath(): Path {
    val configured = System.getenv("BIRTHDAY_STATE_FILE")
    return Path.of(
        configured?.takeIf { it.isNotBlank() }
            ?: "data/birthday_state.json"
    )
}

private fun readBirthdayState(path: Path): BirthdayState {
    if (!Files.exists(path)) return BirthdayState()

    return try {
        val json = Json.parseToJsonElement(Files.readString(path)).jsonObject

        BirthdayState(
            monthlyListMonth =
                json["monthlyListMonth"]?.jsonPrimitive?.contentOrNull,
            publishedBirthdays = json["publishedBirthdays"]
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.toMutableSet()
                ?: mutableSetOf(),
            educatorReminderDate =
                json["educatorReminderDate"]?.jsonPrimitive?.contentOrNull,
            educatorRecipientsSent = json["educatorRecipientsSent"]
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.content.toLongOrNull() }
                ?.toMutableSet()
                ?: mutableSetOf()
        )
    } catch (e: Exception) {
        println("Birthday state read error: ${e.message}")
        BirthdayState()
    }
}

private fun writeBirthdayState(path: Path, state: BirthdayState) {
    path.parent?.let { Files.createDirectories(it) }

    val json = buildJsonObject {
        state.monthlyListMonth?.let { put("monthlyListMonth", it) }
        put(
            "publishedBirthdays",
            buildJsonArray {
                state.publishedBirthdays.sorted().forEach { add(it) }
            }
        )
        state.educatorReminderDate?.let { put("educatorReminderDate", it) }
        put(
            "educatorRecipientsSent",
            buildJsonArray {
                state.educatorRecipientsSent.sorted().forEach { add(it) }
            }
        )
    }

    val temp = path.resolveSibling(path.fileName.toString() + ".tmp")
    Files.writeString(temp, json.toString())

    try {
        Files.move(
            temp,
            path,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    } catch (_: Exception) {
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun birthdayKey(birthday: Birthday): String =
    "${birthday.name.trim().lowercase()}|${birthday.day}|${birthday.month}|${birthday.birthYear}"

private suspend fun sendBirthdayMessage(
    client: HttpClient,
    token: String,
    chatId: Long,
    message: String
): Boolean {
    val response = telegramRequest(
        client,
        token,
        "sendMessage",
        mutableMapOf(
            "chat_id" to chatId.toString(),
            "text" to message
        )
    )

    return response["ok"]?.jsonPrimitive?.booleanOrNull == true
}

suspend fun processBirthdaySchedule(
    client: HttpClient,
    token: String,
    database: Database,
    adminId: Long
) {
    val today = LocalDate.now(birthdayZone)

    val birthdays = try {
        BirthdaySource.loadBirthdays()
    } catch (e: Exception) {
        println("Birthday source error: ${e.message}")
        return
    }

    val path = birthdayStatePath()
    val state = readBirthdayState(path)
    val monthKey = YearMonth.from(today).toString()

    // On a new month, discard the previous month's publication history.
    if (state.monthlyListMonth != monthKey) {
        state.monthlyListMonth = monthKey
        state.publishedBirthdays.clear()
        writeBirthdayState(path, state)
    }

    // Only birthdays that have not passed yet are included in a new post.
    val upcomingBirthdays = birthdays.filter {
        it.month == today.monthValue && it.day >= today.dayOfMonth
    }

    // Deletions alone do not trigger a new group message.
    // A newly added birthday or changed birthday data does.
    val newBirthdays = upcomingBirthdays.filter {
        birthdayKey(it) !in state.publishedBirthdays
    }

    if (newBirthdays.isNotEmpty()) {
        val groupId = database.getTargetChatId()
            ?.toString()
            ?.toLongOrNull()

        if (groupId != null) {
            try {
                val sent = sendBirthdayMessage(
                    client,
                    token,
                    groupId,
                    BirthdayMessages.monthlyList(
                        upcomingBirthdays,
                        today.month,
                        today.year
                    )
                )

                if (sent) {
                    state.publishedBirthdays.addAll(upcomingBirthdays.map(::birthdayKey))
                    writeBirthdayState(path, state)
                } else {
                    println("Monthly birthday list was not accepted by Telegram")
                }
            } catch (e: Exception) {
                println("Monthly birthday list error: ${e.message}")
            }
        } else {
            println("Monthly birthday list skipped: target group chat is not configured")
        }
    }

    // Private educator reminder: exactly three days before each birthday.
    val birthdayDate = today.plusDays(3)
    val reminderDateKey = birthdayDate.toString()

    if (state.educatorReminderDate != reminderDateKey) {
        state.educatorReminderDate = reminderDateKey
        state.educatorRecipientsSent.clear()
        writeBirthdayState(path, state)
    }

    val reminder = BirthdayMessages.educatorReminder(birthdays, birthdayDate)
    if (reminder.isBlank()) return

    val recipients = try {
        (database.getAdditionalRecipients() + adminId).distinct()
    } catch (e: Exception) {
        println("Could not load birthday recipients: ${e.message}")
        return
    }

    for (recipientId in recipients) {
        if (recipientId in state.educatorRecipientsSent) continue

        try {
            val sent = sendBirthdayMessage(client, token, recipientId, reminder)
            if (sent) {
                state.educatorRecipientsSent.add(recipientId)
                writeBirthdayState(path, state)
            }
        } catch (e: Exception) {
            println("Birthday reminder error for $recipientId: ${e.message}")
        }
    }
}
