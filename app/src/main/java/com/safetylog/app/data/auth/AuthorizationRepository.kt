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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * mutations are gated by [AuthorizationPolicy.privilegedActionAllowed] (unexpired signed
 * snapshot plus connectivity, fail-closed offline), not by this repository.
 */
class AuthorizationRepository internal constructor(
    private val api: AuthorizationApi,
    private val snapshotStore: AuthorizationSnapshotStore,
    private val publicKeySpkiBase64: String = ServerAuthorization.PUBLIC_KEY_SPKI_BASE64,
    // Persisting a snapshot touches Keystore-backed storage; tests inject a test dispatcher.
    private val persistenceDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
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

    /**
     * Session epoch: incremented on [clear] / [rejectSession] so an in-flight refresh or
     * purchase-verification response captured for the previous account can never store its
     * snapshot (or clear sessionRejected) after sign-out/session rejection. Captured at the
     * start of each server operation and checked inside [store].
     */
    private val sessionEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Local request ordering within a session epoch: every server call captures the next
     * sequence before the request; [store] rejects a response whose sequence is older than the
     * last stored one (covers equal-iat ties where the server snapshot iat has second
     * resolution, so a later-arriving stale refresh cannot overwrite a newer roster/role).
     */
    private val requestSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastStoredRequestSequence = java.util.concurrent.atomic.AtomicLong(0L)

    private fun nextRequestSequence(): Long = requestSequence.incrementAndGet()

    // Sign-in ordering: concurrent sign-ins are ordered by when they STARTED, so a slower
    // older sign-in completing after a newer one cannot clear/overwrite the newer decision.
    private val signInSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastStoredSignInSequence = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Starts a fresh session BEFORE storing a signed-in snapshot: bumps the epoch (so any
     * in-flight refresh/verify/team-update for the previous session fails its epoch check and
     * cannot overwrite this account's snapshot), resets request-sequence ordering, and drops
     * the previous account's in-memory decision so a request starting in the window before
     * the new snapshot is stored cannot read the old account's token at the new epoch.
     */
    private fun beginNewSignInSession(): Long {
        val newEpoch = sessionEpoch.incrementAndGet()
        lastStoredRequestSequence.set(0L)
        _snapshot.value = null
        return newEpoch
    }

    private var refreshJob: Job? = null

    // Serializes snapshot persistence (and the ordering check inside it) and refresh calls
    // so overlapping refresh / verify / auto-refresh responses can never interleave writes.
    private val storeMutex = Mutex()
    private val refreshMutex = Mutex()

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
                // Refresh ahead of the current snapshot's own expiry so a shorter server
                // TTL (SNAPSHOT_TTL_SECONDS can be as low as 60s) never lapses between ticks.
                intervalForSnapshot = { currentRefreshIntervalMs() },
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
        // Restore starts a fresh local session: discard any sequence numbering from before.
        lastStoredRequestSequence.set(0L)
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

    /**
     * Exchanges a verified Google ID token for a signed snapshot. [beforeStore] runs inside
     * the success branch immediately BEFORE the snapshot is stored (and before the
     * onSnapshotStored hook fires); callers use it to reset the previous account's state
     * only after the server validated the sign-in. Never invoked on failure.
     */
    suspend fun exchange(
        idToken: String,
        nonce: String,
        beforeStore: (() -> Unit)? = null
    ): ApiResult<AuthorizationSnapshot> {
        val seq = nextRequestSequence()
        val signInSeq = signInSequence.incrementAndGet()
        return when (val result = api.exchange(idToken, nonce)) {
            is ApiResult.Success -> storeSignInResult(result.value, signInSeq, seq, beforeStore)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    /**
     * Email sign-in equivalent of [exchange]: [beforeStore] runs only on a successful server
     * sign-in, immediately before the snapshot is stored / the hook fires.
     */
    suspend fun signInWithEmail(
        email: String,
        password: String,
        beforeStore: (() -> Unit)? = null
    ): ApiResult<AuthorizationSnapshot> {
        val seq = nextRequestSequence()
        val signInSeq = signInSequence.incrementAndGet()
        return when (val result = api.signInWithEmail(email, password)) {
            is ApiResult.Success -> storeSignInResult(result.value, signInSeq, seq, beforeStore)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    /**
     * Applies a successful server sign-in response AT MOST ONCE and only after the returned
     * token parses/verifies locally. The previous snapshot is cleared, [beforeStore] (prior
     * account state reset) runs, and [lastStoredSignInSequence] advances ONLY for a snapshot
     * that is valid and actually stored: an invalid token or a superseded attempt leaves the
     * previous session (snapshot, persisted token, billing/account state) untouched.
     */
    private suspend fun storeSignInResult(
        token: String,
        signInSeq: Long,
        requestSeq: Long,
        beforeStore: (() -> Unit)?
    ): ApiResult<AuthorizationSnapshot> {
        // Validate BEFORE any destructive step (epoch bump, snapshot clear, beforeStore wipe).
        val parsed = AuthorizationSnapshot.parseAndVerify(token, publicKeySpkiBase64)
            ?: return ApiResult.InvalidResponse("Server returned an invalid signed snapshot")

        if (signInSeq < lastStoredSignInSequence.get()) {
            // A newer sign-in already stored its decision. Never store/reset for this older
            // attempt: if a snapshot exists, delegate to store() (same-account returns current,
            // cross-account drops); if none exists, the newer attempt is still applying, so
            // this older sign-in cannot safely store without its own reset -> reject.
            if (_snapshot.value != null) {
                return store(token, sessionEpoch.get(), requestSeq, preParsed = parsed)
            }
            return ApiResult.InvalidResponse("Sign-in superseded by a newer sign-in attempt")
        }

        // Valid snapshot: start the new session epoch (drops in-flight previous-account
        // responses), wipe previous in-memory snapshot, reset prior account state, then store.
        val newEpoch = beginNewSignInSession()
        beforeStore?.invoke()
        if (sessionEpoch.get() != newEpoch) {
            // A concurrent sign-out / newer session superseded us before the store; do not
            // touch the new session with this sign-in's snapshot.
            return ApiResult.InvalidResponse("Session changed before the snapshot was stored")
        }
        val outcome = store(token, newEpoch, requestSeq, allowAccountReplace = true, preParsed = parsed)
        if (outcome is ApiResult.Success && outcome.value.token == token) {
            // Only advance after THIS sign-in snapshot was actually stored, so concurrent
            // older sign-ins cannot skip their own session reset.
            lastStoredSignInSequence.updateAndGet { current -> maxOf(current, signInSeq) }
        }
        return outcome
    }

    suspend fun refresh(): ApiResult<AuthorizationSnapshot> = refreshMutex.withLock {
        val current = _snapshot.value
            ?: return@withLock ApiResult.InvalidResponse("No authorization snapshot to refresh")
        val epoch = sessionEpoch.get()
        val seq = nextRequestSequence()
        when (val result = api.refresh(current.token)) {
            is ApiResult.Success -> store(result.value, epoch, seq)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    suspend fun updateTeam(members: List<TeamMember>): ApiResult<AuthorizationSnapshot> {
        val current = _snapshot.value
            ?: return ApiResult.InvalidResponse("No authorization snapshot")
        val epoch = sessionEpoch.get()
        val seq = nextRequestSequence()
        return when (val result = api.updateTeam(members, current.token)) {
            is ApiResult.Success -> store(result.value, epoch, seq)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }
    }

    suspend fun verifyPurchase(purchaseToken: String, productId: String): ApiResult<AuthorizationSnapshot> {
        val current = _snapshot.value
            ?: return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
        val epoch = sessionEpoch.get()
        val result = verifyWithSnapshot(purchaseToken, productId, current.token, epoch, nextRequestSequence())
        // Sign-out / account switch / rejection while the request was in flight: discard ANY
        // outcome (including 402/403/429/5xx/Network) so the caller cannot record a verdict
        // (e.g. a rejection) against the wrong/current account.
        if (sessionEpoch.get() != epoch) {
            return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
        }
        // 401 on a cached snapshot means the snapshot is stale, not that the purchase was
        // refused: refresh once and retry once with the refreshed snapshot (no recursion).
        if (result is ApiResult.HttpError && result.code == 401) {
            if (refresh() !is ApiResult.Success) {
                // No usable snapshot could be obtained: report a missing snapshot so the
                // caller keeps the purchase pending (unacknowledged) and re-verifies after
                // the next snapshot, instead of acknowledging against a rejected snapshot.
                return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            }
            if (sessionEpoch.get() != epoch) {
                // Sign-out/rejection happened while refreshing: drop the stale attempt.
                return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            }
            val refreshed = _snapshot.value
                ?: return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            val retried = verifyWithSnapshot(
                purchaseToken,
                productId,
                refreshed.token,
                epoch,
                nextRequestSequence()
            )
            if (sessionEpoch.get() != epoch) {
                return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            }
            // Still unauthorized, or a malformed/unverifiable answer: still no verdict on
            // the purchase and no usable snapshot, so keep it pending the same way.
            if (retried is ApiResult.HttpError && retried.code == 401) {
                return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            }
            if (retried is ApiResult.InvalidResponse) {
                return ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)
            }
            return retried
        }
        return result
    }

    private suspend fun verifyWithSnapshot(
        purchaseToken: String,
        productId: String,
        snapshotToken: String,
        epoch: Long,
        requestSeq: Long
    ): ApiResult<AuthorizationSnapshot> =
        when (val result = api.verifyPurchase(purchaseToken, productId, snapshotToken)) {
            is ApiResult.Success -> store(result.value, epoch, requestSeq)
            is ApiResult.HttpError -> result
            is ApiResult.NetworkError -> result
            is ApiResult.InvalidResponse -> result
        }

    /**
     * Self-service account deletion (DELETE /v1/account). On a confirmed deletion or an
     * active account_deleted tombstone the local signed snapshot is dropped (it can no longer
     * refresh). Other failures leave local state untouched.
     */
    suspend fun deleteAccount(): AccountDeletionOutcome {
        val current = _snapshot.value
            ?: return AccountDeletionOutcome.InvalidResponse("No authorization snapshot")
        val epoch = sessionEpoch.get()
        val outcome = api.deleteAccount(current.token)
        if (sessionEpoch.get() != epoch) {
            // A sign-out / sign-in replaced the session while DELETE was in flight: never
            // clear the NEW session with a stale deletion result.
            Log.w(TAG, "Ignoring stale account-deletion outcome after the session changed")
            return AccountDeletionOutcome.InvalidResponse("Session changed before the account deletion result was applied")
        }
        when (outcome) {
            is AccountDeletionOutcome.Deleted, AccountDeletionOutcome.AlreadyDeleted -> clear()
            is AccountDeletionOutcome.HttpError ->
                if (outcome.errorCode == "account_deleted" || outcome.message == "account_deleted") clear()
            else -> Unit
        }
        return outcome
    }

    fun clear() {
        // Invalidate any in-flight refresh/verify captured for the previous session so it
        // cannot resurrect an old account's snapshot after sign-out/switch.
        sessionEpoch.incrementAndGet()
        lastStoredRequestSequence.set(0L)
        lastStoredSignInSequence.set(0L)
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
        sessionEpoch.incrementAndGet()
        lastStoredRequestSequence.set(0L)
        lastStoredSignInSequence.set(0L)
        _sessionRejected.value = true
        snapshotStore.setSessionRejected(true)
        _snapshot.value = null
        snapshotStore.setSnapshotToken(null)
        // Keep refreshJob alive so auto-refresh can recover on subsequent sign-in.
    }

    /** Base refresh interval for the current snapshot: ahead of its own expiry when short. */
    private fun currentRefreshIntervalMs(): Long =
        autoRefreshIntervalMs(_snapshot.value?.expiresAtEpochSeconds ?: 0L, nowMs())

    companion object {
        private const val TAG = "AuthorizationRepository"
        internal const val AUTO_REFRESH_INTERVAL_MS = 5 * 60 * 1000L

        /** Floor for a computed refresh delay so a nearly-expired snapshot cannot spin. */
        internal const val AUTO_REFRESH_MIN_INTERVAL_MS = 30_000L

        /**
         * Backoff ceiling: the default server snapshot TTL (15 minutes). A backed-off loop
         * must still refresh within one snapshot lifetime once the server recovers.
         */
        internal const val AUTO_REFRESH_MAX_BACKOFF_MS = 15 * 60 * 1000L

        /** Consecutive 401 responses before the cached snapshot is treated as revoked. */
        internal const val MAX_CONSECUTIVE_UNAUTHORIZED = 3

        /**
         * Refresh delay for a snapshot expiring at [expiresAtEpochSeconds]: 75% of its
         * remaining lifetime so the token is renewed before it expires, clamped to
         * [AUTO_REFRESH_MIN_INTERVAL_MS]..[AUTO_REFRESH_INTERVAL_MS]. A missing expiry
         * (0) or a long TTL uses the base interval; an already-expired snapshot uses the
         * floor so the refresh loop polls promptly without spinning.
         */
        internal fun autoRefreshIntervalMs(expiresAtEpochSeconds: Long, nowMs: Long): Long {
            if (expiresAtEpochSeconds <= 0L) return AUTO_REFRESH_INTERVAL_MS
            val remainingMs = expiresAtEpochSeconds * 1000L - nowMs
            if (remainingMs <= 0L) return AUTO_REFRESH_MIN_INTERVAL_MS
            val target = remainingMs - remainingMs / 4
            return target.coerceIn(AUTO_REFRESH_MIN_INTERVAL_MS, AUTO_REFRESH_INTERVAL_MS)
        }

        /**
         * Auto-refresh loop: every interval it refreshes while a snapshot is cached. It
         * never exits on a failed or 401 refresh — a rejected (expired) snapshot means the
         * session must be re-established, and the loop has to pick up the new snapshot once
         * the user signs in again instead of leaving the app stale for the process lifetime.
         *
         * Backoff rules:
         *  - server/transport failures (5xx, unreachable, malformed answer) double the wait
         *    per consecutive failure up to [maxBackoffMs];
         *  - 429 (rate limited) also backs off exponentially instead of retrying at the floor
         *    interval, so an expired snapshot is not polled every 30s during a rate limit;
         *    it never drops the snapshot and never counts as a session rejection;
         *  - 401 is a session answer: it retries at the base interval and never escalates
         *    the backoff; after [maxConsecutiveUnauthorized] consecutive 401s the cached
         *    snapshot is no longer trusted and [onSessionRejected] fires; the loop keeps
         *    polling at the base interval so a later sign-in is picked up;
         *  - a success, a cleared snapshot or a new snapshot generation resets the state, and
         *    a newly stored snapshot wakes the loop out of its backoff immediately;
         *  - [intervalForSnapshot] supplies the base interval for the current snapshot (its
         *    remaining TTL); [intervalMs] is only its default.
         */
        internal suspend fun runAutoRefreshLoop(
            intervalMs: Long,
            hasSnapshot: () -> Boolean,
            refresh: suspend () -> ApiResult<AuthorizationSnapshot>,
            maxBackoffMs: Long = AUTO_REFRESH_MAX_BACKOFF_MS,
            snapshotGeneration: StateFlow<Long> = MutableStateFlow(0L),
            maxConsecutiveUnauthorized: Int = MAX_CONSECUTIVE_UNAUTHORIZED,
            onSessionRejected: () -> Unit = {},
            intervalForSnapshot: () -> Long = { intervalMs }
        ) {
            var consecutiveFailures = 0
            var consecutiveUnauthorized = 0
            while (currentCoroutineContext().isActive) {
                val generationAtWait = snapshotGeneration.value
                // Wait out the (possibly backed off) interval, or wake early when a new
                // snapshot is stored so a fresh sign-in is not stuck behind old failures.
                withTimeoutOrNull(refreshDelayMs(intervalForSnapshot(), consecutiveFailures, maxBackoffMs)) {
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
                            // Rate limited: back off exponentially (capped) like a server
                            // outage while preserving the snapshot; recovery on success or a
                            // new snapshot generation resets the wait.
                            consecutiveUnauthorized = 0
                            consecutiveFailures++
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

    private suspend fun store(
        token: String,
        expectedEpoch: Long,
        requestSeq: Long,
        allowAccountReplace: Boolean = false,
        preParsed: AuthorizationSnapshot? = null
    ): ApiResult<AuthorizationSnapshot> {
        val parsed = preParsed ?: AuthorizationSnapshot.parseAndVerify(token, publicKeySpkiBase64)
            ?: return ApiResult.InvalidResponse("Server returned an invalid signed snapshot")
        var storedNew = false
        var droppedStale = false
        // Persisting touches Keystore-backed storage and the hook may reach Play/billing, so
        // both run off the caller's dispatcher (callers include model scopes on Main).
        // The mutex + request-sequence + iat checks make overlapping refresh/verify/team-update
        // answers unable to replace a newer server decision with an older one (including
        // equal-second iat ties), and the epoch check drops a response whose session was
        // cleared/rejected while the request was in flight.
        val effective: AuthorizationSnapshot? = storeMutex.withLock {
            if (sessionEpoch.get() != expectedEpoch) {
                droppedStale = true
                return@withLock null
            }
            val current = _snapshot.value
            val lastSeq = lastStoredRequestSequence.get()
            val staleSequence = requestSeq > 0L && requestSeq < lastSeq
            val currentIssuedAt = current?.issuedAtEpochSeconds ?: 0L
            val olderIssuedAt = parsed.issuedAtEpochSeconds > 0L &&
                currentIssuedAt > 0L &&
                parsed.issuedAtEpochSeconds < currentIssuedAt
            // Only an explicit sign-in may replace a DIFFERENT account's stored decision. A
            // refresh/verify/updateTeam response carrying another account's snapshot (e.g. an
            // old-token request that captured a new epoch in the sign-in window) is dropped as
            // stale, never stored. Same-account stale/out-of-order responses return the stored
            // decision without overwriting it.
            val differentAccount = current != null &&
                parsed.email.isNotBlank() &&
                current.email.isNotBlank() &&
                !parsed.email.equals(current.email, ignoreCase = true)
            if (current != null && differentAccount && !allowAccountReplace) {
                Log.w(TAG, "Dropping cross-account snapshot response for a non-sign-in operation")
                droppedStale = true
                return@withLock null
            }
            if (current != null && !differentAccount && (staleSequence || olderIssuedAt)) {
                Log.w(TAG, "Ignoring out-of-order snapshot older than the stored decision")
                current
            } else {
                withContext(persistenceDispatcher) {
                    if (sessionEpoch.get() != expectedEpoch) {
                        droppedStale = true
                        null
                    } else {
                        snapshotStore.setSnapshotToken(token)
                        if (sessionEpoch.get() != expectedEpoch) {
                            // Session cleared concurrently with the write: undo it.
                            snapshotStore.setSnapshotToken(null)
                            droppedStale = true
                            null
                        } else {
                            _snapshot.value = parsed
                            // A newly issued snapshot clears any session rejection and resets
                            // the auto-refresh backoff and wakes a backed-off loop.
                            _sessionRejected.value = false
                            snapshotStore.setSessionRejected(false)
                            lastStoredRequestSequence.set(maxOf(lastStoredRequestSequence.get(), requestSeq))
                            snapshotGeneration.update { it + 1 }
                            storedNew = true
                            parsed
                        }
                    }
                }
            }
        }
        if (droppedStale || effective == null) {
            Log.w(TAG, "Dropping snapshot response from a superseded session")
            return ApiResult.InvalidResponse("Session changed before the snapshot was stored")
        }
        if (storedNew) {
            withContext(persistenceDispatcher) {
                onSnapshotStored?.let { hook ->
                    try {
                        hook()
                    } catch (e: Exception) {
                        Log.w(TAG, "onSnapshotStored hook failed", e)
                    }
                }
            }
        }
        return ApiResult.Success(effective)
    }
}
