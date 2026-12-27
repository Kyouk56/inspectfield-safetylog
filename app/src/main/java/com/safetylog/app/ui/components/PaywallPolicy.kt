package com.safetylog.app.ui.components

import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier

/** Pure paywall decisions, kept free of Compose/Android so they can be unit tested. */
object PaywallPolicy {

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
}
