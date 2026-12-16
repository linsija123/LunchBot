package com.lunchbot

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.text.Collator
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

internal val json = Json {
    ignoreUnknownKeys = true
}

internal val timeZone = ZoneId.of("Europe/Tirane")

// Тестовий час; після перезапуску бота використовується реальний час.
internal var testDateTime: LocalDateTime? = null

internal fun botNow(): LocalDateTime =
    testDateTime ?: LocalDateTime.now(timeZone)

internal const val ADD_PROMPT =
    "Будь ласка, надішліть ім’я або імена дітей **одним повідомленням**, кожне ім’я — з нового рядка \uD83D\uDE0A\n" +
            "\n" +
            "Якщо ви ще не натискали кнопку «Додати», спочатку скористайтеся нею, щоб розпочати додавання. Будь ласка, не надсилайте імена в чат без попереднього натискання кнопки."

internal const val ADD_TIMEOUT_MILLIS = 2 * 60 * 1000L
internal val EDUCATOR_FINALIZE_TIME: LocalTime = LocalTime.of(18, 0)

internal data class PendingAdd(
    val chatId: Long,
    val promptMessageId: Long,
    val flow: AddFlow
)

// Єдиний стан очікування для батьків і вихователів: один активний запит на користувача.
internal val pendingAdds = ConcurrentHashMap<Long, PendingAdd>()
internal val addTimeoutJobs = ConcurrentHashMap<Long, Job>()
internal val timeoutScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal fun sortChildren(children: List<ChildEntry>): List<ChildEntry> {
    val collator = Collator.getInstance(Locale.forLanguageTag("uk-UA"))
    collator.strength = Collator.PRIMARY
    return children.sortedWith { a, b -> collator.compare(a.name, b.name) }
}

// Один формат очікування, але два різні контексти: груповий список і приватний список вихователя.
internal enum class AddFlow {
    GROUP,
    EDUCATOR_PRIVATE
}

internal data class ChildNamesParseResult(
    val names: List<String>? = null,
    val error: String? = null
)

// Імена — лише текстові дані. Відхиляємо фрази, схожі на SQL/адміністративні команди.
// Реальний захист БД від SQL-ін'єкцій забезпечують параметризовані запити в Database.kt.
internal val unsafeNameCommandPattern = Regex(
    "(?iu)(?<![\\p{L}\\p{N}])(" +
            "drop|delete|truncate|alter|create|insert|update|select|pragma|database|table|sql|sqlite_master|" +
            "drop\\s+(database|table)|delete\\s+(from|database|table)|truncate(\\s+table)?|" +
            "alter\\s+table|create\\s+table|insert\\s+into|update\\s+\\w+\\s+set|" +
            "select\\s+.+\\s+from" +
            ")(?![\\p{L}\\p{N}])" +
            "|(?<![\\p{L}\\p{N}])(дроп\\p{L}*|видал\\p{L}*|удал\\p{L}*|знищ\\p{L}*)" +
            "(?:\\s+\\p{L}+){0,2}\\s+(баз[ауы]|таблиц\\p{L}*)(?![\\p{L}\\p{N}])"
)

internal val validChildNamePattern = Regex("^[\\p{L}\\p{M}]+(?:[ .’'ʼ-][\\p{L}\\p{M}]+)*\\.?$")
internal const val MAX_CHILD_NAME_LENGTH = 50
internal const val MAX_CHILDREN_PER_MESSAGE = 20
internal const val MAX_ADD_MESSAGE_LENGTH = 1200

