package com.safetylog.app.data.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

/**
 * Session-epoch guards: an in-flight refresh/verify captured for a previous session must not
 * store its snapshot or clear sessionRejected after clear()/rejectSession(); a legitimate
 * sign-in after clear() captures the new epoch and stores normally.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationSessionEpochTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun token(iat: Long, email: String = "inspector@example.com"): String {
        val claims = JSONObject()
            .put("v", 1)
            .put("sub", "google-123")
            .put("email", email)
            .put("role", "USER")
            .put("tier", "INDIVIDUAL_PRO")
            .put("effectiveTier", "INDIVIDUAL_PRO")
            .put("paymentStatus", "ACTIVE")
            .put("seats", 1)
            .put("iat", iat)
            .put("exp", iat + 900)
            .toString()
        val input = "${encodeSegment("{\"alg\":\"RS256\",\"typ\":\"JWT\"}")}.${encodeSegment(claims)}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(input.toByteArray(Charsets.US_ASCII))
        }.sign()
        return "$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(signature)}"
    }

    private class FakeSnapshotStore(initial: String? = null) : AuthorizationSnapshotStore {
        var token: String? = initial
        var rejected: Boolean = false
        override fun getSnapshotToken(): String? = token
        override fun setSnapshotToken(token: String?) { this.token = token }
        override fun getSessionRejected(): Boolean = rejected
        override fun setSessionRejected(rejected: Boolean) { this.rejected = rejected }
    }

    @Test
    fun delayedRefreshAfterClearDoesNotResurrectSnapshotAndNewSignInStores() = runTest {
        val oldToken = token(1_800_000_000L)
        val newToken = token(1_800_000_100L)
        val refreshGate = CompletableDeferred<Unit>()
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/auth/refresh" -> {
                        refreshGate.await()
                        TransportResponse(200, "{\"snapshot\":\"$newToken\"}")
                    }
                    "/v1/auth/exchange" -> TransportResponse(200, "{\"snapshot\":\"$oldToken\"}")
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore(oldToken)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()
        assertNotNull(repository.snapshot.value)

        val pendingRefresh = async { repository.refresh() }
        runCurrent()

        // Sign-out / clear while the refresh request is still in flight.
        repository.clear()
        assertNull(repository.snapshot.value)
        assertNull(store.token)

        refreshGate.complete(Unit)
        val result = pendingRefresh.await()
        assertTrue("stale response must be dropped", result is ApiResult.InvalidResponse)
        assertNull("stale refresh must not resurrect the previous account's snapshot", repository.snapshot.value)
        assertNull("persisted token must stay cleared", store.token)
        assertFalse("stale response must not clear sessionRejected", repository.sessionRejected.value)

        // A later legitimate sign-in captures the new epoch and stores normally.
        val exchanged = repository.exchange("google-id-token", "nonce-1")
        assertTrue(exchanged is ApiResult.Success)
        assertNotNull(repository.snapshot.value)
        assertEquals(oldToken, store.token)
    }

    @Test
    fun delayedVerifyDoesNotClearRejectedSessionOrRestoreSnapshot() = runTest {
        val oldToken = token(1_800_000_000L)
        val verifiedToken = token(1_800_000_200L)
        val verifyGate = CompletableDeferred<Unit>()
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/purchases/verify" -> {
                        verifyGate.await()
                        TransportResponse(200, "{\"snapshot\":\"$verifiedToken\"}")
                    }
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore(oldToken)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val pendingVerify = async { repository.verifyPurchase("tok-1", "sku-1") }
        runCurrent()

        // Session rejected while verification was in flight.
        repository.rejectSession()
        assertTrue(repository.sessionRejected.value)
        assertNull(repository.snapshot.value)

        verifyGate.complete(Unit)
        val result = pendingVerify.await()
        assertTrue(result is ApiResult.InvalidResponse)
        assertNull("stale verify must not restore a snapshot after rejection", repository.snapshot.value)
        assertNull(store.token)
        assertTrue("rejected marker must stay set", repository.sessionRejected.value)
        assertTrue(store.rejected)
    }
}
