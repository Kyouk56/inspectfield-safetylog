package com.safetylog.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
 * snapshot's effective tier can grant ad-free (expired snapshots included, so an offline
 * paid user keeps it), a local paid grant is never hidden, and with no snapshot the local
 * ad-free flag decides — all decided by [AuthorizationPolicy.resolveEffectiveAdFree]
 * (shared with the dashboard and inspection screens).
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
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = authorizationRepository?.snapshot?.value)
    return AuthorizationPolicy.resolveEffectiveAdFree(
        serverConfigured = ServerAuthorization.isConfigured,
        snapshot = snapshot,
        localAdFree = localAdFree
    )
}
