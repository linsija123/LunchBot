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

data class EducatorBirthday(
    val name: String,
    val day: Int,
    val month: Int
)

object BirthdaySource {
    private const val SPREADSHEET_ID = "1lzxfmTuWKg9x41ICZslq1Ta3gY0MKrBCZKxrRY1T9pY"
    private const val CHILDREN_SHEET_NAME = "Ответы на форму (1)"
    private const val EDUCATORS_SHEET_NAME = "educators"
    private const val NAME_COLUMN = "B"
    private const val BIRTHDAY_COLUMN = "C"
    private const val FIRST_DATA_ROW = 2
    private const val SHEETS_SCOPE = "https://www.googleapis.com/auth/spreadsheets.readonly"

    private val monthNames = mapOf(
        "січня" to 1, "лютого" to 2, "березня" to 3, "квітня" to 4,
        "травня" to 5, "червня" to 6, "липня" to 7, "серпня" to 8,
        "вересня" to 9, "жовтня" to 10, "листопада" to 11, "грудня" to 12,
        "января" to 1, "февраля" to 2, "марта" to 3, "апреля" to 4,
        "мая" to 5, "июня" to 6, "июля" to 7, "августа" to 8,
        "сентября" to 9, "октября" to 10, "ноября" to 11, "декабря" to 12
    )

    suspend fun loadBirthdays(): List<Birthday> {
        val rows = loadRows(CHILDREN_SHEET_NAME)
        return rows.mapNotNull { cells ->
            val rawName = cells.getOrNull(0)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val dateText = cells.getOrNull(1)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (rawName.isBlank() || dateText.isBlank()) return@mapNotNull null

            val date = parseBirthdayDate(dateText)
            if (date == null) {
                println("Пропущено некоректну дату дитини $rawName: '$dateText'")
                return@mapNotNull null
            }

            Birthday(
                name = formatChildName(rawName),
                day = date.dayOfMonth,
                month = date.monthValue,
                birthYear = date.year
            )
        }
    }

    suspend fun loadEducators(): List<EducatorBirthday> {
        val rows = loadRows(EDUCATORS_SHEET_NAME)
        return rows.mapNotNull { cells ->
            val name = cells.getOrNull(0)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val dateText = cells.getOrNull(1)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isBlank() || dateText.isBlank()) return@mapNotNull null

            val parsed = parseDayMonth(dateText)
            if (parsed == null) {
                println("Пропущено некоректну дату вихователя $name: '$dateText'")
                return@mapNotNull null
            }

            EducatorBirthday(name = name, day = parsed.first, month = parsed.second)
        }
    }

    private suspend fun loadRows(sheetName: String): List<kotlinx.serialization.json.JsonArray> {
        val credentials = GoogleCredentials.getApplicationDefault()
            .createScoped(listOf(SHEETS_SCOPE))
        credentials.refreshIfExpired()
        val accessToken = credentials.accessToken?.tokenValue
            ?: error("Google access token is unavailable")

        val range = "'${sheetName.replace("'", "''")}'!$NAME_COLUMN$FIRST_DATA_ROW:$BIRTHDAY_COLUMN"
        val encodedRange = URLEncoder.encode(range, StandardCharsets.UTF_8)
        val url = "https://sheets.googleapis.com/v4/spreadsheets/$SPREADSHEET_ID/values/$encodedRange"

        val client = HttpClient(CIO)
        try {
            val response = client.get(url) {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
            }
            check(response.status.value in 200..299) {
                "Google Sheets API error for '$sheetName': ${response.status} ${response.bodyAsText()}"
            }
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            return json["values"]?.jsonArray?.mapNotNull {
                it as? kotlinx.serialization.json.JsonArray
            } ?: emptyList()
        } finally {
            client.close()
        }
    }

    private fun formatChildName(rawName: String): String {
        val parts = rawName.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (parts.size < 2) return parts.firstOrNull().orEmpty()
        val surname = parts.first()
        val firstName = parts.drop(1).joinToString(" ")
        return "$firstName ${surname.first().uppercase()}."
    }

    private fun parseDayMonth(value: String): Pair<Int, Int>? {
        val match = Regex("""^(\d{1,2})[./\s-]+(\d{1,2})$""").matchEntire(value.trim())
            ?: return null
        val day = match.groupValues[1].toInt()
        val month = match.groupValues[2].toInt()
        return runCatching {
            LocalDate.of(2000, month, day)
            day to month
        }.getOrNull()
    }

    private fun parseBirthdayDate(value: String): LocalDate? {
        val normalized = value.trim().lowercase().replace('ё', 'е')
        val namedMatch = Regex("""^(\d{1,2})\s+([а-яіїє]+)\s+(\d{4})$""")
            .matchEntire(normalized)
        if (namedMatch != null) {
            val day = namedMatch.groupValues[1].toInt()
            val month = monthNames[namedMatch.groupValues[2]] ?: return null
            val year = namedMatch.groupValues[3].toInt()
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }

        val numericMatch = Regex("""^(\d{1,4})[./\s-]+(\d{1,2})[./\s-]+(\d{1,4})$""")
            .matchEntire(normalized) ?: return null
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
