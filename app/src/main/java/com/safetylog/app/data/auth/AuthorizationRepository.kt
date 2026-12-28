package com.safetylog.app.data.auth

import android.util.Log
import com.safetylog.app.util.PurchaseVerificationPolicy
import com.safetylog.app.util.ServerAuthorization
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Persistence seam for the cached signed snapshot token and the session-rejected marker
 * (production: [SecureTokenStorage]).
 */
internal interface AuthorizationSnapshotStore {
    fun getSnapshotToken(): String?
    fun setSnapshotToken(token: String?)
    fun getSessionRejected(): Boolean
    fun setSessionRejected(rejected: Boolean)
}

private class SecureTokenSnapshotStore(private val secureStorage: SecureTokenStorage) : AuthorizationSnapshotStore {
    override fun getSnapshotToken(): String? = secureStorage.getAuthorizationSnapshot()
    override fun setSnapshotToken(token: String?) = secureStorage.setAuthorizationSnapshot(token)
    override fun getSessionRejected(): Boolean = secureStorage.getSessionRejected()
    override fun setSessionRejected(rejected: Boolean) = secureStorage.setSessionRejected(rejected)
}

/**
 * Owns the server-signed authorization decision. When the server is configured its
 * snapshot overrides every locally derived role / entitlement within the bounded offline
 * grace (see [AuthorizationPolicy.OFFLINE_GRACE_SECONDS]), so an offline paid user keeps
 * their server-issued tier while the refresh loop catches up. When the server keeps
 * rejecting the cached snapshot (repeated 401s) the session is marked rejected and
 * nothing local is trusted until a successful sign-in stores a new snapshot. Privileged
 * mutations require a fresh server round-trip (fail-closed offline).
 */
