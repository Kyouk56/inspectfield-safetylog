package com.safetylog.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.safetylog.app.BuildConfig

class ComplianceLabelsTest {

    @Test
    fun emptyHeroDoesNotShowHundredPercent() {
        val summary = ComplianceLabels.hero(total = 0, passed = 0)
        assertEquals("—", summary.rateText)
        assertEquals("NO AUDITS", summary.label)
        assertEquals(ComplianceLabels.Tone.NEUTRAL, summary.tone)
        assertEquals(0f, summary.progress, 0.0001f)
    }

    @Test
    fun heroScoresPassedAndDeficientTones() {
        val ready = ComplianceLabels.hero(total = 10, passed = 9)
        assertEquals("90%", ready.rateText)
        assertEquals("AUDIT READY", ready.label)
        assertEquals(ComplianceLabels.Tone.PASSED, ready.tone)

        val deficient = ComplianceLabels.hero(total = 10, passed = 4)
        assertEquals("40%", deficient.rateText)
        assertEquals("DEFICIENT", deficient.label)
        assertEquals(ComplianceLabels.Tone.DEFICIENT, deficient.tone)
    }

    @Test
    fun emptyPeriodBadgeShowsNoRecords() {
        val badge = ComplianceLabels.periodBadge(total = 0, passed = 0)
        assertEquals("NO RECORDS", badge.rateText)
        assertEquals(ComplianceLabels.Tone.NEUTRAL, badge.tone)
    }

    @Test
    fun periodBadgeComputesRate() {
        val badge = ComplianceLabels.periodBadge(total = 4, passed = 3)
        assertEquals("75% COMPLIANT", badge.rateText)
        assertEquals(ComplianceLabels.Tone.DEFICIENT, badge.tone)

        val good = ComplianceLabels.periodBadge(total = 20, passed = 19)
        assertEquals("95% COMPLIANT", good.rateText)
        assertEquals(ComplianceLabels.Tone.PASSED, good.tone)
    }

    @Test
    fun releaseCancellationPointsAtPlayStoreForThisPackage() {
        assertTrue(PLAY_SUBSCRIPTIONS_URL.startsWith("https://play.google.com/store/account/subscriptions"))
        // Derived from the build's application id, so a package rename cannot leave the
        // Play subscription link pointing at another app.
        assertTrue(
            "Play subscriptions URL must carry this build's application id",
            PLAY_SUBSCRIPTIONS_URL.contains("package=${BuildConfig.APPLICATION_ID}")
        )
        assertTrue(PLAY_SUBSCRIPTIONS_URL.contains("com.safetylog.inspection.app"))
        assertTrue(SUBSCRIPTION_MANAGED_BY_PLAY_COPY.contains("Google Play"))
    }
}
