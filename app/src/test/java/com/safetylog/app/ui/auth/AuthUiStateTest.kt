package com.safetylog.app.ui.auth

import com.safetylog.app.data.auth.SubscriptionTier
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthUiStateTest {

    @Test
    fun effectiveTierDefaultsToSubscriptionTier() {
        val state = AuthUiState(subscriptionTier = SubscriptionTier.INDIVIDUAL_PRO)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, state.effectiveTier)
    }

    @Test
    fun effectiveTierCanDifferFromStoredTier() {
        val state = AuthUiState(
            subscriptionTier = SubscriptionTier.INDIVIDUAL_PRO,
            effectiveTier = SubscriptionTier.FREE
        )
        assertEquals(SubscriptionTier.FREE, state.effectiveTier)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, state.subscriptionTier)
    }
}
