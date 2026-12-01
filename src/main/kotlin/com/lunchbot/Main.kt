package com.lunchbot

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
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
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

private val json = Json {
    ignoreUnknownKeys = true
}

private val timeZone = ZoneId.of("Europe/Tirane")

// Тестовий час; після перезапуску бота використовується реальний час.
private var testDateTime: LocalDateTime? = null

private fun botNow(): LocalDateTime =
    testDateTime ?: LocalDateTime.now(timeZone)

private const val ADD_PROMPT =
    "Будь ласка, надішліть ім’я або імена дітей **одним повідомленням**, кожне ім’я — з нового рядка \uD83D\uDE0A\n" +
            "\n" +
            "Якщо ви ще не натискали кнопку «Додати», спочатку скористайтеся нею, щоб розпочати додавання. Будь ласка, не надсилайте імена в чат без попереднього натискання кнопки."

private const val ADD_TIMEOUT_MILLIS = 2 * 60 * 1000L
private val EDUCATOR_FINALIZE_TIME: LocalTime = LocalTime.of(18, 0)

private data class PendingAdd(
    val chatId: Long,
    val promptMessageId: Long,
    val flow: AddFlow
)

// Єдиний стан очікування для батьків і вихователів: один активний запит на користувача.
private val pendingAdds = ConcurrentHashMap<Long, PendingAdd>()
private val addTimeoutJobs = ConcurrentHashMap<Long, Job>()
private val timeoutScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private fun sortChildren(children: List<ChildEntry>): List<ChildEntry> {
    val collator = Collator.getInstance(Locale.forLanguageTag("uk-UA"))
    collator.strength = Collator.PRIMARY
    return children.sortedWith { a, b -> collator.compare(a.name, b.name) }
}

// Один формат очікування, але два різні контексти: груповий список і приватний список вихователя.
private enum class AddFlow {
    GROUP,
    EDUCATOR_PRIVATE
}

private data class ChildNamesParseResult(
    val names: List<String>? = null,
    val error: String? = null
)

// Імена — лише текстові дані. Відхиляємо фрази, схожі на SQL/адміністративні команди.
// Реальний захист БД від SQL-ін'єкцій забезпечують параметризовані запити в Database.kt.
private val unsafeNameCommandPattern = Regex(
    "(?iu)(?<![\\p{L}\\p{N}])(" +
            "drop|delete|truncate|alter|create|insert|update|select|pragma|database|table|sql|sqlite_master|" +
            "drop\\s+(database|table)|delete\\s+(from|database|table)|truncate(\\s+table)?|" +
            "alter\\s+table|create\\s+table|insert\\s+into|update\\s+\\w+\\s+set|" +
            "select\\s+.+\\s+from" +
            ")(?![\\p{L}\\p{N}])" +
            "|(?<![\\p{L}\\p{N}])(дроп\\p{L}*|видал\\p{L}*|удал\\p{L}*|знищ\\p{L}*)" +
            "(?:\\s+\\p{L}+){0,2}\\s+(баз[ауы]|таблиц\\p{L}*)(?![\\p{L}\\p{N}])"
)

private val validChildNamePattern = Regex("^[\\p{L}\\p{M}]+(?:[ .’'ʼ-][\\p{L}\\p{M}]+)*$")
private const val MAX_CHILD_NAME_LENGTH = 50
private const val MAX_CHILDREN_PER_MESSAGE = 20
private const val MAX_ADD_MESSAGE_LENGTH = 1200

