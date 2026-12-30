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
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.util.ServerAuthorization
import kotlinx.coroutines.flow.flowOf

/**
 * Resolves the role used for read-only paywall gating on screens that only hold the
 * local auth session: the server-signed snapshot wins while it is within the bounded
 * offline grace, otherwise the signed-in user's role, otherwise USER — and a session the
 * server rejected is USER until a new snapshot is stored (matches
 * AuthorizationPolicy.resolveReadOnlyRole).
 */
@Composable
internal fun rememberAuthoritativeRole(localRole: UserRole?): UserRole {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as? SafetyLogApp }
    val authorizationRepository = remember(app) { app?.authorizationRepository }
    val authRepository = remember(app) { app?.authRepository }
    val snapshotFlow = remember(authorizationRepository) {
        authorizationRepository?.snapshot ?: flowOf<AuthorizationSnapshot?>(null)
    }
    val rejectedFlow = remember(authorizationRepository) {
        authorizationRepository?.sessionRejected ?: flowOf(false)
    }
    val userFlow = remember(authRepository) {
        authRepository?.currentUser ?: flowOf<com.safetylog.app.data.auth.AuthUser?>(null)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = authorizationRepository?.snapshot?.value)
    val sessionRejected by rejectedFlow.collectAsStateWithLifecycle(
        initialValue = authorizationRepository?.sessionRejected?.value == true
    )
    val currentUser by userFlow.collectAsStateWithLifecycle(initialValue = authRepository?.currentUser?.value)
    // Re-check the bounded offline grace when it expires, not only on a state change.
    val nowEpochSeconds by produceState(
        initialValue = AuthorizationPolicy.currentEpochSeconds(),
        snapshotFlow
    ) {
        AuthorizationPolicy.graceTickFlowWhenActive(snapshotFlow).collect { value = it }
    }
    return AuthorizationPolicy.resolveReadOnlyRole(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        localRole = localRole,
        nowEpochSeconds = nowEpochSeconds,
        sessionRejected = sessionRejected,
        authEmail = currentUser?.email,
        authProvider = currentUser?.provider,
        testControlsEnabled = com.safetylog.app.util.TestControls.isEnabled
    )
}
