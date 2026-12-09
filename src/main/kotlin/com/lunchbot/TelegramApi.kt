package com.lunchbot

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Формує зрозуміле ім’я користувача для журналу дій.
internal fun actorLabel(user: JsonObject?, fallbackId: Long? = null): String {
    val firstName = user?.get("first_name")?.jsonPrimitive?.content.orEmpty()
    val username = user?.get("username")?.jsonPrimitive?.content

    return when {
        username != null && firstName.isNotBlank() -> "$firstName (@$username)"
        username != null -> "@$username"
        firstName.isNotBlank() -> firstName
        fallbackId != null -> "ID $fallbackId"
        else -> "невідомо"
    }
}

internal suspend fun telegramRequest(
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
internal suspend fun sendMessage(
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
internal suspend fun editMessage(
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
internal suspend fun answerCallback(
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
