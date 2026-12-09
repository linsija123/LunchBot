package com.lunchbot.birthday

import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDate

data class Birthday(
    val name: String,
    val day: Int,
    val month: Int,
    val birthYear: Int
)

object BirthdaySource {

    private const val SPREADSHEET_ID =
        "1lzxfmTuWKg9x41ICZslq1Ta3gY0MKrBCZKxrRY1T9pY"
    private const val SHEET_NAME = "Ответы на форму (1)"
    private const val NAME_COLUMN = "B"
    private const val BIRTHDAY_COLUMN = "C"
    private const val FIRST_DATA_ROW = 2
    private const val SHEETS_SCOPE =
        "https://www.googleapis.com/auth/spreadsheets.readonly"

    private val monthNames = mapOf(
        // Українська
        "січня" to 1,
        "лютого" to 2,
        "березня" to 3,
        "квітня" to 4,
        "травня" to 5,
        "червня" to 6,
        "липня" to 7,
        "серпня" to 8,
        "вересня" to 9,
        "жовтня" to 10,
        "листопада" to 11,
        "грудня" to 12,
        // Русский
        "января" to 1,
        "февраля" to 2,
        "марта" to 3,
        "апреля" to 4,
        "мая" to 5,
        "июня" to 6,
        "июля" to 7,
        "августа" to 8,
        "сентября" to 9,
        "октября" to 10,
        "ноября" to 11,
        "декабря" to 12
    )

    suspend fun loadBirthdays(): List<Birthday> {
        val credentials = GoogleCredentials
            .getApplicationDefault()
            .createScoped(listOf(SHEETS_SCOPE)
            )
        credentials.refreshIfExpired()

        val accessToken = credentials.accessToken?.tokenValue
            ?: error("Google access token is unavailable")

        val range = "'${SHEET_NAME.replace("'", "''")}'!" +
                "$NAME_COLUMN$FIRST_DATA_ROW:$BIRTHDAY_COLUMN"
        val encodedRange = URLEncoder.encode(range, StandardCharsets.UTF_8)
        val url = "https://sheets.googleapis.com/v4/spreadsheets/" +
                "$SPREADSHEET_ID/values/$encodedRange"

        val client = HttpClient(CIO)
        try {
            val response = client.get(url) {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
            }

            check(response.status.value in 200..299) {
                "Google Sheets API error: ${response.status} ${response.bodyAsText()}"
            }

            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val rows = json["values"]?.jsonArray ?: return emptyList()

            return rows.mapNotNull { row ->
                val cells = row.jsonArray
                val rawName = cells.getOrNull(0)
                    ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val birthdayText = cells.getOrNull(1)
                    ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

                if (rawName.isBlank() || birthdayText.isBlank()) {
                    return@mapNotNull null
                }

                val date = parseBirthdayDate(birthdayText)
                if (date == null) {
                    // Skip only this row; one malformed date must not stop the bot.
                    println("Skipping invalid birthday date for $rawName: '$birthdayText'")
                    return@mapNotNull null
                }

                Birthday(
                    name = formatChildName(rawName),
                    day = date.dayOfMonth,
                    month = date.monthValue,
                    birthYear = date.year
                )
            }
        } finally {
            client.close()
        }
    }

    /**
     * The sheet stores names as "Surname Firstname" or just "Firstname".
     * In the first case, display "Firstname S.".
     */
    private fun formatChildName(rawName: String): String {
        val parts = rawName.trim().split(Regex("\\s+")).filter { it.isNotBlank() }

        if (parts.size < 2) return parts.firstOrNull().orEmpty()

        val surname = parts.first()
        val firstName = parts.drop(1).joinToString(" ")

        return "$firstName ${surname.first().uppercase()}."
    }

    private fun parseBirthdayDate(value: String): LocalDate? {
        val normalized = value.trim().lowercase().replace('ё', 'е')

        // Examples: 19 вересня 2022, 19 сентября 2022.
        val namedMonthRegex = Regex("""^(\d{1,2})\s+([а-яіїє]+)\s+(\d{4})$""")
        val namedMatch = namedMonthRegex.matchEntire(normalized)
        if (namedMatch != null) {
            val day = namedMatch.groupValues[1].toInt()
            val month = monthNames[namedMatch.groupValues[2]] ?: return null
            val year = namedMatch.groupValues[3].toInt()
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }

        // Examples: 22.10.2023, 6.07.2023, 04 12 2023,
        // 30-01-2021, 2023-10-22.
        val numericRegex =
            Regex("""^(\d{1,4})[./\s-]+(\d{1,2})[./\s-]+(\d{1,4})$""")
        val numericMatch = numericRegex.matchEntire(normalized) ?: return null

        val first = numericMatch.groupValues[1].toInt()
        val second = numericMatch.groupValues[2].toInt()
        val third = numericMatch.groupValues[3].toInt()

        return runCatching {
            if (numericMatch.groupValues[1].length == 4) {
                LocalDate.of(first, second, third)
            } else {
                LocalDate.of(third, second, first)
            }
        }.getOrNull()
    }
}
