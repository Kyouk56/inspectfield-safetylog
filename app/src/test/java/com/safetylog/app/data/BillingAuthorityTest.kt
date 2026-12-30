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
        var now = 1_000_000_000_000L
        val prefs = FakePrefs()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-sub-gone", isAcknowledged = false)
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-inapp-live", isAcknowledged = false)
        repo.recordVerificationRejection("tok-sub-gone", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.isRejectedToken("tok-sub-gone"))
        assertNotNull(prefs.getString("safetylog_rejected_purchase_tokens", null))

        // A query that started when the token was first tracked is stale evidence about it
        // (the in-memory tracking sets now carry the same staleness guard as the records).
        val subsType = repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO)
        repo.pruneTrackingAfterQuery(subsType, emptySet(), now)
        assertTrue("a stale query answer must not prune fresh in-memory tracking", repo.isRejectedToken("tok-sub-gone"))

        // Past the guard window the subscriptions query no longer reports the rejected
        // subscription; the in-app token must survive a subscriptions-only prune.
        now += 2 * BillingRepository.REJECTED_PRUNE_GUARD_MS
        repo.pruneTrackingAfterQuery(subsType, emptySet(), now)
        assertFalse("rejected token pruned once Play stops reporting it", repo.isRejectedToken("tok-sub-gone"))
        assertNull(prefs.getString("safetylog_rejected_purchase_tokens", null))
        assertEquals(setOf("tok-inapp-live"), repo.pendingAcknowledgementTokens())
        assertEquals(setOf("tok-inapp-live"), repo.verificationRequestedTokensSnapshot())

        // While Play still reports the in-app purchase it is kept.
        val inAppType = repo.productTypeForSku(BillingRepository.SKU_AD_FREE)
        repo.pruneTrackingAfterQuery(inAppType, setOf("tok-inapp-live"), now)
        assertEquals(setOf("tok-inapp-live"), repo.pendingAcknowledgementTokens())

        // Once Play stops reporting it too, the sets are empty again.
        repo.pruneTrackingAfterQuery(inAppType, emptySet(), now)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())
        assertTrue(repo.rejectedPurchaseTokens().isEmpty())
    }

    @Test
    fun stalePlayQueryDoesNotPruneInMemoryTrackingOfAFresherToken() {
        var now = 1_000_000_000_000L
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true, nowMs = { now })
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }
        val subsType = repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO)

        // A subscriptions query is issued at T.
        val queryStartedAt = now

        // A purchase is delivered while that query is in flight (Play broadcast), so it is
        // tracked at T+5s — the answer that started at T cannot know about it.
        now += 5_000L
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-new", isAcknowledged = false)
        assertEquals(setOf("tok-new"), repo.pendingAcknowledgementTokens())
        assertEquals(setOf("tok-new"), repo.verificationRequestedTokensSnapshot())

        // The stale answer arrives without the token: nothing may be pruned.
        now += 1_000L
        repo.pruneTrackingAfterQuery(subsType, emptySet(), queryStartedAt)
        assertEquals("a stale query must not drop a freshly tracked pending token", setOf("tok-new"), repo.pendingAcknowledgementTokens())
        assertEquals("a stale query must not release the in-flight verification", setOf("tok-new"), repo.verificationRequestedTokensSnapshot())

        // A query issued after the token's tracking (past the guard window) may prune it.
        repo.pruneTrackingAfterQuery(subsType, emptySet(), now + 2 * BillingRepository.REJECTED_PRUNE_GUARD_MS)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())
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
        var now = 1_000_000_000_000L
        val prefs = FakePrefs()
        val first = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        first.onPurchaseVerified = { _, _ -> }
        first.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-sub-rej", isAcknowledged = false)
        first.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-inapp-rej", isAcknowledged = false)
        first.recordVerificationRejection("tok-sub-rej", BillingRepository.SKU_INDIVIDUAL_PRO)
        first.recordVerificationRejection("tok-inapp-rej", BillingRepository.SKU_AD_FREE)

        val restarted = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        assertTrue(restarted.isRejectedToken("tok-sub-rej"))
        assertTrue(restarted.isRejectedToken("tok-inapp-rej"))

        // A query started well after the rejection (past the staleness guard) may prune.
        now += 2 * BillingRepository.REJECTED_PRUNE_GUARD_MS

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
    fun staleQueryResultDoesNotPruneFreshRejection() {
        var now = 1_000_000_000_000L
        val prefs = FakePrefs()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true, nowMs = { now })
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-fresh-reject", isAcknowledged = false)

        // The Play query is issued at T, the verification rejects the token at T+5s, and
        // the query answer (which predates the rejection) arrives afterwards without it.
        val queryStartedAt = now
        now += 5_000L
        repo.recordVerificationRejection("tok-fresh-reject", BillingRepository.SKU_INDIVIDUAL_PRO)

        repo.pruneTrackingAfterQuery(
            repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO),
            emptySet(),
            queryStartedAt
        )
        assertTrue("a stale query answer must not prune a freshly persisted rejection", repo.isRejectedToken("tok-fresh-reject"))
        assertNotNull(prefs.getString("safetylog_rejected_purchase_tokens", null))

        // A later query started past the staleness guard may prune the record.
        repo.pruneTrackingAfterQuery(
            repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO),
            emptySet(),
            now + 2 * BillingRepository.REJECTED_PRUNE_GUARD_MS
        )
        assertFalse(repo.isRejectedToken("tok-fresh-reject"))
        assertNull(prefs.getString("safetylog_rejected_purchase_tokens", null))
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
    fun inconclusiveVerificationSchedulesBoundedRetriesAndStopsAfterBudget() {
        var now = 1_000_000_000_000L
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true, nowMs = { now })
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-retry", isAcknowledged = false)
        assertEquals(listOf("tok-retry"), verified)
        assertEquals(setOf("tok-retry"), repo.verificationRequestedTokensSnapshot())

        // Attempt 1 inconclusive -> retry after 30s; the token is released from the in-flight
        // set so a scheduled retry or a Play re-query can verify it again.
        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-retry"))
        assertTrue("released token must not stay blocked for the process lifetime", repo.verificationRequestedTokensSnapshot().isEmpty())
        assertFalse("retry is not due before its delay", repo.shouldRetryVerification("tok-retry", now))
        now += 30_000L
        assertTrue(repo.shouldRetryVerification("tok-retry", now))
        assertTrue(repo.beginVerificationRetry("tok-retry", now))
        assertTrue("claimed retry is in flight again", repo.verificationRequestedTokensSnapshot().contains("tok-retry"))
        assertFalse("a claimed retry cannot be claimed twice", repo.beginVerificationRetry("tok-retry", now))

        // Retry 1 inconclusive -> 2m, retry 2 -> 5m, retry 3 exhausts the budget.
        assertEquals(120_000L, repo.scheduleVerificationRetry("tok-retry"))
        now += 120_000L
        assertTrue(repo.beginVerificationRetry("tok-retry", now))
        assertEquals(300_000L, repo.scheduleVerificationRetry("tok-retry"))
        now += 300_000L
        assertTrue(repo.beginVerificationRetry("tok-retry", now))
        assertNull("bounded retry budget must stop the loop", repo.scheduleVerificationRetry("tok-retry"))
        assertFalse(repo.shouldRetryVerification("tok-retry", now + 3_600_000L))
        assertEquals(30_000L, BillingRepository.verificationRetryDelayMs(1))
        assertNull(BillingRepository.verificationRetryDelayMs(4))
    }

    @Test
    fun playRedeliveryReVerifiesInconclusiveTokenButNeverRejectedOnes() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-inconclusive", isAcknowledged = false)
        assertEquals(1, verified.size)

        // Inconclusive: acknowledged so Play refunds nothing, retry scheduled and token
        // released; a Play re-query (reactivateSubscription -> queryPurchases) re-verifies.
        repo.acknowledgePendingPurchase("tok-inconclusive")
        repo.scheduleVerificationRetry("tok-inconclusive")
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-inconclusive", isAcknowledged = false)
        assertEquals(listOf("tok-inconclusive", "tok-inconclusive"), verified)

        // An authoritative rejection is terminal: retry state cleared, never retried.
        repo.recordVerificationRejection("tok-inconclusive", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertNull(repo.scheduleVerificationRetry("tok-inconclusive"))
        assertFalse(repo.shouldRetryVerification("tok-inconclusive", Long.MAX_VALUE))
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-inconclusive", isAcknowledged = false)
        assertEquals("rejected tokens must never be re-verified by Play redelivery", 2, verified.size)
    }

    @Test
    fun missingSnapshotReleaseKeepsTokenPendingAndRetryable() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-no-snapshot", isAcknowledged = false)
        // No snapshot available: the app must not acknowledge; it releases the in-flight
        // claim so the next Play delivery retries verification.
        repo.releaseVerificationRequest("tok-no-snapshot")
        assertEquals(setOf("tok-no-snapshot"), repo.pendingAcknowledgementTokens())
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-no-snapshot", isAcknowledged = false)
        assertEquals(listOf("tok-no-snapshot", "tok-no-snapshot"), verified)
    }

    @Test
    fun missingSnapshotWorkIsRequeriedOnceOnSnapshotStore() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-no-snapshot", isAcknowledged = false)
        assertEquals(listOf("tok-no-snapshot"), verified)

        // Verification could not start (no signed snapshot): no acknowledgement, bounded
        // retry scheduled, and the token is remembered as waiting on a snapshot.
        repo.markVerificationMissingSnapshot("tok-no-snapshot")
        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-no-snapshot"))
        assertEquals(setOf("tok-no-snapshot"), repo.missingSnapshotPurchaseTokens())
        assertEquals(setOf("tok-no-snapshot"), repo.pendingAcknowledgementTokens())
        assertTrue("never acknowledged while no snapshot is cached", repo.verificationRequestedTokensSnapshot().isEmpty())

        // One stored snapshot re-queries Play once; only an OK Play answer consumes the
        // work, and the next routine refresh does not re-query.
        assertTrue(repo.hasSnapshotDependentWork())
        val subs = repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.onQueryPurchasesResponse(subs, responseOk = true))
        assertTrue(repo.missingSnapshotPurchaseTokens().isEmpty())
        assertFalse("routine refresh snapshots must not re-query Play again", repo.hasSnapshotDependentWork())
        // The consumed missing-snapshot retry is cancelled so a late scheduled retry no-ops.
        assertFalse(repo.beginVerificationRetry("tok-no-snapshot", Long.MAX_VALUE))
    }

    @Test
    fun failedPlayQueryKeepsSnapshotDependentWorkPendingUntilAnOkAnswer() {
        var now = 1_000_000_000_000L
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true, nowMs = { now })
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-awaiting-snapshot", isAcknowledged = false)
        repo.markVerificationMissingSnapshot("tok-awaiting-snapshot")
        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-awaiting-snapshot"))
        val inApp = repo.productTypeForSku(BillingRepository.SKU_AD_FREE)
        val subs = repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.hasSnapshotDependentWork())

        // A disconnected/outage Play query (non-OK) must not consume the work: the token
        // stays waiting and its scheduled retry stays intact.
        assertFalse(repo.onQueryPurchasesResponse(inApp, responseOk = false))
        assertTrue(repo.hasSnapshotDependentWork())
        assertEquals(setOf("tok-awaiting-snapshot"), repo.missingSnapshotPurchaseTokens())
        now += 30_000L
        assertTrue("a non-OK query must leave the scheduled retry due", repo.shouldRetryVerification("tok-awaiting-snapshot", now))

        // An OK query for the other product type cannot have re-delivered this purchase.
        assertFalse(repo.onQueryPurchasesResponse(subs, responseOk = true))
        assertTrue(repo.hasSnapshotDependentWork())

        // An OK query for the token's product type consumes the work and clears its retry.
        assertTrue(repo.onQueryPurchasesResponse(inApp, responseOk = true))
        assertFalse(repo.hasSnapshotDependentWork())
        assertTrue(repo.missingSnapshotPurchaseTokens().isEmpty())
        assertFalse(repo.shouldRetryVerification("tok-awaiting-snapshot", now + 60_000L))
        assertFalse("consumed work is not re-query-triggering", repo.onQueryPurchasesResponse(inApp, responseOk = true))
    }

    @Test
    fun inFlightVerificationIsNotSnapshotDependentWork() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        repo.onPurchaseVerified = { _, _ -> }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-in-flight", isAcknowledged = false)
        assertEquals(setOf("tok-in-flight"), repo.pendingAcknowledgementTokens())
        assertEquals(setOf("tok-in-flight"), repo.verificationRequestedTokensSnapshot())
        assertFalse("a verification in flight is not waiting on a snapshot", repo.hasSnapshotDependentWork())
    }

    @Test
    fun verifiedTokenAcknowledgesOnRedeliveryWithoutReverifying() {
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true)
        val verified = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }
        repo.acknowledgementSender = { token, onResult ->
            acknowledged += token
            onResult(true)
        }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-verified", isAcknowledged = false)
        assertEquals(listOf("tok-verified"), verified)
        assertEquals(setOf("tok-verified"), repo.verificationRequestedTokensSnapshot())

        // The server accepts the purchase: the in-flight claim is released and the token is
        // remembered as verified so redelivery does not verify it a second time.
        repo.markPurchaseVerified("tok-verified")
        assertEquals(setOf("tok-verified"), repo.verifiedPurchaseTokens())
        assertTrue(repo.verificationRequestedTokensSnapshot().isEmpty())

        // Play still reports it unacknowledged (the previous ack failed or raced): the
        // redelivery re-sends the acknowledgement without another verification call.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-verified", isAcknowledged = false)
        assertEquals("a verified token must never be verified twice", listOf("tok-verified"), verified)
        assertEquals(listOf("tok-verified"), acknowledged)
        assertTrue("the redelivery acknowledged and cleared the pending token", repo.pendingAcknowledgementTokens().isEmpty())
    }

    @Test
    fun failedAcknowledgementRePendsTokenAndSchedulesBoundedRetry() {
        var now = 1_000_000_000_000L
        var elapsed = 1_000_000L
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            nowMs = { now },
            elapsedMs = { elapsed }
        )
        val acknowledged = mutableListOf<String>()
        val retries = mutableListOf<Pair<String, Long>>()
        var ackSucceeds = false
        repo.onPurchaseVerified = { _, _ -> }
        repo.acknowledgementSender = { token, onResult ->
            acknowledged += token
            onResult(ackSucceeds)
        }
        repo.onAcknowledgementRetryNeeded = { token, delayMs -> retries += token to delayMs }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-ack", isAcknowledged = false)
        repo.acknowledgePendingPurchase("tok-ack")

        assertEquals("a non-OK acknowledgement must keep the token pending", setOf("tok-ack"), repo.pendingAcknowledgementTokens())
        assertEquals(listOf("tok-ack" to BillingRepository.ACK_CALLBACK_TIMEOUT_MS, "tok-ack" to 30_000L), retries)
        assertFalse("retry is not due before its delay", repo.retryPendingAcknowledgement("tok-ack"))

        now += 30_000L
        elapsed += 30_000L
        ackSucceeds = true
        assertTrue(repo.retryPendingAcknowledgement("tok-ack"))
        assertEquals(listOf("tok-ack", "tok-ack"), acknowledged)
        assertTrue("an OK acknowledgement clears the pending token", repo.pendingAcknowledgementTokens().isEmpty())

        // A token whose retry is already cleared is never acknowledged again.
        assertFalse(repo.retryPendingAcknowledgement("tok-ack"))
        assertEquals(2, acknowledged.size)
    }

    @Test
    fun acknowledgementFailuresExhaustABoundedRetryBudget() {
        var now = 1_000_000_000_000L
        var elapsed = 1_000_000L
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            nowMs = { now },
            elapsedMs = { elapsed }
        )
        val retries = mutableListOf<Long>()
        repo.onPurchaseVerified = { _, _ -> }
        repo.acknowledgementSender = { _, onResult -> onResult(false) }
        repo.onAcknowledgementRetryNeeded = { _, delayMs -> retries += delayMs }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-ack-budget", isAcknowledged = false)
        repo.acknowledgePendingPurchase("tok-ack-budget")
        assertEquals(listOf(60_000L, 30_000L), retries)

        // Each scheduled retry consumes one step of the bounded budget: 2m, 5m, then done.
        now += 30_000L
        elapsed += 30_000L
        assertTrue(repo.retryPendingAcknowledgement("tok-ack-budget"))
        assertEquals(listOf(60_000L, 30_000L, 60_000L, 120_000L), retries)
        now += 120_000L
        elapsed += 120_000L
        assertTrue(repo.retryPendingAcknowledgement("tok-ack-budget"))
        assertEquals(listOf(60_000L, 30_000L, 60_000L, 120_000L, 60_000L, 300_000L), retries)
        now += 300_000L
        elapsed += 300_000L
        assertTrue(repo.retryPendingAcknowledgement("tok-ack-budget"))
        assertEquals("budget spent: no further failure retry is scheduled", listOf(60_000L, 30_000L, 60_000L, 120_000L, 60_000L, 300_000L, 60_000L), retries)
        assertFalse(repo.retryPendingAcknowledgement("tok-ack-budget"))
        assertEquals("the token stays pending for the next Play delivery", setOf("tok-ack-budget"), repo.pendingAcknowledgementTokens())
    }

    @Test
    fun lostAcknowledgementCallbackIsRetriedAfterTheCallbackTimeout() {
        var now = 1_000_000_000_000L
        var elapsed = 1_000_000L
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            nowMs = { now },
            elapsedMs = { elapsed }
        )
        val sent = mutableListOf<String>()
        val retries = mutableListOf<Pair<String, Long>>()
        repo.onPurchaseVerified = { _, _ -> }
        repo.acknowledgementSender = { token, onResult ->
            sent += token
            // The first Play call loses its callback (service disconnected mid-call).
            if (sent.size >= 2) onResult(true)
        }
        repo.onAcknowledgementRetryNeeded = { token, delayMs -> retries += token to delayMs }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-lost", isAcknowledged = false)
        repo.acknowledgePendingPurchase("tok-lost")
        assertEquals(listOf("tok-lost"), sent)
        assertEquals("the token stays pending until Play confirms", setOf("tok-lost"), repo.pendingAcknowledgementTokens())
        assertEquals(listOf("tok-lost" to BillingRepository.ACK_CALLBACK_TIMEOUT_MS), retries)

        // Duplicate calls while the send is in flight are ignored.
        repo.acknowledgePendingPurchase("tok-lost")
        assertEquals(1, sent.size)

        // Before the callback timeout nothing is retried.
        now += BillingRepository.ACK_CALLBACK_TIMEOUT_MS - 1
        elapsed += BillingRepository.ACK_CALLBACK_TIMEOUT_MS - 1
        assertFalse(repo.retryPendingAcknowledgement("tok-lost"))
        assertEquals(1, sent.size)

        // Past the timeout with no callback, the retry re-sends the acknowledgement.
        now += 1
        elapsed += 1
        assertTrue(repo.retryPendingAcknowledgement("tok-lost"))
        assertEquals(listOf("tok-lost", "tok-lost"), sent)
        assertTrue("an OK acknowledgement clears the pending token", repo.pendingAcknowledgementTokens().isEmpty())
        assertFalse(repo.retryPendingAcknowledgement("tok-lost"))
    }

    @Test
    fun wallClockStepBackDoesNotStrandPendingAcknowledgementRetry() {
        var now = 1_000_000_000_000L
        var elapsed = 1_000_000L
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            nowMs = { now },
            elapsedMs = { elapsed }
        )
        val sent = mutableListOf<String>()
        repo.onPurchaseVerified = { _, _ -> }
        repo.acknowledgementSender = { token, onResult ->
            sent += token
            // First call loses its callback; the retry succeeds.
            if (sent.size >= 2) onResult(true)
        }
        repo.onAcknowledgementRetryNeeded = { _, _ -> }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-back", isAcknowledged = false)
        repo.acknowledgePendingPurchase("tok-back")
        assertEquals(1, sent.size)

        // The wall clock jumps backward an hour while monotonic time passes the timeout:
        // the retry must still be considered due and the in-flight guard must not block it.
        now -= 3_600_000L
        elapsed += BillingRepository.ACK_CALLBACK_TIMEOUT_MS + 1
        assertTrue(
            "monotonic elapsed time must trigger the timeout retry even when wall time steps back",
            repo.retryPendingAcknowledgement("tok-back")
        )
        assertEquals(listOf("tok-back", "tok-back"), sent)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
    }

    @Test
    fun verificationRetrySurvivesBackwardWallClockStepViaMonotonicElapsed() {
        var now = 1_000_000_000_000L
        var elapsed = 1_000_000L
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            nowMs = { now },
            elapsedMs = { elapsed }
        )
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-ver-back", isAcknowledged = false)

        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-ver-back"))
        // Before the delay, neither clock says due.
        assertFalse(repo.shouldRetryVerification("tok-ver-back"))
        assertFalse(repo.beginVerificationRetry("tok-ver-back"))

        // Wall clock steps backward an hour while monotonic time passes the retry delay.
        now -= 3_600_000L
        elapsed += 30_000L
        assertTrue(
            "monotonic elapsed time must make the retry due even when wall time stepped back",
            repo.shouldRetryVerification("tok-ver-back")
        )
        assertTrue(repo.beginVerificationRetry("tok-ver-back"))
        assertTrue(repo.verificationRequestedTokensSnapshot().contains("tok-ver-back"))
    }

    @Test
    fun verificationVerdictScopeMustMatchInitiatingAccount() {
        var currentEmail: String? = "a@example.com"
        val repo = BillingRepository(
            FakePrefs(),
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = {
                currentEmail?.let { BillingRepository.obfuscatedAccountId(it) }
            }
        )
        val startingScope = repo.currentVerificationScope()
        assertTrue(repo.isVerificationScopeCurrent(startingScope))

        // Account switch / sign-out while verification is in flight invalidates the scope.
        currentEmail = "b@example.com"
        assertFalse(repo.isVerificationScopeCurrent(startingScope))
        assertTrue(repo.isVerificationScopeCurrent(repo.currentVerificationScope()))

        currentEmail = null
        assertFalse(repo.isVerificationScopeCurrent(startingScope))
        assertEquals("anon", repo.currentVerificationScope())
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
