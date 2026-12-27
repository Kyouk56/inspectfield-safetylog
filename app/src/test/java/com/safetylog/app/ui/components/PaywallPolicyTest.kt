package com.safetylog.app.ui.components

import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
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
        assertTrue(PaywallPolicy.enterpriseSeatNote(false).contains("Google Play"))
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
    }
}
