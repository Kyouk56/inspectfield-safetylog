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
 * Banner-ad suppression for screens that only hold the local billing flow: the
 * server-signed snapshot's effective tier wins when the server is configured and a
 * snapshot is cached, otherwise the local ad-free flag (matches the dashboard and the
 * purchase verification path, which both prefer the snapshot).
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
