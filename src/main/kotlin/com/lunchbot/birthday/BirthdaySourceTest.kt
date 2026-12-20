package com.lunchbot.birthday

import kotlinx.coroutines.runBlocking
import java.time.Month

fun main() = runBlocking {
    println("=== Google Sheets birthday test ===")

    try {
        // Завантажуємо дні народження дітей та вихователів
        val birthdays = BirthdaySource.loadBirthdays()
        val educators = BirthdaySource.loadEducators()

        println("Дітей завантажено: ${birthdays.size}")
        println("Вихователів завантажено: ${educators.size}")

        println("\n=== ПЕРЕВІРКА ПОВНОТИ ДАНИХ ===")

        birthdays.forEach {
            println("Дитина: ${it.name} — %02d.%02d".format(it.day, it.month))
        }

        educators.forEach {
            println("Вихователь: ${it.name} — %02d.%02d".format(it.day, it.month))
        }

        // Формуємо повідомлення на січень 2027 року
        val message = BirthdayMessages.monthlyList(
            birthdays,
            educators,
            Month.JANUARY,
            2027
        )

        println("\n=== ПОВІДОМЛЕННЯ ДЛЯ TELEGRAM ===")
        if (message.isBlank()) {
            println("На січень немає днів народження.")
        } else {
            println(message)
        }

        println("\n=== TEST SUCCESS ===")

    } catch (e: Exception) {
        println("=== TEST FAILED ===")
        e.printStackTrace()
    }
}