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
    const val TIME_PATTERN = "hh:mm a"

    // Deprecated fixed-day mapping kept for callers that display nominal lengths.
    // [nextReview] uses calendar months/years so due dates do not drift.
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

    /**
     * Calendar-based schedule: month/year frequencies advance by calendar months/years
     * (Calendar clamps day-of-month, e.g. Jan 31 + 1 month -> Feb 28/29) instead of fixed
     * 30/365-day steps that drift the due date around the year.
     */
    fun nextReview(
        frequency: String,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Pair<String, Long> {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis
            when (frequency) {
                "Monthly" -> add(Calendar.MONTH, 1)
                "Quarterly" -> add(Calendar.MONTH, 3)
                "Semi-Annually" -> add(Calendar.MONTH, 6)
                "Annually" -> add(Calendar.YEAR, 1)
                else -> add(Calendar.DAY_OF_YEAR, frequencyDays(frequency))
            }
        }
        val format = SimpleDateFormat(DATE_PATTERN, Locale.US).apply { this.timeZone = timeZone }
        return Pair(format.format(Date(cal.timeInMillis)), cal.timeInMillis)
    }

    /**
     * Epoch millis for a formatted review date ("MMM dd, yyyy") plus an optional
     * "hh:mm a" time, in [timeZone]. Returns null when either part is missing or does
     * not parse strictly.
     */
    fun timestampFor(
        dateText: String,
        timeText: String?,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        val date = dateText.trim()
        val time = timeText?.trim()
        if (date.isEmpty() || time.isNullOrEmpty()) return null
        return try {
            val format = SimpleDateFormat("$DATE_PATTERN $TIME_PATTERN", Locale.US).apply {
                this.timeZone = timeZone
                isLenient = false
            }
            format.parse("$date $time")?.time
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Next review for an asset: the advanced due date combined with the asset's assigned
     * review time of day (so a 09:00 AM asset stays due at 09:00 AM). Falls back to
     * "now + frequency" when the assigned time is missing or unparsable.
     */
    fun nextReviewForAsset(
        frequency: String,
        assignedReviewTime: String?,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Pair<String, Long> {
        val (date, fallbackTimestamp) = nextReview(frequency, nowMillis, timeZone)
        val timestamp = timestampFor(date, assignedReviewTime, timeZone) ?: fallbackTimestamp
        return Pair(date, timestamp)
    }
}