class AuthorizationRepository internal constructor(
    private val api: AuthorizationApi,
    private val snapshotStore: AuthorizationSnapshotStore,
    private val publicKeySpkiBase64: String = ServerAuthorization.PUBLIC_KEY_SPKI_BASE64,
    // Persisting a snapshot touches Keystore-backed storage; tests inject a test dispatcher.
    private val persistenceDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        api: AuthorizationApi,
        secureStorage: SecureTokenStorage,
        publicKeySpkiBase64: String = ServerAuthorization.PUBLIC_KEY_SPKI_BASE64
    ) : this(api, SecureTokenSnapshotStore(secureStorage), publicKeySpkiBase64)

    private val _snapshot = MutableStateFlow<AuthorizationSnapshot?>(null)
    val snapshot: StateFlow<AuthorizationSnapshot?> = _snapshot.asStateFlow()

    /**
     * True after the server rejected the cached session (repeated 401s on auto-refresh).
     * Policy helpers and screens must then trust nothing local (no fallback to local paid
     * flags or roles) until a successful sign-in stores a new snapshot.
     */
    private val _sessionRejected = MutableStateFlow(false)
    val sessionRejected: StateFlow<Boolean> = _sessionRejected.asStateFlow()

    /**
     * Bumped every time a NEW signed snapshot is stored (sign-in, exchange, verification,
     * team update). The auto-refresh loop watches it so a fresh snapshot ends any failure
     * backoff the loop was serving for the previous session.
     */
    private val snapshotGeneration = MutableStateFlow(0L)

    private var refreshJob: Job? = null

    /**
     * Invoked after a NEW signed snapshot is stored ([store]). The app wires this to retry
     * Play purchase verifications that were waiting for a snapshot (no-op when nothing is
     * pending, so routine refresh snapshots do not re-query Play). Runs on the repository's
     * IO persistence dispatcher; exceptions are logged and never fail the sign-in.
     */
    var onSnapshotStored: (() -> Unit)? = null

    /** Keep the signed decision fresh while the app is alive, so long sessions don't
     * silently lose their authoritative role/tier after the snapshot TTL expires. */
    fun startAutoRefresh(scope: CoroutineScope) {
        if (!ServerAuthorization.isConfigured) return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            runAutoRefreshLoop(
                intervalMs = AUTO_REFRESH_INTERVAL_MS,
                hasSnapshot = { _snapshot.value != null },
                refresh = { refresh() },
                snapshotGeneration = snapshotGeneration,
                // The server kept rejecting the cached snapshot token: drop it (memory and
                // secure storage) and mark the session rejected so nothing local is trusted.
                onSessionRejected = { rejectSession() }
            )
        }
    }

    fun stopAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = null
    }

    /** True when a server decision is available and actually configured for this build. */
    val usesServerAuthority: Boolean
        get() = ServerAuthorization.isConfigured && _snapshot.value != null

    /** Debug/test builds may fall back to local-only behavior when no server is configured. */
    val allowsLocalFallback: Boolean
        get() = TestControls.isEnabled && !ServerAuthorization.isConfigured

    fun restoreCachedSnapshot() {
        // Restore the persisted rejected-session marker even when no snapshot is cached:
        // rejectSession() dropped the snapshot, and after a process restart the missing
        // snapshot alone must not silently re-enable local entitlements.
        var persistedRejected = snapshotStore.getSessionRejected()
        val token = snapshotStore.getSnapshotToken()
        if (token != null) {
            val parsed = AuthorizationSnapshot.parseAndVerify(token, publicKeySpkiBase64)
            if (parsed != null) {
                // Retain even expired snapshots so refresh/grace evaluation can occur.
                _snapshot.value = parsed
                if (persistedRejected) {
                    // A valid signed snapshot is a server decision: it supersedes the marker.
                    persistedRejected = false
                    snapshotStore.setSessionRejected(false)
                }
            } else {
                snapshotStore.setSnapshotToken(null)
            }
        }
        _sessionRejected.value = persistedRejected
    }

    suspend fun exchange(idToken: String, nonce: String): ApiResult<AuthorizationSnapshot> =
        when (val result = api.exchange(idToken, nonce)) {
            is ApiResult.Success -> store(result.value)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }

    suspend fun signInWithEmail(email: String, password: String): ApiResult<AuthorizationSnapshot> =
        when (val result = api.signInWithEmail(email, password)) {
            is ApiResult.Success -> store(result.value)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }

    suspend fun refresh(): ApiResult<AuthorizationSnapshot> {
        val current = _snapshot.value
            ?: return ApiResult.InvalidResponse("No authorization snapshot to refresh")
        return when (val result = api.refresh(current.token)) {
            is ApiResult.Success -> store(result.value)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    suspend fun updateTeam(members: List<TeamMember>): ApiResult<AuthorizationSnapshot> {
        val current = _snapshot.value
            ?: return ApiResult.InvalidResponse("No authorization snapshot")
        return when (val result = api.updateTeam(members, current.token)) {
            is ApiResult.Success -> store(result.value)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    suspend fun verifyPurchase(purchaseToken: String, productId: String): ApiResult<AuthorizationSnapshot> {
        val current = _snapshot.value
            ?: return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
        val result = verifyWithSnapshot(purchaseToken, productId, current.token)
        // 401 on a cached snapshot means the snapshot is stale, not that the purchase was
        // refused: refresh once and retry once with the refreshed snapshot (no recursion).
        if (result is ApiResult.HttpError && result.code == 401) {
            if (refresh() is ApiResult.Success) {
                val refreshed = _snapshot.value ?: return result
                return verifyWithSnapshot(purchaseToken, productId, refreshed.token)
            }
        }
        return result
    }

    private suspend fun verifyWithSnapshot(
        purchaseToken: String,
        productId: String,
        snapshotToken: String
    ): ApiResult<AuthorizationSnapshot> =
        when (val result = api.verifyPurchase(purchaseToken, productId, snapshotToken)) {
            is ApiResult.Success -> store(result.value)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }

    /**
     * Fail-closed gate for role / billing / membership mutations. A cached snapshot is
     * deliberately NOT sufficient: the server must confirm the caller's current authority.
     */
    suspend fun authorizePrivilegedAction(): Boolean {
        if (allowsLocalFallback) return true
        if (!ServerAuthorization.isConfigured) return false
        return refresh() is ApiResult.Success
    }

    fun clear() {
        _snapshot.value = null
        snapshotStore.setSnapshotToken(null)
        // Keep refreshJob alive so auto-refresh can recover on subsequent sign-in.
    }

    /**
     * The server kept rejecting the cached snapshot (repeated 401s): drop it and remember
     * the session was rejected — in memory and persisted across process death — so policy
     * helpers stop trusting local paid flags/roles until a successful sign-in stores a new
     * snapshot ([store] clears the flag).
     */
    internal fun rejectSession() {
        _sessionRejected.value = true
        snapshotStore.setSessionRejected(true)
        _snapshot.value = null
        snapshotStore.setSnapshotToken(null)
        // Keep refreshJob alive so auto-refresh can recover on subsequent sign-in.
    }

    companion object {
        private const val TAG = "AuthorizationRepository"
        private const val AUTO_REFRESH_INTERVAL_MS = 5 * 60 * 1000L

        /**
         * Backoff ceiling: the default server snapshot TTL (15 minutes). A backed-off loop
         * must still refresh within one snapshot lifetime once the server recovers.
         */
        internal const val AUTO_REFRESH_MAX_BACKOFF_MS = 15 * 60 * 1000L

        /** Consecutive 401 responses before the cached snapshot is treated as revoked. */
        internal const val MAX_CONSECUTIVE_UNAUTHORIZED = 3

        /**
         * Auto-refresh loop: every interval it refreshes while a snapshot is cached. It
         * never exits on a failed or 401 refresh — a rejected (expired) snapshot means the
         * session must be re-established, and the loop has to pick up the new snapshot once
         * the user signs in again instead of leaving the app stale for the process lifetime.
         *
         * Backoff rules:
         *  - server/transport failures (5xx, unreachable, malformed answer) double the wait
         *    per consecutive failure up to [maxBackoffMs];
         *  - 401/429 are session/rate answers, not outages: they retry at the base interval
         *    and never escalate the backoff;
         *  - after [maxConsecutiveUnauthorized] consecutive 401s the cached snapshot is no
         *    longer trusted and [onSessionRejected] fires; the loop keeps polling at the base
         *    interval so a later sign-in is picked up;
         *  - a success, a cleared snapshot or a new snapshot generation resets the state, and
         *    a newly stored snapshot wakes the loop out of its backoff immediately.
         */
        internal suspend fun runAutoRefreshLoop(
            intervalMs: Long,
            hasSnapshot: () -> Boolean,
            refresh: suspend () -> ApiResult<AuthorizationSnapshot>,
            maxBackoffMs: Long = AUTO_REFRESH_MAX_BACKOFF_MS,
            snapshotGeneration: StateFlow<Long> = MutableStateFlow(0L),
            maxConsecutiveUnauthorized: Int = MAX_CONSECUTIVE_UNAUTHORIZED,
            onSessionRejected: () -> Unit = {}
        ) {
            var consecutiveFailures = 0
            var consecutiveUnauthorized = 0
            while (currentCoroutineContext().isActive) {
                val generationAtWait = snapshotGeneration.value
                // Wait out the (possibly backed off) interval, or wake early when a new
                // snapshot is stored so a fresh sign-in is not stuck behind old failures.
                withTimeoutOrNull(refreshDelayMs(intervalMs, consecutiveFailures, maxBackoffMs)) {
                    snapshotGeneration.first { it != generationAtWait }
                }
                if (snapshotGeneration.value != generationAtWait) {
                    consecutiveFailures = 0
                    consecutiveUnauthorized = 0
                }
                if (!hasSnapshot()) {
                    consecutiveFailures = 0
                    consecutiveUnauthorized = 0
                    continue
                }
                when (val result = refresh()) {
                    is ApiResult.Success -> {
                        consecutiveFailures = 0
                        consecutiveUnauthorized = 0
                    }
                    is ApiResult.HttpError -> when (result.code) {
                        401 -> {
                            consecutiveFailures = 0
                            consecutiveUnauthorized++
                            if (consecutiveUnauthorized >= maxConsecutiveUnauthorized) {
                                consecutiveUnauthorized = 0
                                onSessionRejected()
                            }
                        }
                        429 -> {
                            // Rate limited: answer comes on a later attempt, base interval.
                            consecutiveFailures = 0
                            consecutiveUnauthorized = 0
                        }
                        else -> {
                            consecutiveUnauthorized = 0
                            consecutiveFailures++
                        }
                    }
                    is ApiResult.NetworkError, is ApiResult.InvalidResponse -> {
                        consecutiveUnauthorized = 0
                        consecutiveFailures++
                    }
                }
            }
        }

        /** Interval for the next refresh: plain interval, doubling per consecutive failure, capped. */
        internal fun refreshDelayMs(intervalMs: Long, consecutiveFailures: Int, maxBackoffMs: Long): Long {
            var delayMs = intervalMs.coerceAtMost(maxBackoffMs)
            var remaining = consecutiveFailures.coerceAtLeast(0)
            while (remaining > 0 && delayMs < maxBackoffMs) {
                delayMs = (delayMs * 2).coerceAtMost(maxBackoffMs)
                remaining--
            }
            return delayMs
        }
    }

    private suspend fun store(token: String): ApiResult<AuthorizationSnapshot> {
        val parsed = AuthorizationSnapshot.parseAndVerify(token, publicKeySpkiBase64)
            ?: return ApiResult.InvalidResponse("Server returned an invalid signed snapshot")
        // Persisting touches Keystore-backed storage and the hook may reach Play/billing, so
        // both run off the caller's dispatcher (callers include model scopes on Main).
        withContext(persistenceDispatcher) {
            snapshotStore.setSnapshotToken(token)
            _snapshot.value = parsed
            // A newly issued snapshot clears any session rejection and resets the auto-refresh
            // backoff and wakes a backed-off loop.
            _sessionRejected.value = false
            snapshotStore.setSessionRejected(false)
            snapshotGeneration.update { it + 1 }
            onSnapshotStored?.let { hook ->
                try {
                    hook()
                } catch (e: Exception) {
                    Log.w(TAG, "onSnapshotStored hook failed", e)
                }
            }
        }
        return ApiResult.Success(parsed)
    }
}
