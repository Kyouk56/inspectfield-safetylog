package com.safetylog.app.ui.equipment

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class EquipmentDatePickerTest {

    private val fallback = 1_700_000_000_000L

    @Test
    fun storedReviewDateParsesToUtcMidnight() {
        val millis = storedDateToUtcMillis("Nov 19, 2026", "MMM dd, yyyy", fallback)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
        assertEquals(2026, cal.get(Calendar.YEAR))
        assertEquals(Calendar.NOVEMBER, cal.get(Calendar.MONTH))
        assertEquals(19, cal.get(Calendar.DAY_OF_MONTH))
        assertEquals(0, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, cal.get(Calendar.MINUTE))
    }

    @Test
    fun storedInstallDateParsesIsoPattern() {
        val millis = storedDateToUtcMillis("2024-03-05", "yyyy-MM-dd", fallback)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
        assertEquals(2024, cal.get(Calendar.YEAR))
        assertEquals(Calendar.MARCH, cal.get(Calendar.MONTH))
        assertEquals(5, cal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun blankOrInvalidFallsBackSafely() {
        assertEquals(fallback, storedDateToUtcMillis("", "MMM dd, yyyy", fallback))
        assertEquals(fallback, storedDateToUtcMillis("   ", "MMM dd, yyyy", fallback))
        assertEquals(fallback, storedDateToUtcMillis("not a date", "MMM dd, yyyy", fallback))
        assertEquals(fallback, storedDateToUtcMillis("Feb 30, 2026", "MMM dd, yyyy", fallback))
    }
}
