package com.safetylog.app.data.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * Pass-4 sign-in validation invariants:
 *  - an invalid/unverifiable signed snapshot never clears the previous session or runs the
 *    destructive beforeStore reset;
 *  - a newer sign-in whose store fails never advances the stored sign-in sequence, and an
 *    older sign-in cannot store without its own epoch bump/reset;
 *  - a stale account-deletion result never clears a newer account's session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationSignInValidationTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun token(iat: Long, email: String, role: String, jti: String): String {
        val claims = JSONObject()
            .put("v", 1)
            .put("sub", jti)
            .put("email", email)
            .put("role", role)
            .put("tier", "FREE")
            .put("effectiveTier", "FREE")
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
    fun invalidSignedSnapshotOnSignInPreservesPreviousSessionAndNeverRunsReset() = runTest {
        val iat = 1_800_000_000L
        val tokenA = token(iat, "a@example.com", "MANAGER", "acct-a")
        for (path in listOf("/v1/auth/exchange", "/v1/auth/email")) {
            val transport = object : AuthorizationTransport {
                override suspend fun request(method: String, path2: String, body: String?, bearer: String?): TransportResponse =
                    if (path2 == path) TransportResponse(200, "{\"snapshot\":\"not-a-valid-signed-jwt\"}")
                    else TransportResponse(404, "{}")
            }
            val store = FakeSnapshotStore(tokenA)
            val repository = AuthorizationRepository(
                api = AuthorizationApi(transport),
                snapshotStore = store,
                publicKeySpkiBase64 = publicKey,
                persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            repository.restoreCachedSnapshot()
            var resetCalls = 0
            var hookCalls = 0
            repository.onSnapshotStored = { hookCalls++ }

            val result = if (path == "/v1/auth/exchange") {
                repository.exchange("id-token", "nonce", beforeStore = { resetCalls++ })
            } else {
                repository.signInWithEmail("a@example.com", "pw", beforeStore = { resetCalls++ })
            }

            assertTrue("invalid snapshot must fail sign-in: $result", result is ApiResult.InvalidResponse)
            assertEquals("previous snapshot must remain in memory", tokenA, repository.snapshot.value?.token)
            assertEquals("previous persisted snapshot token must remain", tokenA, store.token)
            assertEquals("previous account state must not be reset for an invalid snapshot", 0, resetCalls)
            assertEquals("snapshot hook must not fire", 0, hookCalls)
            assertEquals("a@example.com", repository.snapshot.value?.email)
        }
    }

    @Test
    fun olderSignInAfterNewerSignInStoreFailureStillRunsItsOwnResetAndStores() = runTest {
        val iat = 1_800_000_000L
        val tokenA = token(iat, "a@example.com", "USER", "acct-a")
        val tokenB = token(iat + 10, "b@example.com", "MANAGER", "acct-b")
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        lateinit var repository: AuthorizationRepository
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when {
                    body?.contains("slow-a") == true -> {
                        gateA.await()
                        TransportResponse(200, "{\"snapshot\":\"$tokenA\"}")
                    }
                    body?.contains("fast-b") == true -> {
                        gateB.await()
                        TransportResponse(200, "{\"snapshot\":\"$tokenB\"}")
                    }
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore()
        repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val resets = mutableListOf<String>()

        // Older sign-in A starts first, blocked in flight.
        val jobA = async {
            repository.exchange("id-token-a", "slow-a", beforeStore = { resets += "A" })
        }
        runCurrent()
        // Newer sign-in B starts second and completes first, but its store fails: its
        // beforeStore clears the session (bumping the epoch), so store drops the response.
        val jobB = async {
            repository.exchange("id-token-b", "fast-b", beforeStore = {
                repository.clear()
            })
        }
        runCurrent()
        gateB.complete(Unit)
        val resultB = jobB.await()
        assertTrue("B's store must fail after the epoch change: $resultB", resultB is ApiResult.InvalidResponse)
        assertNull(repository.snapshot.value)

        // A completes: because B never stored, A must NOT skip its reset; it runs
        // beforeStore and stores its own snapshot with a fresh epoch.
        gateA.complete(Unit)
        val resultA = jobA.await()
        assertTrue(resultA is ApiResult.Success)
        assertEquals("older sign-in must run its own state reset before storing", listOf("A"), resets)
        assertEquals(tokenA, repository.snapshot.value?.token)
        assertEquals(tokenA, store.token)
        assertEquals("a@example.com", repository.snapshot.value?.email)
    }

    @Test
    fun staleDeleteAccountResultNeverClearsNewerSession() = runTest {
        val iat = 1_800_000_000L
        val tokenA = token(iat, "a@example.com", "USER", "acct-a")
        val tokenB = token(iat + 10, "b@example.com", "MANAGER", "acct-b")
        val deleteGate = CompletableDeferred<Unit>()
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/account" -> {
                        deleteGate.await()
                        TransportResponse(200, "{\"ok\":true,\"deleted\":{\"credential\":true,\"role\":true,\"entitlement\":true,\"rosterMember\":false,\"bindings\":1}}")
                    }
                    "/v1/auth/exchange" -> TransportResponse(200, "{\"snapshot\":\"$tokenB\"}")
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore(tokenA)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()

        val pendingDelete = async { repository.deleteAccount() }
        runCurrent()
        // Account switches to B while A's DELETE is still in flight.
        val signIn = repository.exchange("id-token-b", "nonce-b")
        assertTrue(signIn is ApiResult.Success)
        assertEquals(tokenB, repository.snapshot.value?.token)

        deleteGate.complete(Unit)
        val deleteResult = pendingDelete.await()
        assertTrue("stale deletion result must be ignored: $deleteResult", deleteResult is AccountDeletionOutcome.InvalidResponse)
        assertEquals("B's fresh session must not be cleared", tokenB, repository.snapshot.value?.token)
        assertEquals(tokenB, store.token)
    }
}
