package com.safetylog.app.data

import com.safetylog.app.data.auth.CompanyOAuthConfig
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.PlayBillingAndPolicyTest.FakePrefs
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.TeamMember
import com.safetylog.app.data.auth.UserRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Repair-pass coverage for billing entitlement / acknowledgement / account-isolation fixes. */
class BillingCoreRepairTest {

    // --- A(b): KEEP verdict marks the token for re-verification on the next snapshot ---

    @Test
    fun keepVerdictMarksTokenForReverifyAndIsConsumedByAnOkSnapshotQuery() {
        var now = 1_000_000_000_000L
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true, nowMs = { now })
        val verified = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }
        repo.acknowledgementSender = { token, onResult ->
            acknowledged += token
            onResult(true)
        }

        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-keep", isAcknowledged = false)
        assertEquals(listOf("tok-keep"), verified)
        assertFalse("in-flight verification is not snapshot-dependent work yet", repo.hasSnapshotDependentWork())

        // KEEP verdict: acknowledged (Play must not refund) and marked for re-verification.
        repo.acknowledgePendingPurchase("tok-keep")
        assertEquals(listOf("tok-keep"), acknowledged)
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-keep"))
        assertTrue("a KEEP verdict must arm snapshot-dependent re-verification", repo.hasSnapshotDependentWork())
        assertEquals(setOf("tok-keep"), repo.needsReverifyPurchaseTokens())

        // A Play query for the other product type cannot have re-delivered this purchase.
        assertFalse(repo.onQueryPurchasesResponse(repo.productTypeForSku(BillingRepository.SKU_AD_FREE), responseOk = true))
        assertTrue(repo.hasSnapshotDependentWork())

        // The next stored snapshot re-queries Play; an OK answer for the token's product
        // type consumes the re-verification work.
        assertTrue(repo.onQueryPurchasesResponse(repo.productTypeForSku(BillingRepository.SKU_INDIVIDUAL_PRO), responseOk = true))
        assertFalse("routine refresh snapshots must not re-query Play again", repo.hasSnapshotDependentWork())
        assertTrue(repo.needsReverifyPurchaseTokens().isEmpty())
    }

    @Test
    fun terminalVerdictsClearReverifyWorkAndExhaustedBudgetStillLeavesItArmed() {
        var now = 1_000_000_000_000L
        val repo = BillingRepository(FakePrefs(), debugMode = false, deferAcknowledgement = true, nowMs = { now })
        repo.onPurchaseVerified = { _, _ -> }

        // Verified clears a pending re-verification.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-verified-later", isAcknowledged = false)
        repo.scheduleVerificationRetry("tok-verified-later")
        assertTrue(repo.hasSnapshotDependentWork())
        repo.markPurchaseVerified("tok-verified-later")
        assertFalse(repo.hasSnapshotDependentWork())
        assertTrue(repo.needsReverifyPurchaseTokens().isEmpty())

        // Rejected clears it too.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-rejected-later", isAcknowledged = false)
        repo.scheduleVerificationRetry("tok-rejected-later")
        assertTrue(repo.hasSnapshotDependentWork())
        repo.recordVerificationRejection("tok-rejected-later", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertFalse(repo.hasSnapshotDependentWork())

        // Even after the bounded in-process retry budget is spent, the token stays armed
        // for the next stored snapshot.
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-budget", isAcknowledged = false)
        assertEquals(30_000L, repo.scheduleVerificationRetry("tok-budget"))
        assertEquals(120_000L, repo.scheduleVerificationRetry("tok-budget"))
        assertEquals(300_000L, repo.scheduleVerificationRetry("tok-budget"))
        assertNull("bounded retry budget stops the in-process loop", repo.scheduleVerificationRetry("tok-budget"))
        assertEquals(setOf("tok-budget"), repo.needsReverifyPurchaseTokens())
        assertTrue(repo.hasSnapshotDependentWork())
    }

    // --- B: rejection records are account-scoped, never device-global ---

    @Test
    fun rejectionRecordsAreScopedToTheAccountThatReceivedThem() {
        val prefs = FakePrefs()
        val accountA = BillingRepository.obfuscatedAccountId("owner-a@example.com")
        val accountB = BillingRepository.obfuscatedAccountId("other-b@example.com")
        var currentAccount: String? = accountA
        val repo = BillingRepository(
            prefs,
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = { currentAccount }
        )
        val verified = mutableListOf<String>()
        repo.onPurchaseVerified = { _, token -> verified += token }

        // Account A buys and the server rejects the token (e.g. replay under the wrong account).
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-shared", isAcknowledged = false)
        repo.recordVerificationRejection("tok-shared", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.isRejectedToken("tok-shared"))
        assertFalse(repo.isProUser.value)

        // Account B on the same device is NOT blocked by A's rejection.
        currentAccount = accountB
        assertFalse("another account's rejection must not block this account", repo.isRejectedToken("tok-shared"))
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-shared", isAcknowledged = false)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repo.currentTier.value)
        assertEquals(listOf("tok-shared", "tok-shared"), verified)
        assertTrue(repo.pendingAcknowledgementTokens().contains("tok-shared"))

        // Switching back to A sees A's rejection again (in memory).
        currentAccount = accountA
        assertTrue(repo.isRejectedToken("tok-shared"))

        // Persisted record stays scoped across process death.
        val persisted = prefs.getString("safetylog_rejected_purchase_tokens", null)
        assertNotNull(persisted)
        assertFalse("raw purchase token must never be persisted", persisted!!.contains("tok-shared"))
        assertTrue(persisted.contains(BillingRepository.hashPurchaseToken("tok-shared")))
        assertTrue("record carries the account scope", persisted.contains(accountA))
        val asB = BillingRepository(
            prefs,
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = { accountB }
        )
        assertFalse("restarted as B must not inherit A's rejection", asB.isRejectedToken("tok-shared"))
        val asA = BillingRepository(
            prefs,
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = { accountA }
        )
        assertTrue("restarted as A still sees A's rejection", asA.isRejectedToken("tok-shared"))
    }

    @Test
    fun signedOutRejectionsDoNotBlockASignedInAccount() {
        val prefs = FakePrefs()
        var account: String? = null
        val repo = BillingRepository(
            prefs,
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = { account }
        )
        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-anon", isAcknowledged = false)
        repo.recordVerificationRejection("tok-anon", BillingRepository.SKU_INDIVIDUAL_PRO)
        assertTrue(repo.isRejectedToken("tok-anon"))

        account = BillingRepository.obfuscatedAccountId("owner@example.com")
        assertFalse("a signed-out rejection must not block a real account", repo.isRejectedToken("tok-anon"))
    }

    @Test
    fun legacyDeviceGlobalRejectionRecordWithoutAccountIsDropped() {
        var now = 1_000_000_000_000L
        val prefs = FakePrefs()
        prefs.edit()
            .putString(
                "safetylog_rejected_purchase_tokens",
                "[{\"hash\":\"${BillingRepository.hashPurchaseToken("tok-legacy")}\"," +
                    "\"sku\":\"${BillingRepository.SKU_INDIVIDUAL_PRO}\",\"rejectedAtMs\":$now}]"
            )
            .apply()
        val repo = BillingRepository(
            prefs,
            debugMode = false,
            deferAcknowledgement = true,
            obfuscatedAccountIdProvider = { BillingRepository.obfuscatedAccountId("owner@example.com") },
            nowMs = { now }
        )
        assertFalse("legacy device-global rejection must not lock the legitimate owner", repo.isRejectedToken("tok-legacy"))
    }

    // --- C: sign-out / account switch wipes per-account billing state ---

    @Test
    fun resetAccountStateWipesEntitlementsRosterAndCompanyConfigButKeepsGlobalPrefs() {
        val prefs = FakePrefs()
        prefs.edit()
            .putString("safetylog_active_tier", SubscriptionTier.ENTERPRISE.name)
            .putString("safetylog_payment_status", PaymentStatus.ACTIVE.name)
            .putBoolean("safetylog_one_time_ad_free", true)
            .putInt("safetylog_enterprise_seats", 12)
            .putString("theme_mode", "dark")
            .putString("safetylog_active_purchase_token", "legacy-raw-token")
            .apply()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        repo.onPurchaseVerified = { _, _ -> }
        repo.saveCompanyOAuthConfig(
            CompanyOAuthConfig(
                companyName = "Acme Safety",
                corporateDomain = "acme.example",
                webhookUrl = "https://hooks.acme.example/safetylog",
                webhookSecret = "webhook-secret-value",
                isConfigured = true
            )
        )
        repo.saveTeamMembersToPrefs(
            listOf(
                TeamMember(
                    id = "m-1",
                    email = "manager@acme.example",
                    name = "Ops Manager",
                    role = UserRole.MANAGER,
                    addedEpochMs = 1L,
                    isActive = true
                )
            )
        )
        repo.recordVerificationRejection("tok-prev-reject", BillingRepository.SKU_INDIVIDUAL_PRO)
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-prev-account", isAcknowledged = false)
        repo.scheduleVerificationRetry("tok-prev-account")
        assertTrue(repo.isProUser.value)
        assertTrue(repo.hasOneTimeAdFree.value)
        assertEquals(12, repo.enterpriseSeats.value)
        assertEquals(1, repo.teamMembers.value.size)
        assertEquals("Acme Safety", repo.companyOAuthConfig.value.companyName)
        assertTrue(repo.hasSnapshotDependentWork())

        repo.resetAccountState()

        assertEquals(SubscriptionTier.FREE, repo.currentTier.value)
        assertEquals(SubscriptionTier.FREE, repo.effectiveTier.value)
        assertEquals(PaymentStatus.ACTIVE, repo.paymentStatus.value)
        assertFalse(repo.isProUser.value)
        assertFalse(repo.isAdFree.value)
        assertFalse(repo.hasOneTimeAdFree.value)
        assertFalse(repo.canShareBetweenAccounts.value)
        assertFalse(repo.canUseCompanyOAuth.value)
        assertEquals(5, repo.enterpriseSeats.value)
        assertTrue(repo.teamMembers.value.isEmpty())
        assertEquals(CompanyOAuthConfig(), repo.companyOAuthConfig.value)
        assertFalse(repo.hasSnapshotDependentWork())
        assertFalse(repo.isRejectedToken("tok-prev-reject"))
        assertTrue(repo.pendingAcknowledgementTokens().isEmpty())
        assertTrue(repo.verifiedPurchaseTokens().isEmpty())
        assertTrue(repo.needsReverifyPurchaseTokens().isEmpty())

        // Persisted account keys are removed; app-global prefs survive.
        assertNull(prefs.getString("safetylog_active_tier", null))
        assertNull(prefs.getString("safetylog_payment_status", null))
        assertNull(prefs.getString("safetylog_team_members", null))
        assertNull(prefs.getString("safetylog_company_webhook_secret", null))
        assertNull(prefs.getString("safetylog_company_webhook_url", null))
        assertNull(prefs.getString("safetylog_rejected_purchase_tokens", null))
        assertNull(prefs.getString("safetylog_active_purchase_token", null))
        assertEquals("dark", prefs.getString("theme_mode", null))

        // A fresh repository on the same prefs starts clean (the next account inherits nothing).
        val nextAccount = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        assertEquals(SubscriptionTier.FREE, nextAccount.currentTier.value)
        assertFalse(nextAccount.isAdFree.value)
        assertFalse(nextAccount.hasOneTimeAdFree.value)
        assertEquals(5, nextAccount.enterpriseSeats.value)
        assertTrue(nextAccount.teamMembers.value.isEmpty())
        assertEquals(CompanyOAuthConfig(), nextAccount.companyOAuthConfig.value)
        assertFalse(nextAccount.isRejectedToken("tok-prev-reject"))
    }

    // --- E: raw purchase token never written to prefs ---

    @Test
    fun rawPurchaseTokenIsNeverWrittenAndLegacyKeyIsCleanedOnInit() {
        val prefs = FakePrefs()
        prefs.edit().putString("safetylog_active_purchase_token", "legacy-raw-token").apply()
        val repo = BillingRepository(prefs, debugMode = false, deferAcknowledgement = true)
        assertNull("legacy raw token key must be removed on init", prefs.getString("safetylog_active_purchase_token", null))

        repo.onPurchaseVerified = { _, _ -> }
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_INDIVIDUAL_PRO), "tok-raw-secret", isAcknowledged = false)
        repo.handleRecognizedPurchase(listOf(BillingRepository.SKU_AD_FREE), "tok-raw-adfree", isAcknowledged = false)

        assertNull(prefs.getString("safetylog_active_purchase_token", null))
        val dumped = prefs.all.values.joinToString("|") { it.toString() }
        assertFalse("no pref may contain the raw purchase token", dumped.contains("tok-raw-secret"))
        assertFalse(dumped.contains("tok-raw-adfree"))
    }

    // --- J: debug builds acknowledge immediately; only release + server defers ---

    @Test
    fun acknowledgementIsDeferredOnlyForReleaseBuildsWithServerAuthority() {
        assertTrue(BillingRepository.defaultDeferAcknowledgement(debugBuild = false, serverConfigured = true, testControlsEnabled = false))
        assertFalse("debug builds must acknowledge (Play auto-refunds unacknowledged after 3 days)", BillingRepository.defaultDeferAcknowledgement(debugBuild = true, serverConfigured = true, testControlsEnabled = false))
        assertFalse(BillingRepository.defaultDeferAcknowledgement(debugBuild = false, serverConfigured = false, testControlsEnabled = false))
        assertFalse(BillingRepository.defaultDeferAcknowledgement(debugBuild = false, serverConfigured = true, testControlsEnabled = true))
        assertFalse(BillingRepository.defaultDeferAcknowledgement(debugBuild = true, serverConfigured = false, testControlsEnabled = false))
        // Debug unit tests compile the debug variant: the app-wired default must be immediate ack.
        assertFalse("debug variant default must not defer acknowledgement", BillingRepository.defaultDeferAcknowledgement())
        assertEquals(
            AcknowledgementPlan.ACKNOWLEDGE_NOW,
            BillingRepository.acknowledgementPlan(BillingRepository.SKU_INDIVIDUAL_PRO, false, false)
        )
    }
}
