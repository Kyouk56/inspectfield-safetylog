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
import com.safetylog.app.util.ServerAuthorization
import kotlinx.coroutines.flow.flowOf

/**
 * Banner-ad suppression for screens that only hold the local billing flow: a cached signed
 * snapshot's effective tier can grant ad-free while it is within the bounded offline grace,
 * a local paid grant is never hidden, and with no snapshot the local ad-free flag decides —
 * all decided by [AuthorizationPolicy.resolveEffectiveAdFree] (shared with the dashboard
 * and inspection screens). A server-rejected session grants no ad-free at all.
 */
@Composable
internal fun rememberEffectiveAdFree(localAdFree: Boolean): Boolean {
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
    return AuthorizationPolicy.resolveEffectiveAdFree(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        localAdFree = localAdFree,
        nowEpochSeconds = nowEpochSeconds,
        sessionRejected = sessionRejected
    )
}

/**
 * Cross-account sharing gating for screens that only hold the local billing flow, using
 * the same authoritative snapshot rule as the dashboard ([AuthorizationPolicy.allowsSharingEntitlement]);
 * a server-rejected session grants no sharing until sign-in stores a new snapshot.
 */
@Composable
internal fun rememberAuthoritativeSharing(localAllowsSharing: Boolean): Boolean {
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
    val nowEpochSeconds by produceState(
        initialValue = AuthorizationPolicy.currentEpochSeconds(),
        snapshotFlow
    ) {
        AuthorizationPolicy.graceTickFlowWhenActive(snapshotFlow).collect { value = it }
    }
    return AuthorizationPolicy.allowsSharingEntitlement(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        localAllowsSharing = localAllowsSharing,
        nowEpochSeconds = nowEpochSeconds,
        sessionRejected = sessionRejected
    )
}