internal fun parseChildNames(messageText: String): ChildNamesParseResult {
    if (messageText.length > MAX_ADD_MESSAGE_LENGTH) {
        return ChildNamesParseResult(error = "Повідомлення надто довге. Надішліть не більше $MAX_CHILDREN_PER_MESSAGE імен за раз.")
    }

    // Важливо: '\n' тут саме символ переносу рядка, а не два символи '\' та 'n'.
    val names = messageText.split('\n', ';')
        .map { it.trim().replace(Regex("\\s+"), " ") }
        .filter { it.isNotBlank() }

    if (names.isEmpty()) {
        return ChildNamesParseResult(error = "Не знайдено жодного імені. Надішліть ім’я дитини окремим повідомленням.")
    }
    if (names.size > MAX_CHILDREN_PER_MESSAGE) {
        return ChildNamesParseResult(error = "За одне повідомлення можна додати не більше $MAX_CHILDREN_PER_MESSAGE дітей.")
    }
    if (names.any { it.length > MAX_CHILD_NAME_LENGTH }) {
        return ChildNamesParseResult(error = "Занадто довге ім’я. Максимум — $MAX_CHILD_NAME_LENGTH символів.")
    }
    if (names.any { unsafeNameCommandPattern.containsMatchIn(it) }) {
        return ChildNamesParseResult(error = "Повідомлення схоже на команду, а не на ім’я дитини. Надішліть лише імена.")
    }
    if (names.any { !validChildNamePattern.matches(it) }) {
        return ChildNamesParseResult(error = "В імені є недопустимі символи. Використовуйте літери, пробіли, дефіс або апостроф.")
    }

    return ChildNamesParseResult(names = names)
}

internal suspend fun beginAdd(
    client: HttpClient,
    token: String,
    chatId: Long,
    userId: Long,
    flow: AddFlow
) {
    // Повторне натискання замінює попередній запит цього користувача.
    val old = pendingAdds.remove(userId)
    addTimeoutJobs.remove(userId)?.cancel()
    if (old != null) {
        runCatching {
            editMessage(
                client, token, old.chatId, old.promptMessageId,
                "Попередній запит замінено новим.", "{\"inline_keyboard\":[]}"
            )
        }
    }

    val cancelData = if (flow == AddFlow.EDUCATOR_PRIVATE) "edu_add_cancel" else "add_cancel"
    val promptText = ADD_PROMPT
    val keyboard = buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "✖️ Скасувати")
                    put("callback_data", cancelData)
                })
            })
        })
    }.toString()
    val response = sendMessage(client, token, chatId, promptText, keyboard)
    val promptId = response["result"]?.jsonObject?.get("message_id")?.jsonPrimitive?.long
        ?: error("Could not get add prompt message ID")
    val pending = PendingAdd(chatId, promptId, flow)
    pendingAdds[userId] = pending
    addTimeoutJobs[userId] = timeoutScope.launch {
        val thisJob = coroutineContext[Job]
        delay(ADD_TIMEOUT_MILLIS.milliseconds)
        if (pendingAdds.remove(userId, pending)) {
            runCatching {
                editMessage(
                    client, token, chatId, promptId,
                    "Час очікування минув. Додавання скасовано.", "{\"inline_keyboard\":[]}"
                )
            }.onFailure { println("Could not expire add prompt for $userId: ${it.message}") }
        }
        if (thisJob != null) addTimeoutJobs.remove(userId, thisJob)
    }
}

internal suspend fun cancelAdd(
    client: HttpClient,
    token: String,
    chatId: Long,
    userId: Long
) {
    val pending = pendingAdds[userId] ?: return
    if (pending.chatId != chatId) return
    if (pendingAdds.remove(userId, pending)) {
        addTimeoutJobs.remove(userId)?.cancel()
        editMessage(
            client, token, chatId, pending.promptMessageId,
            "Додавання скасовано.", "{\"inline_keyboard\":[]}"
        )
    }
}

internal const val DEFAULT_PROMPT =
    "Надішліть початковий список дітей. Кожне ім'я з нового рядка:"

internal val pendingDefault = mutableMapOf<Long, Long>()

internal fun today(): LocalDate =
    botNow().toLocalDate()

internal fun isWeekend(date: LocalDate): Boolean =
    date.dayOfWeek == DayOfWeek.SATURDAY ||
            date.dayOfWeek == DayOfWeek.SUNDAY

internal fun isGroupChat(message: JsonObject): Boolean {
    val type = message["chat"]
        ?.jsonObject
        ?.get("type")
        ?.jsonPrimitive
        ?.content

    return type == "group" || type == "supergroup"
}
