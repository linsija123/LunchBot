package com.lunchbot

import com.lunchbot.birthday.processBirthdaySchedule
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.time.Duration.Companion.milliseconds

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
                // Перевіряємо розклад перед отриманням повідомлень.
                processSchedule(
                    client,
                    token,
                    database,
                    adminId
                )
/*
                // Перевіряємо дні народження.
                processBirthdaySchedule(
                    client,
                    token,
                    database,
                    adminId
                )*/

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
