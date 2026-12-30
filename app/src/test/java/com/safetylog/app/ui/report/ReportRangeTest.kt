package com.safetylog.app.ui.report

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ReportRangeTest {

    @Test
    fun last30And90DayRangesUseLocalCalendarDaysAcrossDst() {
        // DST springs forward 2027-03-14 in New York. 30 local days back from Mar 20 12:00
        // lands on Feb 18 12:00 local (not shifted an hour by fixed 30*24h millis).
        val ny = TimeZone.getTimeZone("America/New_York")
        val now = Calendar.getInstance(ny).apply {
            clear()
            set(2027, Calendar.MARCH, 20, 12, 0, 0)
        }.timeInMillis

        val range30 = ReportViewModel.rangeForPreset(ReportDatePreset.LAST_30_DAYS, now, ny)
        val start30 = Calendar.getInstance(ny).apply { timeInMillis = range30.startMillis }
        assertEquals(2027, start30.get(Calendar.YEAR))
        assertEquals(Calendar.FEBRUARY, start30.get(Calendar.MONTH))
        assertEquals(18, start30.get(Calendar.DAY_OF_MONTH))
        assertEquals(12, start30.get(Calendar.HOUR_OF_DAY))
        assertEquals(now, range30.endMillis)

        val range90 = ReportViewModel.rangeForPreset(ReportDatePreset.LAST_90_DAYS, now, ny)
        val start90 = Calendar.getInstance(ny).apply { timeInMillis = range90.startMillis }
        assertEquals(Calendar.DECEMBER, start90.get(Calendar.MONTH))
        assertEquals(20, start90.get(Calendar.DAY_OF_MONTH))
        assertEquals(12, start90.get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun thisMonthStartsAtLocalMidnightAndAllTimeStartsAtZero() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.MAY, 17, 15, 42, 10)
        }.timeInMillis

        val month = ReportViewModel.rangeForPreset(ReportDatePreset.THIS_MONTH, now, utc)
        val expectedStart = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.MAY, 1, 0, 0, 0)
        }.timeInMillis
        assertEquals(expectedStart, month.startMillis)
        assertEquals(now, month.endMillis)

        val all = ReportViewModel.rangeForPreset(ReportDatePreset.ALL_TIME, now, utc)
        assertEquals(0L, all.startMillis)
        assertEquals(now, all.endMillis)
    }

    @Test
    fun presetChangeResetsStaleGeneratingFlagAndPdfFile() {
        val range = ReportViewModel.rangeForPreset(
            ReportDatePreset.ALL_TIME,
            20L,
            TimeZone.getTimeZone("UTC")
        )
        val inFlight = ReportUiState(
            startDateMillis = 1L,
            endDateMillis = 2L,
            selectedPreset = ReportDatePreset.THIS_MONTH,
            isGeneratingPdf = true,
            generatedPdfFile = java.io.File("stale.pdf"),
            errorMessage = "old error"
        )

        val updated = ReportViewModel.stateForPreset(inFlight, ReportDatePreset.ALL_TIME, range)

        assertEquals(ReportDatePreset.ALL_TIME, updated.selectedPreset)
        assertEquals(0L, updated.startDateMillis)
        assertEquals(20L, updated.endDateMillis)
        org.junit.Assert.assertFalse("preset change must clear the stuck generating flag", updated.isGeneratingPdf)
        org.junit.Assert.assertNull("preset change must drop the stale PDF", updated.generatedPdfFile)
        org.junit.Assert.assertNull(updated.errorMessage)
    }

    @Test
    fun pdfResultIsCurrentOnlyWhenRangeGenerationAndRequestIdBothMatch() {
        org.junit.Assert.assertTrue(ReportViewModel.isPdfResultCurrent(3L, 3L, 7L, 7L))
        org.junit.Assert.assertFalse(
            "preset change invalidates the range generation",
            ReportViewModel.isPdfResultCurrent(3L, 4L, 7L, 7L)
        )
        org.junit.Assert.assertFalse(
            "a newer generatePdf request supersedes the older one",
            ReportViewModel.isPdfResultCurrent(3L, 3L, 6L, 7L)
        )
    }
}
