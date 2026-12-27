package com.safetylog.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
 * local auth session: the server-signed snapshot wins when configured, otherwise the
 * signed-in user's role, otherwise USER (matches AuthorizationPolicy.resolveReadOnlyRole).
 */
@Composable
internal fun rememberAuthoritativeRole(localRole: UserRole?): UserRole {
    val context = LocalContext.current
    val authorizationRepository = remember(context) {
        (context.applicationContext as? SafetyLogApp)?.authorizationRepository
    }
    val snapshotFlow = remember(authorizationRepository) {
        authorizationRepository?.snapshot ?: flowOf<AuthorizationSnapshot?>(null)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = authorizationRepository?.snapshot?.value)
    return AuthorizationPolicy.resolveReadOnlyRole(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        localRole = localRole
    )
}
