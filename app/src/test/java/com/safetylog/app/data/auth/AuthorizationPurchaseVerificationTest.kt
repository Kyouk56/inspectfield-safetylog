package com.safetylog.app.data.auth

import com.safetylog.app.util.PurchaseVerificationAction
import com.safetylog.app.util.PurchaseVerificationPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * Covers purchase-verification 401/refresh handling, snapshot store ordering/single-flight
 * and the expiry-derived auto-refresh cadence.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationPurchaseVerificationTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun signedSnapshotToken(
        iatSeconds: Long = System.currentTimeMillis() / 1000,
        expOffsetSeconds: Long = 900,
        tier: String = "INDIVIDUAL_PRO"
    ): String {
        val claims = JSONObject()
            .put("v", 1)
            .put("sub", "google-123")
            .put("email", "inspector@example.com")
            .put("role", "USER")
            .put("tier", tier)
            .put("effectiveTier", tier)
            .put("paymentStatus", "ACTIVE")
            .put("seats", 1)
            .put("iat", iatSeconds)
            .put("exp", iatSeconds + expOffsetSeconds)
            .toString()
        val input = "${encodeSegment("{\"alg\":\"RS256\",\"typ\":\"JWT\"}")}.${encodeSegment(claims)}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(input.toByteArray(Charsets.US_ASCII))
        }.sign()
        return "$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(signature)}"
    }

    private fun success(token: String) = TransportResponse(200, "{\"snapshot\":\"$token\"}")

    private class ScriptedTransport(
        private val responder: suspend (path: String, bearer: String?) -> TransportResponse
    ) : AuthorizationTransport {
        val paths = mutableListOf<String>()
        val bearers = mutableListOf<String?>()
        override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse {
            paths += path
            bearers += bearer
            return responder(path, bearer)
        }
    }

    private class FakeSnapshotStore(initial: String? = null) : AuthorizationSnapshotStore {
        var token: String? = initial
        var rejected: Boolean = false
        override fun getSnapshotToken(): String? = token
        override fun setSnapshotToken(token: String?) { this.token = token }
        override fun getSessionRejected(): Boolean = rejected
        override fun setSessionRejected(rejected: Boolean) { this.rejected = rejected }
    }

    private fun tokenAt(base: Long, offset: Long = 0L, tier: String = "INDIVIDUAL_PRO"): String =
        signedSnapshotToken(iatSeconds = base + offset, tier = tier)

    // --- A / L: 401 -> refresh behaviour of verifyPurchase ---

    @Test
    fun unauthorizedVerifyWithFailedRefreshReportsMissingSnapshotSoTokenStaysPending() = runTest {
        val iat = 1_800_000_000L
        val expired = tokenAt(iat)
        val transport = ScriptedTransport { path, _ ->
            when (path) {
                "/v1/purchases/verify" -> TransportResponse(401, "{\"error\":\"unauthorized\"}")
                else -> TransportResponse(401, "{\"error\":\"unauthorized\"}")
            }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(expired),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(result is ApiResult.InvalidResponse)
        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(
            "a failed refresh must not acknowledge the purchase (KEEP + missing snapshot)",
            PurchaseVerificationAction.KEEP_LOCAL_GRANT,
            PurchaseVerificationPolicy.decide(result)
        )
        // One verify attempt, one refresh attempt, no second verify.
        assertEquals(listOf("/v1/purchases/verify", "/v1/auth/refresh"), transport.paths)
    }

    @Test
    fun unauthorizedVerifyWithUnavailableRefreshAlsoReportsMissingSnapshot() = runTest {
        val iat = 1_800_000_000L
        val transport = ScriptedTransport { path, _ ->
            when (path) {
                "/v1/purchases/verify" -> TransportResponse(401, "{\"error\":\"unauthorized\"}")
                else -> TransportResponse(503, "{\"error\":\"verification_unavailable\"}")
            }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(tokenAt(iat)),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        assertEquals(2, transport.paths.size)
    }

    @Test
    fun unauthorizedVerifyRefreshesOnceAndRetriesWithTheFreshSnapshot() = runTest {
        val iat = 1_800_000_000L
        val first = tokenAt(iat)
        val refreshed = tokenAt(iat, 10)
        val verified = tokenAt(iat, 20)
        var verifyCalls = 0
        val transport = ScriptedTransport { path, bearer ->
            when (path) {
                "/v1/purchases/verify" -> {
                    verifyCalls++
                    if (verifyCalls == 1) TransportResponse(401, "{\"error\":\"unauthorized\"}")
                    else {
                        assertEquals("the retry must use the refreshed snapshot", refreshed, bearer)
                        success(verified)
                    }
                }
                "/v1/auth/refresh" -> success(refreshed)
                else -> TransportResponse(404, "{}")
            }
        }
        val store = FakeSnapshotStore(first)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(result is ApiResult.Success)
        assertEquals(verified, (result as ApiResult.Success).value.token)
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, repository.snapshot.value?.tier)
        assertEquals(verified, store.token)
        assertEquals(listOf("/v1/purchases/verify", "/v1/auth/refresh", "/v1/purchases/verify"), transport.paths)
        assertEquals(listOf(first, first, refreshed), transport.bearers)
    }

    @Test
    fun retriedVerifyStillUnauthorizedReportsMissingSnapshot() = runTest {
        val iat = 1_800_000_000L
        val first = tokenAt(iat)
        val refreshed = tokenAt(iat, 10)
        val transport = ScriptedTransport { path, _ ->
            when (path) {
                "/v1/purchases/verify" -> TransportResponse(401, "{\"error\":\"unauthorized\"}")
                else -> success(refreshed)
            }
        }
        val store = FakeSnapshotStore(first)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        // The refreshed snapshot itself is kept; only the purchase verification stays pending.
        assertEquals(refreshed, repository.snapshot.value?.token)
        assertEquals(3, transport.paths.size)
    }

    @Test
    fun retriedVerifyWithMalformedAnswerReportsMissingSnapshot() = runTest {
        val iat = 1_800_000_000L
        val first = tokenAt(iat)
        val refreshed = tokenAt(iat, 10)
        var verifyCalls = 0
        val transport = ScriptedTransport { path, _ ->
            when (path) {
                "/v1/purchases/verify" -> {
                    verifyCalls++
                    if (verifyCalls == 1) TransportResponse(401, "{\"error\":\"unauthorized\"}")
                    else TransportResponse(200, "{}")
                }
                else -> success(refreshed)
            }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(first),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(3, transport.paths.size)
    }

    @Test
    fun serviceUnavailableVerifyStaysKeepWithoutRefreshing() = runTest {
        val iat = 1_800_000_000L
        val transport = ScriptedTransport { path, _ ->
            when (path) {
                "/v1/purchases/verify" -> TransportResponse(503, "{\"error\":\"verification_unavailable\"}")
                else -> TransportResponse(200, "{}")
            }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(tokenAt(iat)),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(result is ApiResult.HttpError)
        assertEquals(503, (result as ApiResult.HttpError).code)
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        assertFalse(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(listOf("/v1/purchases/verify"), transport.paths)
    }

    @Test
    fun verifyWithoutAnyCachedSnapshotReportsMissingSnapshot() = runTest {
        val repository = AuthorizationRepository(
            api = AuthorizationApi(ScriptedTransport { _, _ -> TransportResponse(200, "{}") }),
            snapshotStore = FakeSnapshotStore(),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val result = repository.verifyPurchase("tok-1", "sku-1")

        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
    }

    // --- I: server `code` survives into the policy decision ---

    @Test
    fun productMismatch402IsParsedAndKeptWhileRealRefusalsRevert() = runTest {
        val iat = 1_800_000_000L
        var body = "{\"error\":\"purchase_not_entitled\",\"code\":\"product_mismatch\",\"reason\":\"Subscription product mismatch\"}"
        val transport = ScriptedTransport { _, _ -> TransportResponse(402, body) }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(tokenAt(iat)),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val mismatch = repository.verifyPurchase("tok-1", "sku-1")
        assertTrue(mismatch is ApiResult.HttpError)
        assertEquals("product_mismatch", (mismatch as ApiResult.HttpError).errorCode)
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(mismatch))

        body = "{\"error\":\"purchase_not_entitled\",\"code\":\"not_entitled\"}"
        val refusal = repository.verifyPurchase("tok-1", "sku-1")
        assertEquals("not_entitled", (refusal as ApiResult.HttpError).errorCode)
        assertEquals(PurchaseVerificationAction.REVERT_LOCAL_GRANT, PurchaseVerificationPolicy.decide(refusal))
    }

    // --- G: snapshot store ordering / single-flight ---

    @Test
    fun outOfOrderSnapshotOlderThanStoredIsIgnoredAndDoesNotBumpGeneration() = runTest {
        val iat = 1_800_000_000L
        val slowOlder = tokenAt(iat, 10)
        val newer = tokenAt(iat, 20)
        val store = FakeSnapshotStore()
        // The two exchange calls answer with different signed tokens: the slow one was
        // issued earlier (older iat) but arrives after the newer one.
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                if (body != null && body.contains("slow")) {
                    delay(100)
                    success(slowOlder)
                } else {
                    success(newer)
                }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        var hooks = 0
        repository.onSnapshotStored = { hooks++ }
        assertNotEquals(slowOlder, newer)

        val slowJob = backgroundScope.async { repository.exchange("id-token", "slow") }
        val fastJob = backgroundScope.async { repository.exchange("id-token", "fast") }
        runCurrent()
        // The fast (newer iat) response is stored first.
        assertEquals(newer, repository.snapshot.value?.token)
        assertEquals(1, hooks)

        advanceTimeBy(100)
        runCurrent()
        val slowResult = slowJob.await()
        assertTrue(slowResult is ApiResult.Success)
        assertEquals("a stale response returns the snapshot actually stored", newer, (slowResult as ApiResult.Success).value.token)
        assertEquals("an older snapshot must never replace a newer decision", newer, repository.snapshot.value?.token)
        assertEquals(newer, store.token)
        assertEquals("an ignored older snapshot must not bump the generation / fire the hook", 1, hooks)
        fastJob.await()
    }

    @Test
    fun concurrentRefreshesAreSerializedAndKeepTheNewestSnapshot() = runTest {
        val iat = 1_800_000_000L
        val first = tokenAt(iat)
        val second = tokenAt(iat, 10)
        val third = tokenAt(iat, 20)
        val transport = object : AuthorizationTransport {
            var refreshCalls = 0
            val bearers = mutableListOf<String?>()
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse {
                bearers += bearer
                if (path == "/v1/auth/refresh") {
                    refreshCalls++
                    // First refresh answers slowly with the newer token; the queued second
                    // refresh must start from the already-refreshed snapshot, not the old one.
                    return if (refreshCalls == 1) success(second) else success(third)
                }
                return TransportResponse(404, "{}")
            }
        }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(first),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val a = backgroundScope.async { repository.refresh() }
        val b = backgroundScope.async { repository.refresh() }
        runCurrent()

        assertTrue(a.await() is ApiResult.Success)
        assertTrue(b.await() is ApiResult.Success)
        assertEquals(third, repository.snapshot.value?.token)
        assertEquals(listOf(first, second), transport.bearers)
    }

    @Test
    fun newSnapshotStillReplacesAnOlderOneAndFiresTheHook() = runTest {
        val iat = 1_800_000_000L
        val older = tokenAt(iat, 0)
        val newer = tokenAt(iat, 30)
        var next = older
        val transport = ScriptedTransport { _, _ -> success(next) }
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = FakeSnapshotStore(),
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        var hooks = 0
        repository.onSnapshotStored = { hooks++ }

        assertTrue(repository.exchange("id-token", "nonce-1") is ApiResult.Success)
        assertEquals(older, repository.snapshot.value?.token)
        next = newer
        assertTrue(repository.refresh() is ApiResult.Success)
        assertEquals(newer, repository.snapshot.value?.token)
        assertEquals(2, hooks)
    }

    // --- H: auto-refresh cadence derived from the snapshot expiry ---

    @Test
    fun autoRefreshIntervalRefreshesAheadOfTheSnapshotExpiry() {
        val nowMs = 1_800_000_000_000L
        val nowSec = nowMs / 1000L
        assertEquals(
            "a default 15m TTL keeps the 5m base cadence",
            AuthorizationRepository.AUTO_REFRESH_INTERVAL_MS,
            AuthorizationRepository.autoRefreshIntervalMs(nowSec + 900, nowMs)
        )
        assertEquals(
            "a 5m TTL refreshes at 75% (225s)",
            225_000L,
            AuthorizationRepository.autoRefreshIntervalMs(nowSec + 300, nowMs)
        )
        assertEquals(
            "the server's 60s TTL floor refreshes at 45s instead of lapsing at 5m",
            45_000L,
            AuthorizationRepository.autoRefreshIntervalMs(nowSec + 60, nowMs)
        )
        assertEquals(
            "a nearly expired snapshot uses the 30s floor",
            AuthorizationRepository.AUTO_REFRESH_MIN_INTERVAL_MS,
            AuthorizationRepository.autoRefreshIntervalMs(nowSec + 40, nowMs)
        )
        assertEquals(
            "an already expired snapshot uses the floor, not a negative delay",
            AuthorizationRepository.AUTO_REFRESH_MIN_INTERVAL_MS,
            AuthorizationRepository.autoRefreshIntervalMs(nowSec - 30, nowMs)
        )
        assertEquals(
            "a snapshot without an exp claim falls back to the base interval",
            AuthorizationRepository.AUTO_REFRESH_INTERVAL_MS,
            AuthorizationRepository.autoRefreshIntervalMs(0L, nowMs)
        )
    }

    @Test
    fun autoRefreshLoopUsesTheSnapshotDerivedIntervalAndStillBacksOff() = runTest {
        var calls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = AuthorizationRepository.AUTO_REFRESH_INTERVAL_MS,
                hasSnapshot = { true },
                refresh = {
                    calls++
                    ApiResult.HttpError(503, "verification unavailable")
                },
                maxBackoffMs = AuthorizationRepository.AUTO_REFRESH_MAX_BACKOFF_MS,
                intervalForSnapshot = { 45_000L }
            )
        }

        advanceTimeBy(44_999L)
        runCurrent()
        assertEquals("first refresh waits the 45s TTL-derived interval, not 5m", 0, calls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, calls)

        // Failure backoff doubles the derived interval (90s), capped at 15m.
        advanceTimeBy(89_999L)
        runCurrent()
        assertEquals(1, calls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, calls)
        job.cancel()
    }
}
