package com.shomer.email.ui

import android.icu.text.DateTimePatternGenerator
import android.os.Build
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object MessageDateLabel {
    private const val YEAR_WINDOW_MS = 365L * 24 * 60 * 60 * 1000

    fun inbox(
        millis: Long, now: Long, use24Hour: () -> Boolean,
        locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault()
    ): String {
        if (millis <= 0) return ""
        val skeleton = when {
            now - millis > YEAR_WINDOW_MS -> "yMMMd"
            use24Hour() -> "MMMdHm"
            else -> "MMMdhm"
        }
        return format(millis, locale, zone, skeleton)
    }

    fun reader(
        millis: Long, use24Hour: Boolean,
        locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault()
    ): String {
        if (millis <= 0) return ""
        return format(millis, locale, zone, if (use24Hour) "yMMMEdHm" else "yMMMEdhm")
    }

    private fun format(millis: Long, locale: Locale, zone: TimeZone, skeleton: String): String {
        val pattern = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            DateTimePatternGenerator.getInstance(locale).getBestPattern(skeleton)
        } else {
            DateFormat.getBestDateTimePattern(locale, skeleton)
        }
        return SimpleDateFormat(pattern, locale)
            .apply { timeZone = zone }
            .format(Date(millis))
    }
}
