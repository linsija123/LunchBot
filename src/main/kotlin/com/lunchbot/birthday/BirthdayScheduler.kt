package com.lunchbot.birthday

import com.lunchbot.Database
import com.lunchbot.telegramRequest
import io.ktor.client.HttpClient
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId

private val birthdayZone = ZoneId.of("Europe/Tirane")

private data class BirthdayState(
    var monthlyListMonth: String? = null,
    val publishedBirthdays: MutableSet<String> = mutableSetOf(),
    val publishedEducators: MutableSet<String> = mutableSetOf(),
    var lastGroupCheckDate: String? = null,
    var educatorReminderDate: String? = null,
    val educatorRecipientsSent: MutableSet<Long> = mutableSetOf()
)

private fun birthdayStatePath(): Path {
    val configured = System.getenv("BIRTHDAY_STATE_FILE")
    return Path.of(configured?.takeIf { it.isNotBlank() } ?: "data/birthday_state.json")
}

private fun readBirthdayState(path: Path): BirthdayState {
    if (!Files.exists(path)) return BirthdayState()
    return try {
        val json = Json.parseToJsonElement(Files.readString(path)).jsonObject
        BirthdayState(
            monthlyListMonth = json["monthlyListMonth"]?.jsonPrimitive?.contentOrNull,
            publishedBirthdays = json["publishedBirthdays"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toMutableSet() ?: mutableSetOf(),
            publishedEducators = json["publishedEducators"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toMutableSet() ?: mutableSetOf(),
            lastGroupCheckDate = json["lastGroupCheckDate"]?.jsonPrimitive?.contentOrNull,
            educatorReminderDate = json["educatorReminderDate"]?.jsonPrimitive?.contentOrNull,
            educatorRecipientsSent = json["educatorRecipientsSent"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.content.toLongOrNull() }?.toMutableSet()
                ?: mutableSetOf()
        )
    } catch (e: Exception) {
        println("Помилка читання стану днів народження: ${e.message}")
        BirthdayState()
    }
}

private fun writeBirthdayState(path: Path, state: BirthdayState) {
    path.parent?.let { Files.createDirectories(it) }
    val json = buildJsonObject {
        state.monthlyListMonth?.let { put("monthlyListMonth", it) }
        put("publishedBirthdays", buildJsonArray {
            state.publishedBirthdays.sorted().forEach { add(it) }
        })
        put("publishedEducators", buildJsonArray {
            state.publishedEducators.sorted().forEach { add(it) }
        })
        state.lastGroupCheckDate?.let { put("lastGroupCheckDate", it) }
        state.educatorReminderDate?.let { put("educatorReminderDate", it) }
        put("educatorRecipientsSent", buildJsonArray {
            state.educatorRecipientsSent.sorted().forEach { add(it) }
        })
    }
    val temp = path.resolveSibling(path.fileName.toString() + ".tmp")
    Files.writeString(temp, json.toString())
    try {
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: Exception) {
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun birthdayKey(birthday: Birthday): String =
    "${birthday.name.trim().lowercase()}|${birthday.day}|${birthday.month}|${birthday.birthYear}"

private fun educatorBirthdayKey(birthday: EducatorBirthday): String =
    "${birthday.name.trim().lowercase()}|${birthday.day}|${birthday.month}"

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
        mutableMapOf("chat_id" to chatId.toString(), "text" to message)
    )
    return response["ok"]?.jsonPrimitive?.booleanOrNull == true
}

private fun getTargetBirthdayMonth(
    today: LocalDate,
    birthdays: List<Birthday>,
    educators: List<EducatorBirthday>
): YearMonth {
    val currentMonth = YearMonth.from(today)
    val nextMonth = currentMonth.plusMonths(1)
    val isLastDayOfMonth = today.dayOfMonth == today.lengthOfMonth()
    val hasBirthdayOnFirst =
        birthdays.any { it.month == nextMonth.monthValue && it.day == 1 } ||
        educators.any { it.month == nextMonth.monthValue && it.day == 1 }
    return if (isLastDayOfMonth && hasBirthdayOnFirst) nextMonth else currentMonth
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
        println("Помилка отримання днів народження дітей: ${e.message}")
        return
    }

    val educators = try {
        BirthdaySource.loadEducators()
    } catch (e: Exception) {
        println("Помилка отримання днів народження вихователів: ${e.message}")
        return
    }

    val path = birthdayStatePath()
    val state = readBirthdayState(path)
    val currentTime = LocalTime.now(birthdayZone)

    if (currentTime >= LocalTime.of(9, 0) && state.lastGroupCheckDate != today.toString()) {
        val targetMonth = getTargetBirthdayMonth(today, birthdays, educators)
        val monthKey = targetMonth.toString()

        if (state.monthlyListMonth != monthKey) {
            state.monthlyListMonth = monthKey
            state.publishedBirthdays.clear()
            state.publishedEducators.clear()
        }

        val upcomingBirthdays = birthdays
            .filter {
                it.month == targetMonth.monthValue &&
                    (targetMonth != YearMonth.from(today) || it.day >= today.dayOfMonth)
            }
            .sortedWith(compareBy<Birthday> { it.day }.thenBy { it.name })

        val upcomingEducators = educators
            .filter {
                it.month == targetMonth.monthValue &&
                    (targetMonth != YearMonth.from(today) || it.day >= today.dayOfMonth)
            }
            .sortedWith(compareBy<EducatorBirthday> { it.day }.thenBy { it.name })

        val newBirthdays = upcomingBirthdays.filter { birthdayKey(it) !in state.publishedBirthdays }
        val newEducators = upcomingEducators.filter {
            educatorBirthdayKey(it) !in state.publishedEducators
        }

        if (newBirthdays.isNotEmpty() || newEducators.isNotEmpty()) {
            val groupId = try {
                database.getTargetChatId()
            } catch (e: Exception) {
                println("Не вдалося отримати ID групи: ${e.message}")
                null
            }

            if (groupId != null) {
                try {
                    val sent = sendBirthdayMessage(
                        client,
                        token,
                        groupId,
                        BirthdayMessages.monthlyList(
                            upcomingBirthdays,
                            upcomingEducators,
                            targetMonth.month,
                            targetMonth.year
                        )
                    )
                    if (sent) {
                        state.publishedBirthdays.addAll(upcomingBirthdays.map(::birthdayKey))
                        state.publishedEducators.addAll(upcomingEducators.map(::educatorBirthdayKey))
                        println("Список днів народження надіслано: $monthKey")
                    } else {
                        println("Telegram не прийняв список днів народження")
                    }
                } catch (e: Exception) {
                    println("Помилка групової розсилки: ${e.message}")
                }
            } else {
                println("Не налаштовано групу для розсилки днів народження")
            }
        }

        state.lastGroupCheckDate = today.toString()
        writeBirthdayState(path, state)
    }

    // Особисте нагадування за три дні надсилається лише щодо днів народження дітей.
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
        println("Не вдалося отримати список отримувачів: ${e.message}")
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
            println("Помилка нагадування для $recipientId: ${e.message}")
        }
    }
}
