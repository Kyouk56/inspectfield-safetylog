package com.safetylog.app.ui.components

import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import java.util.Locale

/** Pure paywall decisions, kept free of Compose/Android so they can be unit tested. */
object PaywallPolicy {

    const val ENTERPRISE_SEAT_PRICE_LABEL = "$0.50/seat/mo"

    /** Recurring tiers are billed by Google Play; AD_FREE is a one-time purchase. */
    fun isRecurring(tier: SubscriptionTier): Boolean =
        tier == SubscriptionTier.INDIVIDUAL_PRO || tier == SubscriptionTier.ENTERPRISE

    /**
     * Confirming "Standard Free" in a release build while a live recurring subscription is
     * in good standing must route to Google Play instead of applying a local FREE tier:
     * Play keeps billing the subscription until it is cancelled there, so a local reset
     * would only hide a subscription the user is still paying for.
     */
    fun requiresPlayManagementForFreeSelection(
        selectedTier: SubscriptionTier,
        currentTier: SubscriptionTier,
        paymentStatus: PaymentStatus,
        testControlsEnabled: Boolean
    ): Boolean = !testControlsEnabled &&
        selectedTier == SubscriptionTier.FREE &&
        isRecurring(currentTier) &&
        paymentStatus.isGoodStanding

    /**
     * The +/- seat stepper and its computed "N users × $0.50" total are a test-build
     * simulation. In release Play Billing 7+ carries no per-flow quantity (seats come from
     * the Play subscription / signed snapshot), so the sheet must not present a computed
     * total as the charge or offer seat changes the app cannot bill.
     */
    fun showsSeatStepper(testControlsEnabled: Boolean): Boolean = testControlsEnabled

    /** Release-mode replacement for the simulated seat total: a static, accurate note. */
    fun enterpriseSeatNote(testControlsEnabled: Boolean): String =
        if (testControlsEnabled) "" else "Seat quantity is managed through your Google Play subscription."

    /** Test-build simulated monthly total; null outside test builds (see [showsSeatStepper]). */
    fun enterpriseSeatTotalLabel(seats: Int, testControlsEnabled: Boolean): String? =
        if (!testControlsEnabled) {
            null
        } else {
            "Total: $seats users × $0.50 = \$${String.format(Locale.US, "%.2f", seats * 0.50f)}/month"
        }

    /**
     * Organization Enterprise billing (plan/seats/cancel) is reserved for roles with
     * billing authority. Personal tiers (AD_FREE / INDIVIDUAL_PRO) stay self-service for
     * any role. Matches both the raw and snapshot-resolved tier so a member whose screen
     * shows Enterprise can never act on billing.
     */
    fun corporateBillingRestricted(
        tier: SubscriptionTier,
        effectiveTier: SubscriptionTier,
        userRole: UserRole
    ): Boolean =
        (tier == SubscriptionTier.ENTERPRISE || effectiveTier == SubscriptionTier.ENTERPRISE) &&
            !userRole.canManageBilling

    /** "Manage Seats" only applies to Enterprise; personal plans manage the plan itself. */
    fun planManagementButtonLabel(effectiveTier: SubscriptionTier): String =
        if (effectiveTier == SubscriptionTier.ENTERPRISE) "Manage Seats" else "Manage Plan"

    /** Status badge copy for the Settings subscription card, keyed on the resolved tier. */
    fun subscriptionBadgeLabel(
        paymentStatus: PaymentStatus,
        effectiveTier: SubscriptionTier
    ): String = when (paymentStatus) {
        PaymentStatus.ACTIVE -> when (effectiveTier) {
            SubscriptionTier.FREE -> "STANDARD FREE"
            SubscriptionTier.AD_FREE -> "ACTIVE AD-FREE"
            SubscriptionTier.INDIVIDUAL_PRO -> "PRO ACTIVE"
            SubscriptionTier.ENTERPRISE -> "ENTERPRISE ACTIVE"
        }
        PaymentStatus.PAYMENT_FAILED -> "PAST DUE"
        PaymentStatus.CANCELLED -> "CANCELLED"
        PaymentStatus.GRACE_PERIOD -> "GRACE PERIOD"
    }

    /** Confirm-button label for the currently selected plan. */
    fun confirmButtonLabel(
        selectedTier: SubscriptionTier,
        enterpriseSeats: Int,
        corporateMemberRestricted: Boolean,
        testControlsEnabled: Boolean,
        mutationBlocked: Boolean = false
    ): String {
        if (mutationBlocked) return "Sign in and reconnect to manage billing"
        if (corporateMemberRestricted) return "Managed by Account Admin or Owner"
        return when (selectedTier) {
            SubscriptionTier.AD_FREE -> "Activate Ad-Free Pass • $2.99"
            SubscriptionTier.INDIVIDUAL_PRO -> "Subscribe Individual Share • $0.99/mo"
            SubscriptionTier.ENTERPRISE -> if (testControlsEnabled) {
                "Activate Enterprise ($enterpriseSeats users) • \$${String.format(Locale.US, "%.2f", enterpriseSeats * 0.50f)}/mo"
            } else {
                "Subscribe Enterprise • $ENTERPRISE_SEAT_PRICE_LABEL"
            }
            SubscriptionTier.FREE -> "Confirm Standard Free"
        }
    }
}
