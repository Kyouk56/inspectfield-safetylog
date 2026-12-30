package com.safetylog.app.ui.inspection

import com.safetylog.app.data.auth.SubscriptionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectionUiStateTest {

    @Test
    fun freshInspectionIsNotPreCertified() {
        val state = InspectionUiState()
        assertFalse(state.isPressureOk)
        assertFalse(state.isHoseIntact)
        assertFalse(state.isPinSealed)
        assertFalse(state.isSignagePresent)
        assertFalse(state.isAccessUnobstructed)
        assertFalse(state.isAllChecksPassed)
        assertEquals("DEFICIENT", state.overallStatus)
    }

    @Test
    fun untouchedInspectionWithSignatureCannotSaveWithoutRemarks() {
        val check = InspectionUiState().saveCheck("/tmp/sig.png")
        assertTrue(check is InspectionSaveCheck.Blocked)
        assertTrue(
            "an untouched audit must demand remarks",
            (check as InspectionSaveCheck.Blocked).message.contains("observations/remarks are required")
        )
    }

    @Test
    fun remarksAreCheckedBeforeSignature() {
        // Remarks come first so the user is not bounced from one error to the next.
        assertEquals(
            InspectionUiState().saveCheck(null),
            InspectionUiState().saveCheck("/tmp/sig.png")
        )
    }

    @Test
    fun deficientInspectionSavesWithRemarksAndSignature() {
        val state = InspectionUiState(notes = "Gauge needle in red zone; tagged out of service")
        assertEquals(InspectionSaveCheck.Ready("/tmp/sig.png"), state.saveCheck("/tmp/sig.png"))
        assertTrue(state.saveCheck(null) is InspectionSaveCheck.Blocked)
        assertTrue(state.saveCheck("   ") is InspectionSaveCheck.Blocked)
    }

    @Test
    fun allChecksPassedNeedsOnlySignature() {
        val passed = passedState()
        assertEquals(InspectionSaveCheck.Ready("/tmp/sig.png"), passed.saveCheck("/tmp/sig.png"))
        assertTrue(passed.saveCheck(null) is InspectionSaveCheck.Blocked)
    }

    @Test
    fun oneUncheckedBoxIsDeficient() {
        val state = passedState().copy(isPinSealed = false)
        assertEquals("DEFICIENT", state.overallStatus)
        assertTrue(state.saveCheck("/tmp/sig.png") is InspectionSaveCheck.Blocked)
    }

    @Test
    fun doubleTapSaveGuardRejectsWhenAlreadySaving() {
        assertTrue(InspectionViewModel.shouldStartSave(isSaving = false))
        assertFalse(InspectionViewModel.shouldStartSave(isSaving = true))
    }

    @Test
    fun standardFreeNeverLaunchesPlayBillingFlow() {
        assertFalse(InspectionViewModel.launchesPlayBillingFlow(SubscriptionTier.FREE))
        assertTrue(InspectionViewModel.launchesPlayBillingFlow(SubscriptionTier.AD_FREE))
        assertTrue(InspectionViewModel.launchesPlayBillingFlow(SubscriptionTier.INDIVIDUAL_PRO))
        assertTrue(InspectionViewModel.launchesPlayBillingFlow(SubscriptionTier.ENTERPRISE))
    }

    @Test
    fun testUpgradeOnlyPromotesToProWhenNoPaidTierWasSelected() {
        assertTrue(
            InspectionViewModel.shouldPromoteToProOnTestUpgrade(
                SubscriptionTier.FREE,
                SubscriptionTier.FREE
            )
        )
        assertFalse(
            "Enterprise selection must not be clobbered by setProStatus",
            InspectionViewModel.shouldPromoteToProOnTestUpgrade(
                SubscriptionTier.ENTERPRISE,
                SubscriptionTier.ENTERPRISE
            )
        )
        assertFalse(
            "Ad-Free selection must not be clobbered by setProStatus",
            InspectionViewModel.shouldPromoteToProOnTestUpgrade(
                SubscriptionTier.AD_FREE,
                SubscriptionTier.AD_FREE
            )
        )
    }

    @Test
    fun releasePurchasePendingResumePolicy() {
        assertFalse(InspectionViewModel.shouldResumePendingSave(upgradePending = false, isProEntitled = true))
        assertFalse(InspectionViewModel.shouldResumePendingSave(upgradePending = true, isProEntitled = false))
        assertTrue(InspectionViewModel.shouldResumePendingSave(upgradePending = true, isProEntitled = true))
    }

    @Test
    fun pendingFlagSurvivesLaunchDismissalButClearsOnUserDismissal() {
        assertTrue(InspectionViewModel.pendingAfterDismiss(justLaunched = true, currentPending = true))
        assertFalse(InspectionViewModel.pendingAfterDismiss(justLaunched = false, currentPending = true))
        assertFalse(InspectionViewModel.pendingAfterDismiss(justLaunched = true, currentPending = false))
    }

    @Test
    fun upgradePendingDefaultsFalse() {
        assertFalse(InspectionUiState().upgradePending)
    }

    @Test
    fun adBannerPaywallLaunchNeverArmsPendingUpgrade() {
        // Opening the paywall from an ad banner never hit the quota wall: no quota request.
        assertFalse(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = false,
                tier = SubscriptionTier.INDIVIDUAL_PRO
            )
        )
        assertFalse(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = false,
                tier = SubscriptionTier.ENTERPRISE
            )
        )
    }

    @Test
    fun adFreePurchaseNeverArmsPendingUpgrade() {
        assertFalse(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = true,
                tier = SubscriptionTier.AD_FREE
            )
        )
        assertFalse(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = true,
                tier = SubscriptionTier.FREE
            )
        )
        // Test builds never arm (the synchronous test save path handles it).
        assertFalse(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = false,
                quotaBlockedSaveRequested = true,
                tier = SubscriptionTier.INDIVIDUAL_PRO
            )
        )
        // Only a quota-blocked save request for a Pro-type tier arms the release resume.
        assertTrue(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = true,
                tier = SubscriptionTier.INDIVIDUAL_PRO
            )
        )
        assertTrue(
            InspectionViewModel.shouldArmPendingUpgrade(
                releaseBuild = true,
                quotaBlockedSaveRequested = true,
                tier = SubscriptionTier.ENTERPRISE
            )
        )
    }

    @Test
    fun validationOrQuotaBlocksKeepPendingUpgradeUntilProAtEntry() {
        // Not Pro yet (validation failed / quota blocked): pending must be kept for resume.
        assertFalse(
            InspectionViewModel.shouldClearPendingUpgradeOnSave(isProEntitlement = false, upgradePending = true)
        )
        assertTrue(
            InspectionViewModel.shouldClearPendingUpgradeOnSave(isProEntitlement = true, upgradePending = true)
        )
        assertFalse(
            InspectionViewModel.shouldClearPendingUpgradeOnSave(isProEntitlement = true, upgradePending = false)
        )
    }

    @Test
    fun purchaseCancelRejectionAndErrorsClearPendingUpgrade() {
        val armed = 5L
        assertTrue(
            InspectionViewModel.shouldClearPendingUpgrade(
                com.safetylog.app.data.PurchaseFlowResult(
                    code = com.android.billingclient.api.BillingClient.BillingResponseCode.USER_CANCELED,
                    sequence = 6L
                ),
                armed
            )
        )
        assertTrue(
            InspectionViewModel.shouldClearPendingUpgrade(
                com.safetylog.app.data.PurchaseFlowResult(
                    code = com.safetylog.app.data.BillingRepository.PURCHASE_FLOW_VERIFICATION_REJECTED,
                    sequence = 6L
                ),
                armed
            )
        )
        assertTrue(
            InspectionViewModel.shouldClearPendingUpgrade(
                com.safetylog.app.data.PurchaseFlowResult(
                    code = com.android.billingclient.api.BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                    sequence = 6L
                ),
                armed
            )
        )
        // OK / stale events from before arming never clear the pending save.
        assertFalse(
            InspectionViewModel.shouldClearPendingUpgrade(
                com.safetylog.app.data.PurchaseFlowResult(
                    code = com.android.billingclient.api.BillingClient.BillingResponseCode.OK,
                    sequence = 6L
                ),
                armed
            )
        )
        assertFalse(
            InspectionViewModel.shouldClearPendingUpgrade(
                com.safetylog.app.data.PurchaseFlowResult(
                    code = com.android.billingclient.api.BillingClient.BillingResponseCode.USER_CANCELED,
                    sequence = 5L
                ),
                armed
            )
        )
        assertFalse(InspectionViewModel.shouldClearPendingUpgrade(null, armed))
    }

    @Test
    fun pendingTimeoutClearsOnlyTheAttemptThatArmedIt() {
        assertTrue(InspectionViewModel.shouldClearPendingOnTimeout(token = 2, currentToken = 2, upgradePending = true))
        assertFalse(InspectionViewModel.shouldClearPendingOnTimeout(token = 1, currentToken = 2, upgradePending = true))
        assertFalse(InspectionViewModel.shouldClearPendingOnTimeout(token = 2, currentToken = 2, upgradePending = false))
    }

    private fun passedState() = InspectionUiState(
        isPressureOk = true,
        isHoseIntact = true,
        isPinSealed = true,
        isSignagePresent = true,
        isAccessUnobstructed = true
    )
}
