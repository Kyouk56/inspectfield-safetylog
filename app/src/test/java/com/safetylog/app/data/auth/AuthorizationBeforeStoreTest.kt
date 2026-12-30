package com.safetylog.app.data.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * beforeStore callback ordering: the previous account's state reset runs after successful
 * server validation and BEFORE the snapshot is stored / onSnapshotStored hook fires, so the
 * old account's armed Play work is cleared before queryPurchases; failures never invoke it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationBeforeStoreTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun signedToken(email: String, iat: Long): String {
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

    private class ScriptedTransport(
        private val responder: (path: String) -> TransportResponse
    ) : AuthorizationTransport {
        override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
            responder(path)
    }

    private class FakeSnapshotStore : AuthorizationSnapshotStore {
        var token: String? = null
        var rejected: Boolean = false
        override fun getSnapshotToken(): String? = token
        override fun setSnapshotToken(token: String?) { this.token = token }
        override fun getSessionRejected(): Boolean = rejected
        override fun setSessionRejected(rejected: Boolean) { this.rejected = rejected }
    }

    private fun repository(transport: AuthorizationTransport, store: FakeSnapshotStore, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(scheduler)
        )

    @Test
    fun resetRunsBeforeStoreHookOnSuccessfulExchangeAndEmailSignIn() = runTest {
        val token = signedToken("new@example.com", 1_800_000_000L)
        val events = mutableListOf<String>()
        // Simulates the previous account's armed Play work (missingSnapshotTokens etc.).
        val previousAccountWorkArmed = AtomicBoolean(true)
        var hookSawArmedWork = true

        for (path in listOf("/v1/auth/exchange", "/v1/auth/email")) {
            events.clear()
            previousAccountWorkArmed.set(true)
            hookSawArmedWork = true
            val transport = ScriptedTransport { p ->
                if (p == path) TransportResponse(200, "{\"snapshot\":\"$token\"}")
                else TransportResponse(404, "{}")
            }
            val store = FakeSnapshotStore()
            val repo = repository(transport, store, testScheduler)
            repo.onSnapshotStored = {
                events += "onSnapshotStored"
                hookSawArmedWork = previousAccountWorkArmed.get()
            }
            val result = if (path == "/v1/auth/exchange") {
                repo.exchange("id-token", "nonce-1", beforeStore = {
                    events += "beforeStore"
                    previousAccountWorkArmed.set(false)
                })
            } else {
                repo.signInWithEmail("new@example.com", "pw-123", beforeStore = {
                    events += "beforeStore"
                    previousAccountWorkArmed.set(false)
                })
            }
            assertTrue(result is ApiResult.Success)
            assertEquals(listOf("beforeStore", "onSnapshotStored"), events)
            assertFalse("previous account's armed Play work must be cleared before the hook runs", hookSawArmedWork)
            assertNotNull(repo.snapshot.value)
            assertEquals(token, store.token)
        }
    }

    @Test
    fun failedExchangeOrEmailSignInNeverInvokesBeforeStoreOrHook() = runTest {
        val beforeStoreCalls = mutableListOf<String>()
        val hookCalls = mutableListOf<String>()
        val transport = ScriptedTransport { path ->
            when (path) {
                "/v1/auth/exchange" -> TransportResponse(401, "{\"error\":\"unauthorized\"}")
                "/v1/auth/email" -> TransportResponse(401, "{\"error\":\"invalid credentials\"}")
                else -> TransportResponse(404, "{}")
            }
        }
        val store = FakeSnapshotStore()
        val repo = repository(transport, store, testScheduler)
        repo.onSnapshotStored = { hookCalls += "hook" }

        val exchangeResult = repo.exchange("bad", "nonce", beforeStore = { beforeStoreCalls += "exchange" })
        val emailResult = repo.signInWithEmail("x@example.com", "wrong", beforeStore = { beforeStoreCalls += "email" })
        assertTrue(exchangeResult is ApiResult.HttpError)
        assertTrue(emailResult is ApiResult.HttpError)
        assertEquals(emptyList<String>(), beforeStoreCalls)
        assertEquals(emptyList<String>(), hookCalls)
        assertNull(repo.snapshot.value)
        assertNull(store.token)
    }
}
