package com.lunchbot.birthday


import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    println("=== Google Sheets birthday test ===")

    try {
        val birthdays = BirthdaySource.loadBirthdays()

        println("Successfully loaded: ${birthdays.size} birthdays")

        birthdays.forEach { birthday ->
            println(
                "${birthday.name} — " +
                        "%02d.%02d".format(birthday.day, birthday.month)
            )
        }

        println("=== TEST SUCCESS ===")
    } catch (e: Exception) {
        println("=== TEST FAILED ===")
        e.printStackTrace()
    }
}
