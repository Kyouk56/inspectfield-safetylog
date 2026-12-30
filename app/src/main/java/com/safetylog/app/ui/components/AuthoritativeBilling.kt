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
import kotlinx.coroutines.delay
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

/**
 * Privileged-mutation gate for paywall actions on screens without a DashboardViewModel.
 * Same fail-closed rule as DashboardViewModel.canMutate: with server authority enabled a
 * valid unexpired signed snapshot AND connectivity are required; debug builds without a
 * server keep local fallback. Ticks so an expiring snapshot flips the gate.
 */
@Composable
internal fun rememberAuthoritativeMutationAllowed(): Boolean {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as? SafetyLogApp }
    val authorizationRepository = remember(app) { app?.authorizationRepository }
    val snapshotFlow = remember(authorizationRepository) {
        authorizationRepository?.snapshot ?: flowOf<AuthorizationSnapshot?>(null)
    }
    val onlineFlow = remember(app) {
        app?.networkMonitor?.isOnline ?: flowOf(true)
    }
    val rejectedFlow = remember(authorizationRepository) {
        authorizationRepository?.sessionRejected ?: flowOf(false)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = authorizationRepository?.snapshot?.value)
    val online by onlineFlow.collectAsStateWithLifecycle(initialValue = app?.networkMonitor?.isOnline?.value ?: true)
    val sessionRejected by rejectedFlow.collectAsStateWithLifecycle(
        initialValue = authorizationRepository?.sessionRejected?.value == true
    )
    val nowEpochSeconds by produceState(
        initialValue = AuthorizationPolicy.currentEpochSeconds(),
        snapshotFlow
    ) {
        while (true) {
            delay(30_000)
            value = AuthorizationPolicy.currentEpochSeconds()
        }
    }
    // Reading the tick forces re-evaluation of snapshot.isExpired as the clock advances.
    @Suppress("UNUSED_VARIABLE")
    val tick = nowEpochSeconds
    val signed = snapshot
    return AuthorizationPolicy.privilegedActionAllowed(
        serverConfigured = ServerAuthorization.isConfigured,
        hasSignedSnapshot = signed != null,
        snapshotExpired = signed?.isExpired ?: true,
        online = online,
        localFallbackAllowed = authorizationRepository?.allowsLocalFallback == true,
        sessionRejected = sessionRejected
    )
}
