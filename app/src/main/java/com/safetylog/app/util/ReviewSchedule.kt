package com.safetylog.app.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Next-review scheduling shared by the equipment form and the inspection flow.
 *
 * All date math and formatting uses the device's local timezone, matching the form's
 * "MMM dd, yyyy" display and its "MMM dd, yyyy hh:mm a" re-parse back into
 * nextReviewTimestamp. The inspection flow previously used a UTC calendar, so an evening
 * inspection (e.g. 20:00 America/New_York is already the next day in UTC) advanced the
 * displayed due date by an extra day.
 */
object ReviewSchedule {
    const val DATE_PATTERN = "MMM dd, yyyy"

    fun frequencyDays(frequency: String): Int = when (frequency) {
        "Daily" -> 1
        "Weekly" -> 7
        "Bi-Weekly" -> 14
        "Monthly" -> 30
        "Quarterly" -> 90
        "Semi-Annually" -> 180
        "Annually" -> 365
        else -> 30
    }

    /** Formatted due date and epoch millis for "now + frequency" evaluated in [timeZone]. */
    fun nextReview(
        frequency: String,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Pair<String, Long> {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, frequencyDays(frequency))
        }
        val format = SimpleDateFormat(DATE_PATTERN, Locale.US).apply { this.timeZone = timeZone }
        return Pair(format.format(Date(cal.timeInMillis)), cal.timeInMillis)
    }
}
