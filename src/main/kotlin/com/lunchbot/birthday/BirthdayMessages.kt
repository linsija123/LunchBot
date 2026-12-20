package com.lunchbot.birthday

import java.time.LocalDate
import java.time.Month

object BirthdayMessages {
    private val monthNames = mapOf(
        Month.JANUARY to "січня",
        Month.FEBRUARY to "лютого",
        Month.MARCH to "березня",
        Month.APRIL to "квітня",
        Month.MAY to "травня",
        Month.JUNE to "червня",
        Month.JULY to "липня",
        Month.AUGUST to "серпня",
        Month.SEPTEMBER to "вересня",
        Month.OCTOBER to "жовтня",
        Month.NOVEMBER to "листопада",
        Month.DECEMBER to "грудня"
    )

    fun monthlyList(
        birthdays: List<Birthday>,
        educators: List<EducatorBirthday>,
        month: Month,
        currentYear: Int
    ): String {
        val monthName = monthNames.getValue(month)
        val childEntries = birthdays
            .filter { it.month == month.value }
            .sortedWith(compareBy<Birthday> { it.day }.thenBy { it.name })
        val educatorEntries = educators
            .filter { it.month == month.value }
            .sortedWith(compareBy<EducatorBirthday> { it.day }.thenBy { it.name })

        return buildString {
            append("🎂 У $monthName святкують дні народження:")
            if (childEntries.isNotEmpty()) {
                append("\n\n")
                childEntries.forEachIndexed { index, birthday ->
                    if (index > 0) append('\n')
                    val age = currentYear - birthday.birthYear
                    append("🎁 ${birthday.name} — ${birthday.day} $monthName (${age} ${yearWord(age)})")
                }
            }

            if (educatorEntries.isNotEmpty()) {
                append("\n\n🎉 Також у $monthName святкують дні народження вихователі:")
                append("\n\n")
                educatorEntries.forEachIndexed { index, educator ->
                    if (index > 0) append('\n')
                    append("🎈 ${educator.name} — ${educator.day} $monthName")
                }
            }

            append("\n\nБудь ласка, не забудьте здійснити оплату. Дякуємо! 💛")
        }
    }

    fun educatorReminder(
        birthdays: List<Birthday>,
        birthdayDate: LocalDate
    ): String {
        val names = birthdays
            .filter { it.month == birthdayDate.monthValue && it.day == birthdayDate.dayOfMonth }
            .map { it.name }
            .distinct()

        if (names.isEmpty()) return ""

        val namesText = when (names.size) {
            1 -> names.first()
            else -> names.dropLast(1).joinToString(", ") + " та " + names.last()
        }
        val dateText = "${birthdayDate.dayOfMonth} ${monthNames.getValue(birthdayDate.month)}"
        return "🎂 У $namesText день народження через 3 дні — $dateText!"
    }

    private fun yearWord(age: Int): String {
        val lastDigit = age % 10
        return when {
            lastDigit in 2..4 -> "роки"
            else -> "років"
        }
    }
}