private fun parseChildNames(messageText: String): ChildNamesParseResult {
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

private suspend fun beginAdd(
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

private suspend fun cancelAdd(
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

private const val DEFAULT_PROMPT =
    "Надішліть початковий список дітей. Кожне ім'я з нового рядка:"

private val pendingDefault = mutableMapOf<Long, Long>()

private fun today(): LocalDate =
    botNow().toLocalDate()

private fun isWeekend(date: LocalDate): Boolean =
    date.dayOfWeek == DayOfWeek.SATURDAY ||
            date.dayOfWeek == DayOfWeek.SUNDAY

private fun isGroupChat(message: JsonObject): Boolean {
    val type = message["chat"]
        ?.jsonObject
        ?.get("type")
        ?.jsonPrimitive
        ?.content

    return type == "group" || type == "supergroup"
}


private suspend fun telegramRequest(
    client: HttpClient,
    token: String,
    method: String,
    parameters: Map<String, String> = emptyMap()
): JsonObject {

    val response = client.get(
        "https://api.telegram.org/bot$token/$method"
    ) {
        parameters.forEach { (key, value) ->
            parameter(key, value)
        }
    }.bodyAsText()

    val result = json.parseToJsonElement(response).jsonObject

    if (result["ok"]?.jsonPrimitive?.boolean != true) {
        val errorCode = result["error_code"]?.jsonPrimitive?.intOrNull
        val description = result["description"]?.jsonPrimitive?.content
        val retryAfter = result["parameters"]
            ?.jsonObject
            ?.get("retry_after")
            ?.jsonPrimitive
            ?.intOrNull

        error(
            "Telegram API error: method=$method, " +
                    "code=$errorCode, description=$description, " +
                    "retry_after=$retryAfter"
        )
    }

    return result
}


// Надсилання повідомлення
private suspend fun sendMessage(
    client: HttpClient,
    token: String,
    chatId: Long,
    text: String,
    replyMarkup: String? = null
): JsonObject {

    val parameters = mutableMapOf(
        "chat_id" to chatId.toString(),
        "text" to text
    )

    if (replyMarkup != null) {
        parameters["reply_markup"] = replyMarkup
    }

    return telegramRequest(
        client,
        token,
        "sendMessage",
        parameters
    )
}

// Редагування повідомлення
private suspend fun editMessage(
    client: HttpClient,
    token: String,
    chatId: Long,
    messageId: Long,
    text: String,
    replyMarkup: String
) {
    telegramRequest(
        client,
        token,
        "editMessageText",
        mapOf(
            "chat_id" to chatId.toString(),
            "message_id" to messageId.toString(),
            "text" to text,
            "reply_markup" to replyMarkup
        )
    )
}

// Відповідь на натискання кнопки
private suspend fun answerCallback(
    client: HttpClient,
    token: String,
    callbackId: String,
    text: String? = null
) {
    val parameters = mutableMapOf(
        "callback_query_id" to callbackId
    )

    if (text != null) {
        parameters["text"] = text
    }

    telegramRequest(
        client,
        token,
        "answerCallbackQuery",
        parameters
    )
}

// Клавіатура основного списку — без окремих кнопок біля кожної дитини
private fun createListKeyboard(
    children: List<ChildEntry>,
    closed: Boolean
): String {
    val rows = buildJsonArray {
        if (!closed) {
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "➕ Додати дитину")
                    put("callback_data", "add")
                })
            })
            if (children.isNotEmpty()) {
                add(buildJsonArray {
                    add(buildJsonObject {
                        put("text", "🗑 Видалити дитину")
                        put("callback_data", "del_open")
                    })
                })
            }
        }
    }

    return buildJsonObject {
        put("inline_keyboard", rows)
    }.toString()
}

private const val DELETE_PAGE_SIZE = 8

// Окреме меню вибору дитини для видалення
private fun createDeleteKeyboard(
    children: List<ChildEntry>,
    page: Int
): String {
    val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
    val safePage = page.coerceIn(0, pageCount - 1)
    val pageChildren = children.drop(safePage * DELETE_PAGE_SIZE).take(DELETE_PAGE_SIZE)

    val rows = buildJsonArray {
        pageChildren.chunked(2).forEach { pair ->
            add(buildJsonArray {
                pair.forEach { child ->
                    add(buildJsonObject {
                        put("text", child.name)
                        put("callback_data", "del_pick:${child.id}")
                    })
                }
            })
        }

        if (pageCount > 1) {
            add(buildJsonArray {
                if (safePage > 0) {
                    add(buildJsonObject {
                        put("text", "⬅️")
                        put("callback_data", "del_page:${safePage - 1}")
                    })
                }
                add(buildJsonObject {
                    put("text", "${safePage + 1}/$pageCount")
                    put("callback_data", "del_page:$safePage")
                })
                if (safePage < pageCount - 1) {
                    add(buildJsonObject {
                        put("text", "➡️")
                        put("callback_data", "del_page:${safePage + 1}")
                    })
                }
            })
        }

        add(buildJsonArray {
            add(buildJsonObject {
                put("text", "↩️ Назад")
                put("callback_data", "del_back")
            })
        })
    }

    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}

