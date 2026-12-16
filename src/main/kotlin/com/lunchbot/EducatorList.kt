package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.text.Collator
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun isEducator(userId: Long, database: Database, adminId: Long): Boolean =
    userId == adminId || userId in database.getAdditionalRecipients()

// У групі всі учасники, включно з вихователем, мають однакові права до закриття голосування.
fun isGroupListEditingAllowed(date: LocalDate, database: Database): Boolean =
    database.getListStatus(date) == "OPEN" &&
            botNow().toLocalTime().isBefore(database.getCloseTime())

// Приватний інтерфейс вихователя призначений для другого етапу — після закриття голосування.
internal fun isEducatorEditingAllowed(date: LocalDate, database: Database): Boolean =
    database.getListStatus(date) == "CLOSED" &&
            !database.isEducatorFinalized(date) &&
            botNow().toLocalTime().isBefore(EDUCATOR_FINALIZE_TIME)

internal fun renderEducatorChanges(
    date: LocalDate,
    database: Database
): String? {
    val previousChildren = database.getPreviousFinalizedChildren(date)

    // Якщо попереднього фінального списку немає, порівнювати поки нема з чим.
    if (previousChildren.isEmpty()) return null

    fun normalize(name: String): String =
        name.trim()
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)

    val currentChildren = database.getChildren(date).map { it.name }

    val currentNames = currentChildren.map { normalize(it) }.toSet()
    val previousNames = previousChildren.map { normalize(it) }.toSet()

    val collator = Collator.getInstance(Locale.forLanguageTag("uk-UA"))

    val removed = previousChildren
        .filter { normalize(it) !in currentNames }
        .sortedWith { a, b -> collator.compare(a, b) }

    val added = currentChildren
        .filter { normalize(it) !in previousNames }
        .sortedWith { a, b -> collator.compare(a, b) }

    return buildString {
        appendLine("📅 Зміни за ${date.format(DateTimeFormatter.ofPattern("dd.MM"))}")

        if (removed.isNotEmpty()) {
            appendLine("➖ Видалили: ${removed.joinToString(", ")}")
        }

        if (added.isNotEmpty()) {
            appendLine("➕ Додали: ${added.joinToString(", ")}")
        }

        if (removed.isEmpty() && added.isEmpty()) {
            appendLine("Змін немає.")
        }
    }.trimEnd()
}

internal fun renderEducatorList(date: LocalDate, database: Database): String {
    val children = sortChildren(database.getChildren(date))

    val body = if (children.isEmpty()) {
        "Дітей у списку немає."
    } else {
        children.mapIndexed { index, child ->
            "${index + 1}. ${child.name}"
        }.joinToString("\n")
    }

    val changes = renderEducatorChanges(date, database)

    return buildString {
        appendLine("🔒 Голосування для батьків завершено.")
        appendLine("Батьки більше не можуть редагувати список у групі.")
        appendLine()

        if (isEducatorEditingAllowed(date, database)) {
            appendLine(
                "Перевірте кількість дітей. Якщо батьки повідомляли вам про зміни особисто, додайте або видаліть дитину кнопками нижче."
            )
            appendLine("Після перевірки натисніть «✅ Підтвердити список».")
        } else {
            appendLine(
                if (database.isEducatorFinalized(date)) {
                    "✅ Список підтверджено."
                } else {
                    "🔒 Час редагування завершено о 18:00."
                }
            )
        }

        appendLine()
        appendLine(body)
        appendLine()
        appendLine("👥 Усього дітей: ${children.size}")

        if (changes != null) {
            appendLine()
            appendLine()
            append(changes)
        }
    }
}


internal suspend fun updateEducatorMessages(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate
) {
    val children = sortChildren(database.getChildren(date))
    val editable = isEducatorEditingAllowed(date, database)
    for ((chatId, messageId) in database.getEducatorMessages(date)) {
        try {
            editMessage(
                client,
                token,
                chatId,
                messageId,
                renderEducatorList(date, database),
                createEducatorKeyboard(children, editable)
            )
        } catch (e: Exception) {
            println("Could not update educator message for $chatId: ${e.message}")
        }
    }
}


internal suspend fun sendEducatorLists(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate,
    adminId: Long
) {
    println("========== [EDUCATOR] START ==========")
    println("[EDUCATOR] date=$date")
    println("[EDUCATOR] adminId=$adminId")

    val additionalRecipients = try {
        database.getAdditionalRecipients().also {
            println("[EDUCATOR] additionalRecipients=$it")
        }
    } catch (e: Exception) {
        println("[EDUCATOR] FAILED to get additional recipients: ${e.message}")
        e.printStackTrace()
        throw e
    }

    val recipients = (listOf(adminId) + additionalRecipients).distinct()

    println("[EDUCATOR] recipients=$recipients")
    println("[EDUCATOR] recipients count=${recipients.size}")

    for (recipientId in recipients) {
        println("--------------------------------------")
        println("[EDUCATOR] Processing recipient=$recipientId")

        val existingMessage = try {
            database.getEducatorMessage(date, recipientId).also {
                println("[EDUCATOR] existingMessage for $recipientId = $it")
            }
        } catch (e: Exception) {
            println("[EDUCATOR] FAILED to check existing message for $recipientId: ${e.message}")
            e.printStackTrace()
            continue
        }

        if (existingMessage != null) {
            println("[EDUCATOR] SKIPPED recipient=$recipientId: message already exists")
            continue
        }

        try {
            println("[EDUCATOR] Preparing message for recipient=$recipientId")

            val children = database.getChildren(date)
            println("[EDUCATOR] children count=${children.size}")

            val editable = isEducatorEditingAllowed(date, database)
            println("[EDUCATOR] editingAllowed=$editable")

            val messageText = renderEducatorList(date, database)
            val keyboard = createEducatorKeyboard(children, editable)

            println("[EDUCATOR] Sending Telegram message to $recipientId")

            val response = sendMessage(
                client,
                token,
                recipientId,
                messageText,
                keyboard
            )

            println("[EDUCATOR] Telegram response for $recipientId: $response")

            val messageId = response["result"]
                ?.jsonObject
                ?.get("message_id")
                ?.jsonPrimitive
                ?.long
                ?: error("Could not get educator message ID")

            println("[EDUCATOR] Message sent. recipient=$recipientId messageId=$messageId")
            println("[EDUCATOR] Saving message ID to database")

            database.saveEducatorMessage(date, recipientId, messageId)

            println("[EDUCATOR] SUCCESS recipient=$recipientId messageId=$messageId")

        } catch (e: Exception) {
            println("[EDUCATOR] FAILED recipient=$recipientId")
            println("[EDUCATOR] Error: ${e.message}")
            e.printStackTrace()
        }
    }

    println("[EDUCATOR] FINISHED date=$date")
    println("========== [EDUCATOR] END ==========")
}


internal suspend fun finalizeEducatorEditing(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate
) {
    database.finalizeEducatorList(date)
    updateEducatorMessages(client, token, database, date)
}
