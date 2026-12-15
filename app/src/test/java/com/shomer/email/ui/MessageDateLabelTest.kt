package com.shomer.email.ui

import android.app.Application
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class MessageDateLabelTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val sample = Instant.parse("2025-03-04T13:05:00Z").toEpochMilli()
    private val year = 365L * 24 * 60 * 60 * 1000

    @Test fun inboxAndReaderUseTheLocaleDayAndMonthOrder() {
        for ((locale, dayFirst) in listOf(Locale.UK to true, Locale.US to false)) {
            for (label in listOf(
                MessageDateLabel.inbox(sample, sample, { true }, locale, utc),
                MessageDateLabel.reader(sample, true, locale, utc)
            )) {
                val day = requireNotNull(Regex("\\b0?4\\b").find(label)) { "day missing in: $label" }.range.first
                val month = label.indexOf("Mar")
                assertTrue(month >= 0)
                assertEquals(dayFirst, day < month)
            }
        }
    }

    @Test fun inboxKeepsTheStrictAgeBoundaryAndMissingAndFutureBehavior() {
        assertEquals("", MessageDateLabel.inbox(0, sample, { error("missing date must not query time settings") }, Locale.UK, utc))
        assertEquals("", MessageDateLabel.reader(-1, true, Locale.UK, utc))
        for (now in listOf(sample - 10, sample + year)) {
            val recent = MessageDateLabel.inbox(sample, now, { true }, Locale.UK, utc)
            assertTrue(recent, recent.contains("13:05"))
            assertFalse(recent.contains("2025"))
        }
        val old = MessageDateLabel.inbox(sample, sample + year + 1, { error("old date must not query time settings") }, Locale.UK, utc)
        assertTrue(old.contains("2025"))
        assertFalse(old.contains(":"))
    }

    @Test fun explicitClockPreferenceAndReaderDetailsAreRetained() {
        for ((clock, use24Hour) in listOf("13:05" to true, "1:05" to false)) {
            val inbox = MessageDateLabel.inbox(sample, sample, { use24Hour }, Locale.US, utc)
            val reader = MessageDateLabel.reader(sample, use24Hour, Locale.US, utc)
            for (label in listOf(inbox, reader)) {
                assertTrue(label, label.contains(clock))
                assertEquals(!use24Hour, Regex("\\bPM\\b", RegexOption.IGNORE_CASE).containsMatchIn(label))
            }
            assertTrue(reader.contains("2025"))
            assertTrue(Regex("\\bTue", RegexOption.IGNORE_CASE).containsMatchIn(reader))
        }
    }
}
