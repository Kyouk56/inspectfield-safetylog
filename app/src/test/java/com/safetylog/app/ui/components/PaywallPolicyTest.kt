package com.safetylog.app.ui.components

import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaywallPolicyTest {

    @Test
    fun releaseRecurringSubscriberFreeSelectionRoutesToPlay() {
        for (tier in listOf(SubscriptionTier.INDIVIDUAL_PRO, SubscriptionTier.ENTERPRISE)) {
            assertTrue(
                "release $tier -> FREE must be managed in Google Play",
                PaywallPolicy.requiresPlayManagementForFreeSelection(
                    selectedTier = SubscriptionTier.FREE,
                    currentTier = tier,
                    paymentStatus = PaymentStatus.ACTIVE,
                    testControlsEnabled = false
                )
            )
            assertTrue(
                "a grace-period $tier subscription is still live",
                PaywallPolicy.requiresPlayManagementForFreeSelection(
                    selectedTier = SubscriptionTier.FREE,
                    currentTier = tier,
                    paymentStatus = PaymentStatus.GRACE_PERIOD,
                    testControlsEnabled = false
                )
            )
        }
    }

    @Test
    fun testBuildsAndNonRecurringTiersKeepLocalBehaviour() {
        assertFalse(
            "test builds simulate the downgrade locally",
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.FREE,
                currentTier = SubscriptionTier.ENTERPRISE,
                paymentStatus = PaymentStatus.ACTIVE,
                testControlsEnabled = true
            )
        )
        // Free / Ad-Free have no recurring Play subscription to protect.
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.FREE,
                currentTier = SubscriptionTier.FREE,
                paymentStatus = PaymentStatus.ACTIVE,
                testControlsEnabled = false
            )
        )
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.FREE,
                currentTier = SubscriptionTier.AD_FREE,
                paymentStatus = PaymentStatus.ACTIVE,
                testControlsEnabled = false
            )
        )
        // A cancelled / failed subscription is already not entitled.
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.FREE,
                currentTier = SubscriptionTier.INDIVIDUAL_PRO,
                paymentStatus = PaymentStatus.CANCELLED,
                testControlsEnabled = false
            )
        )
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.FREE,
                currentTier = SubscriptionTier.INDIVIDUAL_PRO,
                paymentStatus = PaymentStatus.PAYMENT_FAILED,
                testControlsEnabled = false
            )
        )
        // Paid selections never take the FREE downgrade path.
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.AD_FREE,
                currentTier = SubscriptionTier.INDIVIDUAL_PRO,
                paymentStatus = PaymentStatus.ACTIVE,
                testControlsEnabled = false
            )
        )
        assertFalse(
            PaywallPolicy.requiresPlayManagementForFreeSelection(
                selectedTier = SubscriptionTier.INDIVIDUAL_PRO,
                currentTier = SubscriptionTier.INDIVIDUAL_PRO,
                paymentStatus = PaymentStatus.ACTIVE,
                testControlsEnabled = false
            )
        )
    }

    @Test
    fun recurringTierClassification() {
        assertTrue(PaywallPolicy.isRecurring(SubscriptionTier.INDIVIDUAL_PRO))
        assertTrue(PaywallPolicy.isRecurring(SubscriptionTier.ENTERPRISE))
        assertFalse(PaywallPolicy.isRecurring(SubscriptionTier.FREE))
        assertFalse(PaywallPolicy.isRecurring(SubscriptionTier.AD_FREE))
    }

    @Test
    fun enterpriseSeatStepperIsATestBuildOnlySimulation() {
        assertTrue(PaywallPolicy.showsSeatStepper(testControlsEnabled = true))
        assertFalse("release must not offer a seat stepper the app cannot bill", PaywallPolicy.showsSeatStepper(testControlsEnabled = false))

        assertEquals("Total: 5 users × $0.50 = \$2.50/month", PaywallPolicy.enterpriseSeatTotalLabel(5, testControlsEnabled = true))
        assertNull("release must not present a computed charge", PaywallPolicy.enterpriseSeatTotalLabel(5, testControlsEnabled = false))
        assertTrue(PaywallPolicy.enterpriseSeatNote(false).contains("provisioned by your organization administrator"))
        assertEquals("", PaywallPolicy.enterpriseSeatNote(true))
    }

    @Test
    fun confirmButtonLabelMatchesReleaseWording() {
        assertEquals(
            "Subscribe Enterprise • \$0.50/seat/mo",
            PaywallPolicy.confirmButtonLabel(
                selectedTier = SubscriptionTier.ENTERPRISE,
                enterpriseSeats = 5,
                corporateMemberRestricted = false,
                testControlsEnabled = false
            )
        )
        assertEquals(
            "Activate Enterprise (5 users) • \$2.50/mo",
            PaywallPolicy.confirmButtonLabel(
                selectedTier = SubscriptionTier.ENTERPRISE,
                enterpriseSeats = 5,
                corporateMemberRestricted = false,
                testControlsEnabled = true
            )
        )
        assertEquals(
            "Managed by Account Admin or Owner",
            PaywallPolicy.confirmButtonLabel(
                selectedTier = SubscriptionTier.ENTERPRISE,
                enterpriseSeats = 5,
                corporateMemberRestricted = true,
                testControlsEnabled = false
            )
        )
        assertEquals(
            "Confirm Standard Free",
            PaywallPolicy.confirmButtonLabel(SubscriptionTier.FREE, 5, corporateMemberRestricted = false, testControlsEnabled = false)
        )
        assertEquals(
            "Sign in and reconnect to manage billing",
            PaywallPolicy.confirmButtonLabel(
                selectedTier = SubscriptionTier.ENTERPRISE,
                enterpriseSeats = 5,
                corporateMemberRestricted = false,
                testControlsEnabled = false,
                mutationBlocked = true
            )
        )
    }

    @Test
    fun enterpriseBillingRestrictionAppliesToRawOrResolvedEnterpriseAndOnlyBillingRoles() {
        // Enterprise org: only Owner / Account Admin may act on org billing.
        assertTrue(PaywallPolicy.corporateBillingRestricted(SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE, UserRole.USER))
        assertTrue(PaywallPolicy.corporateBillingRestricted(SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE, UserRole.MANAGER))
        assertFalse(PaywallPolicy.corporateBillingRestricted(SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE, UserRole.ACCOUNT_ADMIN))
        assertFalse(PaywallPolicy.corporateBillingRestricted(SubscriptionTier.ENTERPRISE, SubscriptionTier.ENTERPRISE, UserRole.OWNER))
        // Displayed/resolved Enterprise tier also restricts even if the raw tier lagged.
        assertTrue(PaywallPolicy.corporateBillingRestricted(SubscriptionTier.FREE, SubscriptionTier.ENTERPRISE, UserRole.USER))
        // Solo personal plans are self-service for any role (never org-billing locked).
        for (tier in listOf(SubscriptionTier.FREE, SubscriptionTier.AD_FREE, SubscriptionTier.INDIVIDUAL_PRO)) {
            assertFalse(PaywallPolicy.corporateBillingRestricted(tier, tier, UserRole.USER))
            assertFalse(PaywallPolicy.corporateBillingRestricted(tier, tier, UserRole.MANAGER))
        }
    }

    @Test
    fun subscriptionBadgeLabelReflectsResolvedTier() {
        assertEquals("STANDARD FREE", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.ACTIVE, SubscriptionTier.FREE))
        assertEquals("ACTIVE AD-FREE", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.ACTIVE, SubscriptionTier.AD_FREE))
        assertEquals("PRO ACTIVE", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.ACTIVE, SubscriptionTier.INDIVIDUAL_PRO))
        assertEquals("ENTERPRISE ACTIVE", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.ACTIVE, SubscriptionTier.ENTERPRISE))
        assertEquals("PAST DUE", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.PAYMENT_FAILED, SubscriptionTier.INDIVIDUAL_PRO))
        assertEquals("CANCELLED", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.CANCELLED, SubscriptionTier.INDIVIDUAL_PRO))
        assertEquals("GRACE PERIOD", PaywallPolicy.subscriptionBadgeLabel(PaymentStatus.GRACE_PERIOD, SubscriptionTier.INDIVIDUAL_PRO))
    }

    @Test
    fun manageButtonOnlySaysSeatsForEnterprise() {
        assertEquals("Manage Seats", PaywallPolicy.planManagementButtonLabel(SubscriptionTier.ENTERPRISE))
        assertEquals("Manage Plan", PaywallPolicy.planManagementButtonLabel(SubscriptionTier.INDIVIDUAL_PRO))
        assertEquals("Manage Plan", PaywallPolicy.planManagementButtonLabel(SubscriptionTier.AD_FREE))
        assertEquals("Manage Plan", PaywallPolicy.planManagementButtonLabel(SubscriptionTier.FREE))
    }
}