private suspend fun showDeleteMenu(
    client: HttpClient,
    token: String,
    database: Database,
    chatId: Long,
    messageId: Long,
    page: Int = 0
) {
    val children = sortChildren(database.getChildren(today()))
    val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
    val safePage = page.coerceIn(0, pageCount - 1)

    val text = if (children.isEmpty()) {
        "У списку поки немає дітей."
    } else {
        "Оберіть дитину для видалення (${children.size}):\nСторінка ${safePage + 1} з $pageCount"
    }

    editMessage(
        client, token, chatId, messageId, text,
        createDeleteKeyboard(children, safePage)
    )
}

// Клавіатура підтвердження видалення
private fun createConfirmationKeyboard(childId: Long): String {
    val rows = buildJsonArray {
        add(buildJsonArray {
            add(buildJsonObject {
                put("text", "Так, видалити")
                put("callback_data", "del_confirm:$childId")
            })
            add(buildJsonObject {
                put("text", "Скасувати")
                put("callback_data", "del_cancel")
            })
        })
    }
    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}

// Формування тексту списку
private fun renderList(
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
private suspend fun updateListMessage(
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

// Створення або відкриття списку вручну
private suspend fun showList(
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

private fun isEducator(userId: Long, database: Database, adminId: Long): Boolean =
    userId == adminId || userId in database.getAdditionalRecipients()

// У групі всі учасники, включно з вихователем, мають однакові права до закриття голосування.
private fun isGroupListEditingAllowed(date: LocalDate, database: Database): Boolean =
    database.getListStatus(date) == "OPEN" &&
            botNow().toLocalTime().isBefore(database.getCloseTime())

// Приватний інтерфейс вихователя призначений для другого етапу — після закриття голосування.
private fun isEducatorEditingAllowed(date: LocalDate, database: Database): Boolean =
    database.getListStatus(date) == "CLOSED" &&
            !database.isEducatorFinalized(date) &&
            botNow().toLocalTime().isBefore(EDUCATOR_FINALIZE_TIME)

private fun createEducatorKeyboard(children: List<ChildEntry>, editable: Boolean): String {
    val rows = buildJsonArray {
        if (editable) {
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "➕ Додати дитину"); put(
                    "callback_data",
                    "edu_add"
                )
                })
            })
            if (children.isNotEmpty()) add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "🗑 Видалити дитину"); put(
                    "callback_data",
                    "edu_del_open"
                )
                })
            })
            add(buildJsonArray {
                add(buildJsonObject {
                    put("text", "✅ Підтвердити список"); put(
                    "callback_data",
                    "edu_finalize"
                )
                })
            })
        }
    }
    return buildJsonObject { put("inline_keyboard", rows) }.toString()
}


