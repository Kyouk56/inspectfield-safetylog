package com.safetylog.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectionPdfGeneratorTest {

    @Test
    fun shortNotesStayOnOneLine() {
        assertEquals(listOf("Notes: OK"), wrapAndEllipsize("Notes: OK", maxChars = 20, maxLines = 3))
        assertEquals(emptyList<String>(), wrapAndEllipsize("   ", maxChars = 20, maxLines = 3))
    }

    @Test
    fun longDeficiencyNotesWrapAndEllipsizeInsteadOfSilentlyTruncating() {
        val notes = "Notes: " + "Pressure gauge cracked and pin seal missing; replace extinguisher and re-test with supervisor. ".repeat(3)
        val lines = wrapAndEllipsize(notes, maxChars = 30, maxLines = 3)

        assertEquals(3, lines.size)
        assertTrue(lines.all { it.length <= 30 })
        assertTrue(lines.first().startsWith("Notes: Pressure"))
        assertTrue("text that does not fit must be marked, not silently dropped", lines.last().endsWith("\u2026"))
    }

    @Test
    fun notesThatFitExactlyAreNotEllipsized() {
        val lines = wrapAndEllipsize("Notes: replacement ordered", maxChars = 20, maxLines = 3)
        assertEquals(listOf("Notes: replacement", "ordered"), lines)
        assertTrue(lines.none { it.endsWith("\u2026") })
    }


    @Test
    fun tagIdsAreSanitizedForPdfFilenames() {
        assertEquals("FEEXT12", sanitizePdfFileNamePart("FE/EXT\\12"))
        assertEquals("FE-TEST-01", sanitizePdfFileNamePart("FE-TEST-01"))
        assertEquals("etcpasswd", sanitizePdfFileNamePart("../../etc/passwd"))
        assertFalse(sanitizePdfFileNamePart("..\\..\\").contains(".."))
        assertFalse(sanitizePdfFileNamePart("A:B*C?D\"E<F>G|H").contains(":"))
    }

    @Test
    fun blankTagIdFallsBackToSafeName() {
        assertEquals("asset", sanitizePdfFileNamePart(""))
        assertEquals("asset", sanitizePdfFileNamePart("   "))
        assertEquals("asset", sanitizePdfFileNamePart(".."))
    }
}
