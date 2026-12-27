package com.safetylog.app.data

import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.PlayBillingAndPolicyTest.FakePrefs
import com.safetylog.app.data.auth.SubscriptionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private fun activeSubscriptionPrefs(tier: SubscriptionTier): FakePrefs {
        val prefs = FakePrefs()
        prefs.edit()
            .putString("safetylog_active_tier", tier.name)
            .putString("safetylog_payment_status", "ACTIVE")
            .apply()
        return prefs
    }

    @Test
    fun adFreePurchaseWhileProIsActiveIsVerifiedAndAcknowledgedWithoutDowngrade() {
        // AD_FREE bought while Pro is live: the purchase is deferred, so it must still be
        // routed to verification (server records hasAdFree) and acknowledged — otherwise
        // Play auto-refunds it after three days — while the local Pro tier stays.
        val repo = BillingRepository(activeSubscriptionPrefs(SubscriptionTier.INDIVIDUAL_PRO), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<Pair<String, String>>()
        repo.onPurchaseVerified = { productId, token -> verified += productId to token }

        repo.handleRecognizedPurchase(
            products = listOf(BillingRepository.SKU_AD_FREE),
            purchaseToken = "tok-adfree-under-pro",
            isAcknowledged = false
        )

        assertEquals(listOf(BillingRepository.SKU_AD_FREE to "tok-adfree-under-pro"), verified)
        assertEquals(setOf("tok-adfree-under-pro"), repo.pendingAcknowledgementTokens())
        assertEquals("local higher tier must not be downgraded to AD_FREE", SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.effectiveTier.value)
        assertTrue(repo.hasOneTimeAdFree.value)

        // Play redelivers the unacknowledged purchase: no second verification request.
        repo.handleRecognizedPurchase(
            products = listOf(BillingRepository.SKU_AD_FREE),
            purchaseToken = "tok-adfree-under-pro",
            isAcknowledged = false
        )
        assertEquals(1, verified.size)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)

        // Server accepted: the deferred acknowledgement is released.
        repo.acknowledgePendingPurchase("tok-adfree-under-pro")
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertTrue(repo.hasOneTimeAdFree.value)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
    }

    @Test
    fun redeliveryOfServerRejectedPurchaseIsIgnored() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<Pair<String, String>>()
        repo.onPurchaseVerified = { productId, token -> verified += productId to token }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-rejected", isAcknowledged = false)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)

        repo.recordVerificationRejection("tok-rejected", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertEquals("rejection reverts the local subscription grant", SubscriptionTier.FREE, repo.currentTier.value)
        assertFalse(repo.isProUser.value)
        assertTrue("a rejected purchase is never acknowledged", repo.pendingAcknowledgementTokens().isEmpty())
        assertEquals(setOf("tok-rejected"), repo.rejectedPurchaseTokens())

        // Play re-delivers the still-unacknowledged purchase in the same process.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-rejected", isAcknowledged = false)

        assertEquals("redelivery must not re-apply the rejected grant", SubscriptionTier.FREE, repo.currentTier.value)
        assertFalse(repo.isProUser.value)
        assertEquals("redelivery must not request verification again", 1, verified.size)
        assertTrue("redelivery must not queue an acknowledgement", repo.pendingAcknowledgementTokens().isEmpty())
    }

    @Test
    fun rejectedAdFreeTokenClearsLicenceButKeepsLiveSubscription() {
        val repo = BillingRepository(activeSubscriptionPrefs(SubscriptionTier.INDIVIDUAL_PRO), debugMode = false, deferAcknowledgement = true)
        repo.onPurchaseVerified = { _, _ -> }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-bad-adfree", isAcknowledged = false)
        assertTrue(repo.hasOneTimeAdFree.value)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)

        repo.recordVerificationRejection("tok-bad-adfree", BillingRepository.SKU_AD_FREE)

        assertFalse("rejected AD_FREE grant must not survive", repo.hasOneTimeAdFree.value)
        assertEquals("a rejected AD_FREE token must not downgrade the live subscription", SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        assertTrue(repo.isProUser.value)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
    }

    @Test
    fun purchaseDeliveredBeforeHookWiringStaysRetryable() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        // Simulates the hook not being wired yet when Play delivers the purchase.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-early", isAcknowledged = false)
        assertEquals(setOf("tok-early"), repo.pendingAcknowledgementTokens())
        assertTrue("no hook ran, so the token must not be marked as verification-requested", repo.verificationRequestedTokensSnapshot().isEmpty())

        val verified = mutableListOf<Pair<String, String>>()
        repo.onPurchaseVerified = { productId, token -> verified += productId to token }
        // Next Play query picks the purchase up again and verifies it.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-early", isAcknowledged = false)

        assertEquals(listOf(BillingRepository.SKU_INDIVIDUAL_PRO to "tok-early"), verified)
    }

    @Test
    fun failingVerificationHookLeavesTokenRetryable() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        repo.onPurchaseVerified = { _, _ -> throw IllegalStateException("launch failed") }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-hook-fail", isAcknowledged = false)
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())

        val verified = mutableListOf<Pair<String, String>>()
        repo.onPurchaseVerified = { productId, token -> verified += productId to token }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-hook-fail", isAcknowledged = false)
        assertEquals(listOf(BillingRepository.SKU_INDIVIDUAL_PRO to "tok-hook-fail"), verified)
    }

    @Test
    fun trackingSetsArePrunedPerProductTypeWhenPurchasesDisappear() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-sub-gone", isAcknowledged = false)
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-inapp-live", isAcknowledged = false)
        repo.recordVerificationRejection("tok-sub-gone", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertEquals(setOf("tok-sub-gone"), repo.rejectedPurchaseTokens())

        // The subscriptions query no longer reports the rejected subscription; the in-app
        // token must survive a subscriptions-only prune.
        repo.pruneTrackingAfterQuery(repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO), emptySet())
        assertTrue("rejected token pruned once Play stops reporting it", repo.rejectedPurchaseTokens().isEmpty())
        assertEquals(setOf("tok-inapp-live"), repo.pendingAcknowledgementTokens())
        assertEquals(setOf("tok-inapp-live"), repo.verificationRequestedTokensSnapshot())

        // While Play still reports the in-app purchase it is kept.
        repo.pruneTrackingAfterQuery(repo.productTypeForSku(BillingRepository.SKU_AD_FREE), setOf("tok-inapp-live"))
        assertEquals(setOf("tok-inapp-live"), repo.pendingAcknowledgementTokens())

        // Once Play stops reporting it too, the sets are empty again.
        repo.pruneTrackingAfterQuery(repo.productTypeForSku(BillingRepository.SKU_AD_FREE), emptySet())
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())
        assertTrue(repo.rejectedPurchaseTokens().isEmpty())
    }

    @Test
    fun rejectedPurchaseStaysRejectedAcrossRepositoryRestart() {
        val prefs = FakePrefs()
        val first = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        first.onPurchaseVerified = { _, _ -> }
        first.handleRecognizedPurchase(
            listOf(BillingRepository.SKU_INDIVIDUAL_PRO),
            "tok-persisted-reject",
            isAcknowledged = false
        )
        first.recordVerificationRejection("tok-persisted-reject", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertEquals(SubscriptionTier.FREE.name, prefs.getString("safetylog_active_tier", null))

        // Only the SHA-256 hash is persisted; the raw purchase token never is.
        val persisted = prefs.getString("safetylog_rejected_purchase_tokens", null)
        assertNotNull(persisted)
        assertFalse("raw purchase token must not be persisted", persisted!!.contains("tok-persisted-reject"))
        assertTrue(persisted.contains(BillingRepository.hashPurchaseToken("tok-persisted-reject")))

        // A fresh process (new repository on the same prefs) is re-delivered the still
        // unacknowledged purchase by Play.
        val restarted = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<Pair<String, String>>()
        restarted.onPurchaseVerified = { productId, token -> verified += productId to token }
        assertTrue(restarted.isRejectedToken("tok-persisted-reject"))

        restarted.handleRecognizedPurchase(
            listOf(BillingRepository.SKU_INDIVIDUAL_PRO),
            "tok-persisted-reject",
            isAcknowledged = false
        )

        assertEquals("redelivery after restart must not re-grant", SubscriptionTier.FREE, restarted.currentTier.value)
        assertFalse(restarted.isProUser.value)
        assertTrue("redelivery after restart must not queue an acknowledgement", restarted.pendingAcknowledgementTokens().isEmpty())
        assertTrue("redelivery after restart must not request verification", verified.isEmpty())
        assertEquals(SubscriptionTier.FREE.name, prefs.getString("safetylog_active_tier", null))
    }

    @Test
    fun persistedRejectionsArePrunedPerProductTypeWhenPlayStopsReportingThem() {
        val prefs = FakePrefs()
        val first = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        first.onPurchaseVerified = { _, _ -> }
        first.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-sub-rej", isAcknowledged = false)
        first.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-inapp-rej", isAcknowledged = false)
        first.recordVerificationRejection("tok-sub-rej", BillingRepository.SKU_INDIVIDUAL_PRO)
        first.recordVerificationRejection("tok-inapp-rej", BillingRepository.SKU_AD_FREE)

        val restarted = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        assertTrue(restarted.isRejectedToken("tok-sub-rej"))
        assertTrue(restarted.isRejectedToken("tok-inapp-rej"))

        // The subscriptions query no longer reports the rejected subscription; the in-app
        // record must survive a subscriptions-only prune.
        restarted.pruneTrackingAfterQuery(restarted.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO), emptySet())
        assertFalse(restarted.isRejectedToken("tok-sub-rej"))
        assertTrue(restarted.isRejectedToken("tok-inapp-rej"))

        // While Play still reports the in-app purchase its record is kept.
        restarted.pruneTrackingAfterQuery(
            restarted.productTypeForSku(BillingRepository.SKU_AD_FREE),
            setOf("tok-inapp-rej")
        )
        assertTrue(restarted.isRejectedToken("tok-inapp-rej"))

        restarted.pruneTrackingAfterQuery(restarted.productTypeForSku(BillingRepository.SKU_AD_FREE), emptySet())
        assertFalse(restarted.isRejectedToken("tok-inapp-rej"))
        assertNull("an empty rejection store removes the pref key", prefs.getString("safetylog_rejected_purchase_tokens", null))
    }

    @Test
    fun stalePersistedRejectionsExpireAfterTheRetentionWindow() {
        var now = 1_000_000_000_000L
        val prefs = FakePrefs()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-old-reject", isAcknowledged = false)
        repo.recordVerificationRejection("tok-old-reject", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.isRejectedToken("tok-old-reject"))

        // Past the 7-day retention window the hash is dropped on load: Play auto-refunds an
        // unacknowledged purchase long before that, so the entry is stale.
        now += 7L * 24 * 60 * 60 * 1000 + 1
        val later = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        assertFalse(later.isRejectedToken("tok-old-reject"))
        assertNull(prefs.getString("safetylog_rejected_purchase_tokens", null))
    }

    @Test
    fun constructorSuppliedHooksExistBeforeAnyPlayCallback() {
        val verified = mutableListOf<Pair<String, String>>()
        val hooked = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            onPurchaseVerified = { productId, token -> verified += productId to token },
            obfuscatedAccountIdProvider = { "acct-123" }
        )

        // Both hooks are available straight from construction, so a purchase callback that
        // arrives before any post-construction wiring still verifies.
        assertEquals("acct-123", hooked.obfuscatedAccountIdProvider?.invoke())
        hooked.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-hooked", isAcknowledged = false)
        assertEquals(listOf(BillingRepository.SKU_INDIVIDUAL_PRO to "tok-hooked"), verified)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, hooked.currentTier.value)
        assertEquals(setOf("tok-hooked"), hooked.pendingAcknowledgementTokens())
    }

    @Test
    fun encryptedPrefsAreClassifiedForDeferredDecryption() {
        val envelope = "dGVzdEl2MTIzNDU2:c2VjdXJlQ2lwaGVyVGV4dDEyMw=="
        val plainJson = """[{"id":"m-1","email":"legacy@example.com","name":"Legacy Inspector","role":"MANAGER","addedEpochMs":1700000000000,"isActive":true}]"""

        // With a vault, an encrypted envelope is deferred (no Keystore on the constructor
        // thread); plaintext values load synchronously.
        assertEquals(SensitivePrefRead.Encrypted(envelope), BillingRepository.classifySensitivePref(envelope, vaultAvailable = true))
        assertEquals(SensitivePrefRead.Plain(plainJson), BillingRepository.classifySensitivePref(plainJson, vaultAvailable = true))
        assertEquals(SensitivePrefRead.Plain(null), BillingRepository.classifySensitivePref(null, vaultAvailable = true))
        assertEquals(SensitivePrefRead.Plain(null), BillingRepository.classifySensitivePref("   ", vaultAvailable = true))
        // Without a vault an envelope cannot be opened: fail closed to empty.
        assertEquals(SensitivePrefRead.Plain(null), BillingRepository.classifySensitivePref(envelope, vaultAvailable = false))
        assertEquals(SensitivePrefRead.Plain("plain-secret"), BillingRepository.classifySensitivePref("plain-secret", vaultAvailable = false))
    }

    @Test
    fun releaseCancelSubscriptionDoesNotRevokeLivePlaySubscription() {
        val repo = BillingRepository(activeSubscriptionPrefs(SubscriptionTier.INDIVIDUAL_PRO), debugMode = false)
        assertTrue(repo.hasLiveRecurringSubscription)

        repo.cancelSubscription()

        assertEquals("release cancel must not clear a live Play subscription", SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        assertEquals(PaymentStatus.ACTIVE, repo.paymentStatus.value)
        assertTrue(repo.isProUser.value)

        // Play reconciliation still revokes it once Play reports the subscription gone.
        repo.markPaymentFailed()
        assertEquals(SubscriptionTier.FREE, repo.effectiveTier.value)
        assertFalse(repo.isProUser.value)
    }

    @Test
    fun debugCancelSimulationStillWorks() {
        val repo = BillingRepository(FakePrefs(), debugMode = true)
        repo.setTier(SubscriptionTier.INDIVIDUAL_PRO)
        repo.cancelSubscription()
        assertEquals(PaymentStatus.CANCELLED, repo.paymentStatus.value)
        assertEquals(SubscriptionTier.FREE, repo.effectiveTier.value)
    }
}
