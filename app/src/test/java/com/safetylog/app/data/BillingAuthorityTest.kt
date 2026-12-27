package com.safetylog.app.data

import com.safetylog.app.data.auth.PlayBillingAndPolicyTest.FakePrefs
import com.safetylog.app.data.auth.SubscriptionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BillingAuthorityTest {

    @Test
    fun obfuscatedAccountIdMatchesServerContract() {
        // SHA-256("abc") — proves the value is lowercase hex SHA-256 of the lowercased, trimmed email.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            BillingRepository.obfuscatedAccountId("  ABC  ")
        )
        val canonical = BillingRepository.obfuscatedAccountId("inspector@example.com")
        assertEquals(canonical, BillingRepository.obfuscatedAccountId("  Inspector@Example.COM "))
        assertEquals(64, canonical.length)
        assertTrue(canonical.all { it in "0123456789abcdef" })
        assertFalse(canonical.contains("@"))
    }

    @Test
    fun releaseSeatSetterIsNoOpWhileAuthoritySyncApplies() {
        val repo = BillingRepository(FakePrefs(), debugMode = false)
        assertEquals(5, repo.enterpriseSeats.value)

        repo.setEnterpriseSeats(10)
        assertEquals("release seat setter must be a no-op", 5, repo.enterpriseSeats.value)

        repo.syncSeatsFromAuthority(10)
        assertEquals(10, repo.enterpriseSeats.value)
        repo.syncSeatsFromAuthority(0)
        assertEquals(1, repo.enterpriseSeats.value)
        repo.syncSeatsFromAuthority(500_000)
        assertEquals(100_000, repo.enterpriseSeats.value)
    }

    @Test
    fun debugSeatSetterStillSimulates() {
        val repo = BillingRepository(FakePrefs(), debugMode = true)
        repo.setEnterpriseSeats(10)
        assertEquals(10, repo.enterpriseSeats.value)
        repo.setEnterpriseSeats(0)
        assertEquals(1, repo.enterpriseSeats.value)
    }

    @Test
    fun onlyRecognisedSkusAreGrantedAndAcknowledged() {
        assertNull(BillingRepository.recognizedSku(emptyList()))
        assertNull(BillingRepository.recognizedSku(listOf("someone_elses_sku")))

        assertEquals(
            BillingRepository.SKU_AD_FREE,
            BillingRepository.recognizedSku(listOf(BillingRepository.SKU_AD_FREE))
        )
        assertEquals(
            BillingRepository.SKU_INDIVIDUAL_PRO,
            BillingRepository.recognizedSku(listOf(BillingRepository.SKU_AD_FREE, BillingRepository.SKU_INDIVIDUAL_PRO))
        )
        assertEquals(
            BillingRepository.SKU_ENTERPRISE_SEAT,
            BillingRepository.recognizedSku(listOf(BillingRepository.SKU_INDIVIDUAL_PRO, BillingRepository.SKU_ENTERPRISE_SEAT))
        )
    }

    @Test
    fun revertUnverifiedPurchaseDropsSubscriptionButKeepsLifetimeAdFree() {
        // Seed a persisted paid subscription plus an owned lifetime Ad-Free licence, then
        // construct as release so the setter gates apply.
        val prefs = FakePrefs()
        prefs.edit()
            .putString("safetylog_active_tier", SubscriptionTier.INDIVIDUAL_PRO.name)
            .putString("safetylog_payment_status", "ACTIVE")
            .putBoolean("safetylog_one_time_ad_free", true)
            .apply()
        val repo = BillingRepository(prefs, debugMode = false)
        assertTrue(repo.isProUser.value)
        assertTrue(repo.isAdFree.value)

        repo.revertUnverifiedPurchase()

        assertEquals(SubscriptionTier.FREE, repo.currentTier.value)
        assertEquals(SubscriptionTier.AD_FREE, repo.effectiveTier.value)
        assertFalse(repo.isProUser.value)
        assertTrue("lifetime Ad-Free licence must survive a failed subscription verify", repo.hasOneTimeAdFree.value)
        assertTrue("reverted subscriber still owns ad-free", repo.isAdFree.value)
        assertEquals(SubscriptionTier.FREE.name, prefs.getString("safetylog_active_tier", null))
        assertTrue(prefs.getBoolean("safetylog_one_time_ad_free", false))
    }

    @Test
    fun revertUnverifiedPurchaseWithoutLifetimeLicenseFallsBackToFree() {
        val prefs = FakePrefs()
        prefs.edit()
            .putString("safetylog_active_tier", SubscriptionTier.ENTERPRISE.name)
            .putString("safetylog_payment_status", "ACTIVE")
            .apply()
        val repo = BillingRepository(prefs, debugMode = false)
        assertTrue(repo.isProUser.value)

        repo.revertUnverifiedPurchase()

        assertEquals(SubscriptionTier.FREE, repo.currentTier.value)
        assertEquals(SubscriptionTier.FREE, repo.effectiveTier.value)
        assertFalse(repo.hasOneTimeAdFree.value)
        assertFalse(repo.isAdFree.value)
        assertFalse(repo.isProUser.value)
    }

    @Test
    fun releaseLiveRecurringSubscriberCannotBeDowngradedToFreeLocally() {
        for (tier in listOf(SubscriptionTier.INDIVIDUAL_PRO, SubscriptionTier.ENTERPRISE)) {
            val prefs = FakePrefs()
            prefs.edit()
                .putString("safetylog_active_tier", tier.name)
                .putString("safetylog_payment_status", "ACTIVE")
                .apply()
            val repo = BillingRepository(prefs, debugMode = false)
            assertTrue(repo.hasLiveRecurringSubscription)

            repo.setTier(SubscriptionTier.FREE)

            assertEquals("live Play subscription must survive a local FREE selection", tier, repo.currentTier.value)
            assertEquals(tier, repo.effectiveTier.value)
            assertTrue(repo.isProUser.value)
        }
    }

    @Test
    fun releaseFreeAdFreeAndLapsedSubscribersCanStillResetToFree() {
        val adFreePrefs = FakePrefs()
        adFreePrefs.edit()
            .putString("safetylog_active_tier", SubscriptionTier.AD_FREE.name)
            .putString("safetylog_payment_status", "ACTIVE")
            .putBoolean("safetylog_one_time_ad_free", true)
            .apply()
        val adFreeRepo = BillingRepository(adFreePrefs, debugMode = false)
        assertFalse(adFreeRepo.hasLiveRecurringSubscription)
        adFreeRepo.setTier(SubscriptionTier.FREE)
        assertEquals(SubscriptionTier.FREE, adFreeRepo.currentTier.value)
        assertEquals("owned lifetime licence survives", SubscriptionTier.AD_FREE, adFreeRepo.effectiveTier.value)

        val cancelledPrefs = FakePrefs()
        cancelledPrefs.edit()
            .putString("safetylog_active_tier", SubscriptionTier.INDIVIDUAL_PRO.name)
            .putString("safetylog_payment_status", "CANCELLED")
            .apply()
        val cancelledRepo = BillingRepository(cancelledPrefs, debugMode = false)
        assertFalse(cancelledRepo.hasLiveRecurringSubscription)
        cancelledRepo.setTier(SubscriptionTier.FREE)
        assertEquals(SubscriptionTier.FREE, cancelledRepo.currentTier.value)
    }

    @Test
    fun debugBuildMayStillSimulateAnyTierIncludingFree() {
        val repo = BillingRepository(FakePrefs(), debugMode = true)
        repo.setTier(SubscriptionTier.INDIVIDUAL_PRO)
        assertTrue(repo.hasLiveRecurringSubscription.not())
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        repo.setTier(SubscriptionTier.FREE)
        assertEquals(SubscriptionTier.FREE, repo.currentTier.value)
    }

    @Test
    fun acknowledgementPlanMapping() {
        assertEquals(
            AcknowledgementPlan.DO_NOT_ACKNOWLEDGE,
            BillingRepository.acknowledgementPlan(recognizedSku = null, alreadyAcknowledged = false, deferUntilVerified = false)
        )
        assertEquals(
            AcknowledgementPlan.DO_NOT_ACKNOWLEDGE,
            BillingRepository.acknowledgementPlan(
                recognizedSku = BillingRepository.SKU_INDIVIDUAL_PRO,
                alreadyAcknowledged = true,
                deferUntilVerified = true
            )
        )
        assertEquals(
            AcknowledgementPlan.ACKNOWLEDGE_NOW,
            BillingRepository.acknowledgementPlan(
                recognizedSku = BillingRepository.SKU_INDIVIDUAL_PRO,
                alreadyAcknowledged = false,
                deferUntilVerified = false
            )
        )
        assertEquals(
            AcknowledgementPlan.DEFER_UNTIL_VERIFIED,
            BillingRepository.acknowledgementPlan(
                recognizedSku = BillingRepository.SKU_AD_FREE,
                alreadyAcknowledged = false,
                deferUntilVerified = true
            )
        )
    }

    @Test
    fun releasePurchaseDefersAcknowledgementUntilVerifiedAndDoesNotDoubleVerify() {
        val prefs = FakePrefs()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<Pair<String, String>>()
        repo.onPurchaseVerified = { productId, token -> verified += productId to token }

        repo.handleRecognizedPurchase(
            products = listOf(BillingRepository.SKU_INDIVIDUAL_PRO),
            purchaseToken = "tok-1",
            isAcknowledged = false
        )
        assertEquals("local grant applies immediately", SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        assertEquals(setOf("tok-1"), repo.pendingAcknowledgementTokens())
        assertEquals(listOf(BillingRepository.SKU_INDIVIDUAL_PRO to "tok-1"), verified)

        // queryPurchases re-delivers an unacknowledged purchase: no duplicate verification.
        repo.handleRecognizedPurchase(
            products = listOf(BillingRepository.SKU_INDIVIDUAL_PRO),
            purchaseToken = "tok-1",
            isAcknowledged = false
        )
        assertEquals(1, verified.size)
        assertEquals(setOf("tok-1"), repo.pendingAcknowledgementTokens())
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)

        repo.acknowledgePendingPurchase("tok-1")
        assertTrue("acknowledging clears the pending token", repo.pendingAcknowledgementTokens().isEmpty())
    }

    @Test
    fun debugPurchaseIsNotDeferredAndUnknownSkuNeverGrants() {
        val repo = BillingRepository(FakePrefs(), debugMode = true, deferAcknowledgement = false)
        var verifyCalls = 0
        repo.onPurchaseVerified = { _, _ -> verifyCalls++ }

        repo.handleRecognizedPurchase(
            products = listOf(BillingRepository.SKU_AD_FREE),
            purchaseToken = "tok-adfree",
            isAcknowledged = false
        )
        assertTrue("debug/local acknowledges immediately", repo.pendingAcknowledgementTokens().isEmpty())
        assertEquals(1, verifyCalls)
        assertEquals(SubscriptionTier.AD_FREE, repo.currentTier.value)

        repo.handleRecognizedPurchase(
            products = listOf("someone_elses_sku"),
            purchaseToken = "tok-unknown",
            isAcknowledged = false
        )
        assertEquals("unknown SKU never requests verification", 1, verifyCalls)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertEquals(SubscriptionTier.AD_FREE, repo.currentTier.value)
    }
}
