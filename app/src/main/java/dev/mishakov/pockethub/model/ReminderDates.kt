package dev.mishakov.pockethub.model

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

enum class RepeatRule(val key: String, val title: String) {
    ONCE("once", "Без повтора"),
    DAILY("daily", "Ежедневно"),
    WEEKLY("weekly", "Еженедельно"),
    MONTHLY("monthly", "Ежемесячно"),
    YEARLY("yearly", "Ежегодно");

    companion object {
        fun fromKey(key: String): RepeatRule = entries.firstOrNull { it.key == key } ?: ONCE
    }
}

object ReminderDates {
    private val storage = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val display = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.forLanguageTag("ru-RU"))

    fun formatStorage(date: LocalDateTime): String =
        date.withSecond(0).withNano(0).format(storage)

    fun parseStorage(value: String): LocalDateTime? =
        try {
            LocalDateTime.parse(value, storage)
        } catch (_: DateTimeParseException) {
            null
        }

    fun formatDisplay(value: String): String =
        parseStorage(value)?.format(display) ?: "Некорректная дата"

    // Preserve the original anchors for 31st-of-month and leap-day recurrences.
    fun repeatDay(rule: RepeatRule, date: LocalDateTime): Int? =
        if (rule == RepeatRule.MONTHLY || rule == RepeatRule.YEARLY) date.dayOfMonth else null

    fun repeatMonth(rule: RepeatRule, date: LocalDateTime): Int? =
        if (rule == RepeatRule.YEARLY) date.monthValue else null
}
