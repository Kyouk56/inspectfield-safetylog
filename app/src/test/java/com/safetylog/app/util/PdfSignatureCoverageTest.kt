package com.safetylog.app.util

import com.safetylog.app.data.model.InspectionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfSignatureCoverageTest {

    private fun record(syncId: String, sig: String) = InspectionRecord(
        syncId = syncId,
        equipmentId = 1L,
        isPressureOk = true,
        isHoseIntact = true,
        isPinSealed = true,
        isSignagePresent = true,
        isAccessUnobstructed = true,
        overallStatus = "PASSED",
        signaturePath = sig
    )

    @Test
    fun importedRecordsWithBlankSignaturesReportNothingRecorded() {
        val coverage = signatureCoverage(
            listOf(record("a", ""), record("b", "")),
            fileExists = { false }
        )
        assertEquals(2, coverage.recordsCount)
        assertEquals(0, coverage.signedCount)
        assertEquals(2, coverage.missingCount)
        assertNull(coverage.sharedPath)
        assertTrue(coverage.noSignaturesRecorded)
        assertFalse(coverage.allSignedWithSameFile)
    }

    @Test
    fun mixedSignaturesAreNotTreatedAsOneSharedSignature() {
        val coverage = signatureCoverage(
            listOf(record("a", "/sig1.png"), record("b", "/sig2.png")),
            fileExists = { true }
        )
        assertEquals(2, coverage.signedCount)
        assertNull("different files must never be presented as one shared signature", coverage.sharedPath)
        assertFalse(coverage.allSignedWithSameFile)
    }

    @Test
    fun missingFileIsNotCountedAsSigned() {
        val coverage = signatureCoverage(
            listOf(record("a", "/sig1.png"), record("b", "/missing.png")),
            fileExists = { path -> path == "/sig1.png" }
        )
        assertEquals(1, coverage.signedCount)
        assertEquals(1, coverage.missingCount)
        assertNull(coverage.sharedPath)
    }

    @Test
    fun identicalExistingSignatureForAllRecordsMayBeShared() {
        val coverage = signatureCoverage(
            listOf(record("a", "/sig1.png"), record("b", "/sig1.png")),
            fileExists = { true }
        )
        assertEquals("/sig1.png", coverage.sharedPath)
        assertTrue(coverage.allSignedWithSameFile)
        assertFalse(coverage.noSignaturesRecorded)
    }
}
