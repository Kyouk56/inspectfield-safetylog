package com.safetylog.app.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ReviewScheduleTest {

    @Test
    fun eveningInspectionInNewYorkDoesNotAdvanceAnExtraDay() {
        // 20:00 EST on Dec 27 is already Dec 28 in UTC. The old UTC calendar showed Jan 27;
        // the local-timezone calendar schedule keeps the displayed date one local month out.
        val newYork = TimeZone.getTimeZone("America/New_York")
        val now = Calendar.getInstance(newYork).apply {
            clear()
            set(2026, Calendar.DECEMBER, 27, 20, 0, 0)
        }.timeInMillis

        val (date, timestamp) = ReviewSchedule.nextReview("Monthly", now, newYork)
        assertEquals("Jan 27, 2027", date)
        val expectedTimestamp = Calendar.getInstance(newYork).apply {
            timeInMillis = now
            add(Calendar.MONTH, 1)
        }.timeInMillis
        assertEquals(expectedTimestamp, timestamp)

        // Documents the UTC/local difference this guards against: 20:00 EST is already
        // Dec 28 in UTC, so a UTC calendar schedules one local day later (Jan 28).
        assertEquals(
            "Jan 28, 2027",
            ReviewSchedule.nextReview("Monthly", now, TimeZone.getTimeZone("UTC")).first
        )
    }

    @Test
    fun monthlyAndYearlyFrequenciesUseCalendarMonthsWithoutDrift() {
        val utc = TimeZone.getTimeZone("UTC")
        fun millisAt(y: Int, m: Int, d: Int, h: Int = 12) = Calendar.getInstance(utc).apply {
            clear()
            set(y, m, d, h, 0, 0)
        }.timeInMillis

        // Jan 31 + 1 month clamps to Feb 28 (non-leap) / Feb 29 (leap).
        assertEquals("Feb 28, 2027", ReviewSchedule.nextReview("Monthly", millisAt(2027, Calendar.JANUARY, 31), utc).first)
        assertEquals("Feb 29, 2028", ReviewSchedule.nextReview("Monthly", millisAt(2028, Calendar.JANUARY, 31), utc).first)
        // Quarterly / semi-annual advance by calendar months, not 90/180 days.
        assertEquals("Apr 30, 2027", ReviewSchedule.nextReview("Quarterly", millisAt(2027, Calendar.JANUARY, 31), utc).first)
        assertEquals("Jul 31, 2027", ReviewSchedule.nextReview("Semi-Annually", millisAt(2027, Calendar.JANUARY, 31), utc).first)
        // Annually keeps the month/day across a leap year (no 365-day walk to Mar 1).
        assertEquals("Feb 28, 2029", ReviewSchedule.nextReview("Annually", millisAt(2028, Calendar.FEBRUARY, 29), utc).first)
        assertEquals("Mar 01, 2028", ReviewSchedule.nextReview("Annually", millisAt(2027, Calendar.MARCH, 1), utc).first)
    }

    @Test
    fun frequencyMappingMatchesFormOptions() {
        assertEquals(1, ReviewSchedule.frequencyDays("Daily"))
        assertEquals(7, ReviewSchedule.frequencyDays("Weekly"))
        assertEquals(14, ReviewSchedule.frequencyDays("Bi-Weekly"))
        assertEquals(30, ReviewSchedule.frequencyDays("Monthly"))
        assertEquals(90, ReviewSchedule.frequencyDays("Quarterly"))
        assertEquals(180, ReviewSchedule.frequencyDays("Semi-Annually"))
        assertEquals(365, ReviewSchedule.frequencyDays("Annually"))
        assertEquals(30, ReviewSchedule.frequencyDays("Unknown"))
    }

    @Test
    fun defaultFormReviewDateIsLocalTodayPlusFrequency() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = Calendar.getInstance(utc).apply {
            clear()
            set(2026, Calendar.JANUARY, 1, 12, 0, 0)
        }.timeInMillis
        assertEquals("Jan 08, 2026", ReviewSchedule.nextReview("Weekly", now, utc).first)
        assertEquals("Jan 01, 2027", ReviewSchedule.nextReview("Annually", now, utc).first)
    }

    @Test
    fun nextReviewForAssetUsesAssignedReviewTime() {
        val newYork = TimeZone.getTimeZone("America/New_York")
        val now = Calendar.getInstance(newYork).apply {
            clear()
            set(2026, Calendar.DECEMBER, 27, 20, 0, 0)
        }.timeInMillis

        val (date, timestamp) = ReviewSchedule.nextReviewForAsset("Monthly", "09:00 AM", now, newYork)
        assertEquals("Jan 27, 2027", date)
        val expected = Calendar.getInstance(newYork).apply {
            clear()
            set(2027, Calendar.JANUARY, 27, 9, 0, 0)
        }.timeInMillis
        assertEquals("due timestamp must use the asset's 09:00 AM review time", expected, timestamp)
    }

    @Test
    fun nextReviewForAssetFallsBackWhenTimeIsMissingOrUnparsable() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = Calendar.getInstance(utc).apply {
            clear()
            set(2026, Calendar.JANUARY, 1, 12, 30, 0)
        }.timeInMillis
        val fallback = ReviewSchedule.nextReview("Weekly", now, utc)

        assertEquals(fallback, ReviewSchedule.nextReviewForAsset("Weekly", null, now, utc))
        assertEquals(fallback, ReviewSchedule.nextReviewForAsset("Weekly", "   ", now, utc))
        assertEquals(fallback, ReviewSchedule.nextReviewForAsset("Weekly", "25:99 XM", now, utc))
    }

    @Test
    fun timestampForRejectsImpossibleDatesAndTimes() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals(null, ReviewSchedule.timestampFor("", "09:00 AM", utc))
        assertEquals(null, ReviewSchedule.timestampFor("Jan 26, 2027", "", utc))
        assertEquals(null, ReviewSchedule.timestampFor("Feb 31, 2027", "09:00 AM", utc))
        assertEquals(null, ReviewSchedule.timestampFor("Jan 26, 2027", "13:00 PM", utc))
        assertEquals(
            Calendar.getInstance(utc).apply {
                clear()
                set(2027, Calendar.JANUARY, 26, 17, 30, 0)
            }.timeInMillis,
            ReviewSchedule.timestampFor("Jan 26, 2027", "05:30 PM", utc)
        )
    }
}
