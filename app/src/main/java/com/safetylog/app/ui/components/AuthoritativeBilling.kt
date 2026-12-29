package com.safetylog.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.safetylog.app.SafetyLogApp
import com.safetylog.app.data.auth.AuthorizationPolicy
import com.safetylog.app.data.auth.AuthorizationSnapshot
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.util.ServerAuthorization
import kotlinx.coroutines.flow.flowOf

/**
 * Tier / payment status for paywalls on screens that only hold the local billing flow.
 * Uses the same snapshot + bounded offline grace + rejection rule as the Dashboard
 * ([AuthorizationPolicy.paywallTierStatus]) so an admin-granted snapshot tier is not
 * displayed as "Standard Free" and a rejected session trusts nothing local.
 */
@Composable
internal fun rememberAuthoritativePaywallStatus(
    localTier: SubscriptionTier,
    localEffectiveTier: SubscriptionTier,
    localPaymentStatus: PaymentStatus
): AuthorizationPolicy.PaywallTierStatus {
    val context = LocalContext.current
    val authorizationRepository = remember(context) {
        (context.applicationContext as? SafetyLogApp)?.authorizationRepository
    }
    val snapshotFlow = remember(authorizationRepository) {
        authorizationRepository?.snapshot ?: flowOf<AuthorizationSnapshot?>(null)
    }
    val rejectedFlow = remember(authorizationRepository) {
        authorizationRepository?.sessionRejected ?: flowOf(false)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = authorizationRepository?.snapshot?.value)
    val sessionRejected by rejectedFlow.collectAsStateWithLifecycle(
        initialValue = authorizationRepository?.sessionRejected?.value == true
    )
    // Re-check the bounded offline grace when it expires, not only on a state change.
    val nowEpochSeconds by produceState(
        initialValue = AuthorizationPolicy.currentEpochSeconds(),
        snapshotFlow
    ) {
        AuthorizationPolicy.graceTickFlowWhenActive(snapshotFlow).collect { value = it }
    }
    return AuthorizationPolicy.paywallTierStatus(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        sessionRejected = sessionRejected,
        localTier = localTier,
        localEffectiveTier = localEffectiveTier,
        localPaymentStatus = localPaymentStatus,
        nowEpochSeconds = nowEpochSeconds
    )
}
