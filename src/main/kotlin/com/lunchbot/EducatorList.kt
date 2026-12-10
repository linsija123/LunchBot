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
    database.getListStatus(date)?.startsWith("OPEN |") == true &&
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
    val recipients = (listOf(adminId) + database.getAdditionalRecipients()).distinct()
    for (recipientId in recipients) {
        if (database.getEducatorMessage(date, recipientId) != null) continue
        try {
            val response = sendMessage(
                client, token, recipientId, renderEducatorList(date, database),
                createEducatorKeyboard(
                    database.getChildren(date),
                    isEducatorEditingAllowed(date, database)
                )
            )
            val messageId = response["result"]?.jsonObject?.get("message_id")?.jsonPrimitive?.long
                ?: error("Could not get educator message ID")
            database.saveEducatorMessage(date, recipientId, messageId)
        } catch (e: Exception) {
            println("Could not send educator list to $recipientId: ${e.message}")
        }
    }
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
