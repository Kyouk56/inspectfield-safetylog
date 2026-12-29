package com.safetylog.app.data.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationAutoRefreshTest {

    private val accepted = AuthorizationSnapshot(
        token = "tok",
        email = "inspector@example.com",
        role = UserRole.USER,
        tier = SubscriptionTier.INDIVIDUAL_PRO,
        effectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
        paymentStatus = PaymentStatus.ACTIVE,
        seats = 1,
        team = emptyList(),
        expiresAtEpochSeconds = 0L
    )

    @Test
    fun unauthorized401KeepsBaseIntervalDropsSnapshotAfterThreeAndLoopSurvives() = runTest {
        // An expired cached snapshot that refresh rejects with 401 must not end the loop:
        // 401 retries at the base interval (never escalates the backoff), and after three
        // consecutive 401s the cached snapshot is no longer trusted. The loop keeps polling
        // so a later sign-in / renewed snapshot is picked up.
        var refreshCalls = 0
        var rejected = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    ApiResult.HttpError(401, "snapshot expired")
                },
                maxBackoffMs = 8_000L,
                onSessionRejected = { rejected++ }
            )
        }

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        assertEquals("one 401 must not drop the cached snapshot", 0, rejected)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("401 keeps the base interval, it never doubles the wait", 2, refreshCalls)
        assertEquals(0, rejected)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(3, refreshCalls)
        assertEquals("the third consecutive 401 drops the cached snapshot", 1, rejected)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("loop must survive 401s and keep polling for a new sign-in", 4, refreshCalls)
        job.cancel()
    }

    @Test
    fun successResetsTheConsecutiveUnauthorizedStreak() = runTest {
        val results: MutableList<ApiResult<AuthorizationSnapshot>> = mutableListOf(
            ApiResult.HttpError(401, "snapshot expired"),
            ApiResult.HttpError(401, "snapshot expired"),
            ApiResult.Success(accepted),
            ApiResult.HttpError(401, "snapshot expired"),
            ApiResult.HttpError(401, "snapshot expired"),
            ApiResult.HttpError(401, "snapshot expired")
        )
        var refreshCalls = 0
        var rejected = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    results.removeAt(0)
                },
                maxBackoffMs = 8_000L,
                onSessionRejected = { rejected++ }
            )
        }

        // Two 401s, then a success: the streak resets instead of matching the threshold.
        repeat(5) {
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertEquals(5, refreshCalls)
        assertEquals("a refresh success breaks the 401 streak", 0, rejected)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(6, refreshCalls)
        assertEquals("three consecutive 401s after the reset drop the snapshot", 1, rejected)
        job.cancel()
    }

    @Test
    fun serverOutageBacksOffExponentiallyAndCaps() = runTest {
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    ApiResult.HttpError(503, "verification unavailable")
                },
                maxBackoffMs = 8_000L
            )
        }

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("first refresh waits one interval", 1, refreshCalls)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("first failure doubles the wait (2s)", 2, refreshCalls)

        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals("second failure doubles again (4s)", 3, refreshCalls)

        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals("backoff is capped at maxBackoffMs, not doubled past it", 3, refreshCalls)

        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals("capped wait is 8s", 4, refreshCalls)
        job.cancel()
    }

    @Test
    fun rateLimited429BacksOffExponentiallyWithoutDroppingTheSnapshot() = runTest {
        var refreshCalls = 0
        var rejected = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    ApiResult.HttpError(429, "rate limited")
                },
                maxBackoffMs = 8_000L,
                onSessionRejected = { rejected++ }
            )
        }

        // First refresh at the base interval, then back off 2s, 4s, 8s (capped) instead of
        // polling at the floor interval during a rate limit.
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals("429 backs off (no retry before 2s)", 1, refreshCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, refreshCalls)
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(3, refreshCalls)
        advanceTimeBy(8_000L)
        runCurrent()
        assertEquals(4, refreshCalls)
        assertEquals("429 is never a session rejection", 0, rejected)
        job.cancel()
    }

    @Test
    fun successResetsBackoffToTheBaseInterval() = runTest {
        val results: MutableList<ApiResult<AuthorizationSnapshot>> = mutableListOf(
            ApiResult.HttpError(503, "verification unavailable"),
            ApiResult.Success(accepted),
            ApiResult.HttpError(503, "verification unavailable"),
            ApiResult.Success(accepted)
        )
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    results.removeAt(0)
                },
                maxBackoffMs = 8_000L
            )
        }

        // t=1000 failure -> next wait 2s
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        // t=3000 success -> next wait resets to 1s
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(2, refreshCalls)
        // t=4000 failure -> next wait 2s again
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(3, refreshCalls)
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(3, refreshCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(4, refreshCalls)
        job.cancel()
    }

    @Test
    fun newSnapshotGenerationResetsBackoffAndWakesTheLoopEarly() = runTest {
        val generation = MutableStateFlow(0L)
        val results: MutableList<ApiResult<AuthorizationSnapshot>> = mutableListOf(
            ApiResult.HttpError(503, "verification unavailable"),
            ApiResult.Success(accepted),
            ApiResult.HttpError(503, "verification unavailable")
        )
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    results.removeAt(0)
                },
                maxBackoffMs = 8_000L,
                snapshotGeneration = generation
            )
        }

        // t=1000 failure -> the loop would now wait 2s (until t=3000).
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)

        // A new signed snapshot is stored (sign-in / verification) while the loop backs off.
        generation.value = 1L
        runCurrent()
        assertEquals("a new snapshot wakes the loop out of its backoff", 2, refreshCalls)

        // The reset backoff means the next refresh waits the base interval again.
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(2, refreshCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, refreshCalls)
        job.cancel()
    }

    @Test
    fun autoRefreshSkipsIntervalsWithoutSnapshot() = runTest {
        var hasSnapshot = false
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { hasSnapshot },
                refresh = {
                    refreshCalls++
                    ApiResult.InvalidResponse("not used")
                }
            )
        }
        advanceTimeBy(3_500L)
        runCurrent()
        assertEquals("no snapshot means no refresh call", 0, refreshCalls)

        hasSnapshot = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        job.cancel()
    }

    @Test
    fun refreshDelayDoublesPerFailureAndCaps() {
        assertEquals(300_000L, AuthorizationRepository.refreshDelayMs(300_000L, 0, 1_800_000L))
        assertEquals(600_000L, AuthorizationRepository.refreshDelayMs(300_000L, 1, 1_800_000L))
        assertEquals(1_200_000L, AuthorizationRepository.refreshDelayMs(300_000L, 2, 1_800_000L))
        assertEquals(1_800_000L, AuthorizationRepository.refreshDelayMs(300_000L, 3, 1_800_000L))
        assertEquals(1_800_000L, AuthorizationRepository.refreshDelayMs(300_000L, 50, 1_800_000L))
        assertEquals("negative failure counts behave like zero", 300_000L, AuthorizationRepository.refreshDelayMs(300_000L, -2, 1_800_000L))
        assertEquals("an interval above the cap is clamped", 500L, AuthorizationRepository.refreshDelayMs(1_000L, 0, 500L))
    }

    @Test
    fun sessionRejectedIsSetByLoopRejectionClearsSnapshotAndResetsOnNewSnapshot() = runTest {
        val token = signedSnapshotToken()
        var transportResponse = TransportResponse(200, "{\"snapshot\":\"$token\"}")
        val transport = ScriptedTransport { transportResponse }
        val store = FakeSnapshotStore()
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = snapshotPublicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        // Sign-in stores the snapshot.
        assertTrue(repository.exchange("google-id-token", "nonce-1") is ApiResult.Success)
        assertNotNull(repository.snapshot.value)
        assertFalse(repository.sessionRejected.value)
        assertEquals(token, store.token)

        // The server starts rejecting the cached snapshot (401).
        transportResponse = TransportResponse(401, "{\"error\":\"unauthorized\"}")
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { repository.snapshot.value != null },
                refresh = { repository.refresh() },
                maxBackoffMs = 8_000L,
                // Same wiring AuthorizationRepository.startAutoRefresh uses.
                onSessionRejected = { repository.rejectSession() }
            )
        }
        repeat(3) {
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertTrue("three consecutive 401s must mark the session rejected", repository.sessionRejected.value)
        assertNull("the rejected snapshot must be dropped from memory", repository.snapshot.value)
        assertNull("the rejected snapshot must be dropped from storage", store.token)

        // A new successful sign-in stores a fresh snapshot and clears the rejected state.
        transportResponse = TransportResponse(200, "{\"snapshot\":\"$token\"}")
        assertTrue(repository.exchange("google-id-token", "nonce-2") is ApiResult.Success)
        assertFalse(repository.sessionRejected.value)
        assertNotNull(repository.snapshot.value)
        assertEquals(token, store.token)
        job.cancel()
    }

    @Test
    fun rejectedSessionWiringClearsSnapshotAndNewSnapshotGenerationWakesLoop() = runTest {
        var snapshotPresent = true
        var sessionRejected = false
        var serverHealthy = false
        val generation = MutableStateFlow(0L)
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { snapshotPresent },
                refresh = {
                    refreshCalls++
                    if (serverHealthy) ApiResult.Success(accepted) else ApiResult.HttpError(401, "snapshot expired")
                },
                maxBackoffMs = 8_000L,
                snapshotGeneration = generation,
                onSessionRejected = {
                    // Mirrors AuthorizationRepository.rejectSession(): clear + mark rejected.
                    snapshotPresent = false
                    sessionRejected = true
                }
            )
        }

        repeat(3) {
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertEquals(3, refreshCalls)
        assertTrue(sessionRejected)
        assertFalse(snapshotPresent)

        // While no snapshot is cached the loop polls but never refreshes.
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(3, refreshCalls)

        // New sign-in: snapshot stored, rejection cleared, generation wakes the backed-off
        // loop immediately instead of waiting out the interval.
        serverHealthy = true
        snapshotPresent = true
        sessionRejected = false
        generation.value = 1L
        runCurrent()
        assertEquals("generation bump must wake the loop right away", 4, refreshCalls)

        // Success resets the streak and backoff: the next refresh runs at the base interval.
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(4, refreshCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(5, refreshCalls)
        job.cancel()
    }

    private val snapshotKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val snapshotPublicKey = Base64.getEncoder().encodeToString(snapshotKeyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun signedSnapshotToken(expOffsetSeconds: Long = 900): String {
        val nowSeconds = System.currentTimeMillis() / 1000
        val claims = JSONObject()
            .put("v", 1)
            .put("sub", "google-123")
            .put("email", "inspector@example.com")
            .put("role", "MANAGER")
            .put("tier", "INDIVIDUAL_PRO")
            .put("effectiveTier", "INDIVIDUAL_PRO")
            .put("paymentStatus", "ACTIVE")
            .put("seats", 1)
            .put("iat", nowSeconds)
            .put("exp", nowSeconds + expOffsetSeconds)
            .toString()
        val input = "${encodeSegment("{\"alg\":\"RS256\",\"typ\":\"JWT\"}")}.${encodeSegment(claims)}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(snapshotKeyPair.private)
            update(input.toByteArray(Charsets.US_ASCII))
        }.sign()
        return "$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(signature)}"
    }

    private class ScriptedTransport(private val responder: () -> TransportResponse) : AuthorizationTransport {
        override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
            responder()
    }

    private class FakeSnapshotStore(initial: String? = null) : AuthorizationSnapshotStore {
        var token: String? = initial
        var rejected: Boolean = false
        override fun getSnapshotToken(): String? = token
        override fun setSnapshotToken(token: String?) {
            this.token = token
        }
        override fun getSessionRejected(): Boolean = rejected
        override fun setSessionRejected(rejected: Boolean) {
            this.rejected = rejected
        }
    }

    @Test
    fun rejectedSessionPersistsAcrossProcessRestartAndClearsOnNewSnapshot() = runTest {
        val token = signedSnapshotToken()
        var transportResponse = TransportResponse(200, "{\"snapshot\":\"$token\"}")
        val transport = ScriptedTransport { transportResponse }
        val store = FakeSnapshotStore()
        val first = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = snapshotPublicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        // Sign-in stores a snapshot, then the server rejects the session (repeated 401s).
        assertTrue(first.exchange("google-id-token", "nonce-1") is ApiResult.Success)
        first.rejectSession()
        assertTrue(first.sessionRejected.value)
        assertNull(store.token)
        assertTrue("the rejection marker must be persisted", store.rejected)

        // Process restart: a fresh repository on the same store has no cached snapshot, but
        // the persisted marker must still make sessionRejected true so local entitlements
        // are not trusted again (no snapshot means the refresh loop can never detect a 401).
        val restarted = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = snapshotPublicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        restarted.restoreCachedSnapshot()
        assertTrue("persisted rejection must survive process death", restarted.sessionRejected.value)
        assertNull(restarted.snapshot.value)

        // A successful sign-in stores a new snapshot and clears the persisted marker.
        transportResponse = TransportResponse(200, "{\"snapshot\":\"$token\"}")
        assertTrue(restarted.exchange("google-id-token", "nonce-2") is ApiResult.Success)
        assertFalse(restarted.sessionRejected.value)
        assertFalse("store success clears the persisted marker", store.rejected)
        assertEquals(token, store.token)
    }

    @Test
    fun validSnapshotRestoredClearsAStaleRejectionMarker() {
        val store = FakeSnapshotStore(initial = signedSnapshotToken())
        store.rejected = true
        val repository = AuthorizationRepository(
            api = AuthorizationApi(ScriptedTransport { TransportResponse(200, "{}") }),
            snapshotStore = store,
            publicKeySpkiBase64 = snapshotPublicKey
        )

        repository.restoreCachedSnapshot()

        assertNotNull("a valid signed snapshot is a server decision", repository.snapshot.value)
        assertFalse(repository.sessionRejected.value)
        assertFalse("the stale marker must not outlive the restored snapshot", store.rejected)
    }

    @Test
    fun storedSnapshotInvokesTheHookAndAFailingHookDoesNotFailStorage() = runTest {
        val token = signedSnapshotToken()
        val transport = ScriptedTransport { TransportResponse(200, "{\"snapshot\":\"$token\"}") }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(),
            publicKeySpkiBase64 = snapshotPublicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        var hookCalls = 0
        repository.onSnapshotStored = { hookCalls++ }

        // A new snapshot from sign-in or refresh notifies the hook (the app decides whether
        // any purchase verification is waiting).
        assertTrue(repository.exchange("google-id-token", "nonce-1") is ApiResult.Success)
        assertEquals(1, hookCalls)
        assertTrue(repository.refresh() is ApiResult.Success)
        assertEquals(2, hookCalls)

        // Restoring the cached snapshot is not a new server decision.
        repository.restoreCachedSnapshot()
        assertEquals(2, hookCalls)

        // A throwing hook is logged and never fails the sign-in.
        repository.onSnapshotStored = { throw IllegalStateException("hook failed") }
        assertTrue(repository.exchange("google-id-token", "nonce-2") is ApiResult.Success)
        assertNotNull(repository.snapshot.value)
        assertFalse(repository.sessionRejected.value)
    }

    @Test
    fun defaultBackoffIsCappedAtTheFifteenMinuteSnapshotTtl() {
        assertEquals(900_000L, AuthorizationRepository.AUTO_REFRESH_MAX_BACKOFF_MS)
        assertEquals(
            "the default cap must not exceed the 15-minute snapshot TTL",
            900_000L,
            AuthorizationRepository.refreshDelayMs(
                300_000L,
                20,
                AuthorizationRepository.AUTO_REFRESH_MAX_BACKOFF_MS
            )
        )
        assertEquals(3, AuthorizationRepository.MAX_CONSECUTIVE_UNAUTHORIZED)
    }
}
