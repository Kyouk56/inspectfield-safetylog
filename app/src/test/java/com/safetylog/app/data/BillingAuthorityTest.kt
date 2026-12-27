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
}