private fun renderEducatorChanges(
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

private fun renderEducatorList(date: LocalDate, database: Database): String {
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


private suspend fun updateEducatorMessages(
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

private suspend fun sendEducatorLists(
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

private suspend fun finalizeEducatorEditing(
    client: HttpClient,
    token: String,
    database: Database,
    date: LocalDate
) {
    database.finalizeEducatorList(date)
    updateEducatorMessages(client, token, database, date)
}

// Щоденне автоматичне створення та закриття списку
private suspend fun processSchedule(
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

// Обробка звичайних повідомлень
private suspend fun handleMessage(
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

                if (added > 0) {
                    updateListMessage(client, token, database, date)
                    if (pending.flow == AddFlow.EDUCATOR_PRIVATE) {
                        updateEducatorMessages(client, token, database, date)
                    }
                }
                val resultText = when {
                    added > 0 -> "✅ Додано дітей: $added."
                    pending.flow == AddFlow.EDUCATOR_PRIVATE && !isEducatorEditingAllowed(
                        date,
                        database
                    ) -> "Час редагування списку завершено. Зміни не внесено."

                    pending.flow == AddFlow.GROUP && !isGroupListEditingAllowed(
                        date,
                        database
                    ) -> "Голосування вже завершено. Зміни не внесено."

                    else -> "Жодної нової дитини не додано. Можливо, усі імена вже є у списку."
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
            val status = database.getListStatus(date) ?: "NOT_CREATED"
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
    }
}

// Обробка натискання inline-кнопок
private suspend fun handleCallback(
    client: HttpClient,
    token: String,
    database: Database,
    callback: JsonObject,
    adminId: Long
) {
    val callbackId = callback["id"]?.jsonPrimitive?.content ?: return
    val data = callback["data"]?.jsonPrimitive?.content ?: return
    val message = callback["message"]?.jsonObject ?: return
    val chatId = message["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.long ?: return
    val messageId = message["message_id"]?.jsonPrimitive?.long ?: return
    val userId = callback["from"]?.jsonObject?.get("id")?.jsonPrimitive?.long ?: return
    val date = today()
    answerCallback(client, token, callbackId)

    // Редагування після закриття доступне лише адміністратору та /setrecipient.
    if (data.startsWith("edu_")) {
        if (!isEducator(userId, database, adminId) || chatId != userId) {
            sendMessage(client, token, chatId, "Ця дія доступна лише вихователям.")
            return
        }
        if (data != "edu_add_cancel" && !isEducatorEditingAllowed(date, database)) {
            sendMessage(client, token, chatId, "Час редагування списку завершено.")
            updateEducatorMessages(client, token, database, date)
            return
        }
        when {
            data == "edu_add" -> {
                beginAdd(client, token, chatId, userId, flow = AddFlow.EDUCATOR_PRIVATE)
            }

            data == "edu_add_cancel" -> {
                cancelAdd(client, token, chatId, userId)
            }

            data == "edu_del_open" || data.startsWith("edu_del_page:") -> {
                val children = sortChildren(database.getChildren(date))
                val page =
                    if (data.startsWith("edu_del_page:")) data.substringAfter(":").toIntOrNull()
                        ?: 0 else 0
                val pageCount = maxOf(1, (children.size + DELETE_PAGE_SIZE - 1) / DELETE_PAGE_SIZE)
                val safePage = page.coerceIn(0, pageCount - 1)
                val subset = children.drop(safePage * DELETE_PAGE_SIZE).take(DELETE_PAGE_SIZE)
                val keyboard = buildJsonArray {
                    subset.chunked(2).forEach { pair ->
                        add(buildJsonArray {
                            pair.forEach { child ->
                                add(buildJsonObject {
                                    put("text", child.name); put(
                                    "callback_data",
                                    "edu_del_pick:${child.id}"
                                )
                                })
                            }
                        })
                    }
                    if (pageCount > 1) add(buildJsonArray {
                        if (safePage > 0) add(buildJsonObject {
                            put(
                                "text",
                                "⬅️"
                            ); put("callback_data", "edu_del_page:${safePage - 1}")
                        })
                        add(buildJsonObject {
                            put(
                                "text",
                                "${safePage + 1}/$pageCount"
                            ); put("callback_data", "edu_del_page:$safePage")
                        })
                        if (safePage < pageCount - 1) add(buildJsonObject {
                            put(
                                "text",
                                "➡️"
                            ); put("callback_data", "edu_del_page:${safePage + 1}")
                        })
                    })
                    add(buildJsonArray {
                        add(buildJsonObject {
                            put(
                                "text",
                                "↩️ Назад"
                            ); put("callback_data", "edu_del_back")
                        })
                    })
                }
                editMessage(
                    client, token, chatId, messageId,
                    if (children.isEmpty()) "У списку поки немає дітей." else "Оберіть дитину для видалення (${children.size}):\nСторінка ${safePage + 1} з $pageCount",
                    buildJsonObject { put("inline_keyboard", keyboard) }.toString()
                )
            }

            data.startsWith("edu_del_pick:") -> {
                val childId = data.substringAfter(":").toLongOrNull() ?: return
                val child = database.getChildren(date).find { it.id == childId } ?: return
                val keyboard = buildJsonObject {
                    put("inline_keyboard", buildJsonArray {
                        add(buildJsonArray {
                            add(buildJsonObject {
                                put("text", "Так, видалити"); put(
                                "callback_data",
                                "edu_del_confirm:$childId"
                            )
                            })
                            add(buildJsonObject {
                                put("text", "Скасувати"); put(
                                "callback_data",
                                "edu_del_open"
                            )
                            })
                        })
                    })
                }.toString()
                editMessage(client, token, chatId, messageId, "Видалити ${child.name}?", keyboard)
            }

            data.startsWith("edu_del_confirm:") -> {
                val childId = data.substringAfter(":").toLongOrNull() ?: return
                database.removeChildAfterClose(date, childId)
                updateListMessage(client, token, database, date)
                updateEducatorMessages(client, token, database, date)
            }

            data == "edu_del_back" -> {
                editMessage(
                    client, token, chatId, messageId, renderEducatorList(date, database),
                    createEducatorKeyboard(
                        database.getChildren(date),
                        isEducatorEditingAllowed(date, database)
                    )
                )
            }

            data == "edu_finalize" -> {
                finalizeEducatorEditing(client, token, database, date)
            }
        }
        return
    }

    // Скасування доступне навіть після закриття списку.
    if (data == "add_cancel") {
        cancelAdd(client, token, chatId, userId)
        return
    }

    // Спільні кнопки групи однакові для батьків і вихователя; працюють до часу закриття голосування.
    if (database.getListStatus(date) != "OPEN" || !botNow().toLocalTime()
            .isBefore(database.getCloseTime())
    ) {
        sendMessage(
            client,
            token,
            chatId,
            "Голосування вже завершено. Зміни більше не приймаються."
        )
        return
    }

    when {
        data == "add" -> {
            beginAdd(client, token, chatId, userId, flow = AddFlow.GROUP)
        }

        data == "del_open" -> showDeleteMenu(client, token, database, chatId, messageId)
        data.startsWith("del_page:") -> showDeleteMenu(
            client, token, database, chatId, messageId,
            data.substringAfter(":").toIntOrNull() ?: 0
        )

        data.startsWith("del_pick:") -> {
            val childId = data.substringAfter(":").toLongOrNull() ?: return
            val child = database.getChildren(date).find { it.id == childId } ?: return
            editMessage(
                client,
                token,
                chatId,
                messageId,
                "Ви впевнені, що хочете видалити ${child.name}?",
                createConfirmationKeyboard(childId)
            )
        }

        data.startsWith("del_confirm:") -> {
            val childId = data.substringAfter(":").toLongOrNull() ?: return
            database.removeChild(date, childId)
            updateListMessage(client, token, database, date)
        }

        data == "del_cancel" -> showDeleteMenu(client, token, database, chatId, messageId)
        data == "del_back" -> updateListMessage(client, token, database, date)
    }
}

fun main() = runBlocking {

    val token = System.getenv("TELEGRAM_BOT_TOKEN")
        ?: error("TELEGRAM_BOT_TOKEN is not configured")

    println("Token configured: ${token.isNotBlank()}")
    println("Token length: ${token.length}")

    val adminId = System.getenv("TELEGRAM_ADMIN_ID")
        ?.toLongOrNull()
        ?: error("TELEGRAM_ADMIN_ID is not configured or invalid")

    val client = HttpClient(CIO) {
        install(io.ktor.client.plugins.HttpTimeout) {
            requestTimeoutMillis = 40_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 40_000
        }
    }
    val database = Database()

    try {
        database.initialize()
        database.cleanupHistory(today())

        val botInfo = telegramRequest(
            client,
            token,
            "getMe"
        )

        val botName = botInfo["result"]
            ?.jsonObject
            ?.get("username")
            ?.jsonPrimitive
            ?.content

        println("Connected to Telegram: @$botName")
        println("Timezone: Europe/Tirane")
        println("Waiting for messages...")

        var offset: Long? = null

        while (true) {
            try {
                // Перевіряємо розклад перед отриманням повідомлень
                processSchedule(
                    client,
                    token,
                    database,
                    adminId
                )

                val parameters = mutableMapOf(
                    "timeout" to "25"
                )

                offset?.let {
                    parameters["offset"] = it.toString()
                }

                val response = telegramRequest(
                    client,
                    token,
                    "getUpdates",
                    parameters
                )

                val updates = response["result"]?.jsonArray
                    ?: continue

                for (update in updates) {
                    val updateObject = update.jsonObject

                    val updateId = updateObject["update_id"]
                        ?.jsonPrimitive
                        ?.long ?: continue

                    offset = updateId + 1

                    val message = updateObject["message"]?.jsonObject

                    if (message != null) {
                        handleMessage(
                            client,
                            token,
                            database,
                            message,
                            adminId
                        )
                    }

                    val callback = updateObject["callback_query"]
                        ?.jsonObject

                    if (callback != null) {
                        handleCallback(
                            client,
                            token,
                            database,
                            callback,
                            adminId
                        )
                    }
                }

            } catch (e: Exception) {
                println("Error: ${e.message}")
                delay(3000.milliseconds)
            }
        }

    } finally {
        database.close()
        client.close()
    }
}
