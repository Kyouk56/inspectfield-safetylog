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
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * Regression: a sign-in must start a new session epoch before storing its snapshot so an
 * in-flight auto-refresh for the previous account (started earlier, completing later) cannot
 * overwrite the new account's snapshot or be returned as the sign-in result.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationSignInRaceTest {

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
            .put("tier", if (role == "MANAGER") "ENTERPRISE" else "FREE")
            .put("effectiveTier", if (role == "MANAGER") "ENTERPRISE" else "FREE")
            .put("paymentStatus", "ACTIVE")
            .put("seats", if (role == "MANAGER") 5 else 1)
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
    fun inflightRefreshForPreviousAccountCannotOverwriteGoogleSignIn() = runTest {
        assertRefreshCannotOverwriteSignIn("/v1/auth/exchange") { repo ->
            repo.exchange("google-id-token-b", "nonce-b")
        }
    }

    @Test
    fun inflightRefreshForPreviousAccountCannotOverwriteEmailSignIn() = runTest {
        assertRefreshCannotOverwriteSignIn("/v1/auth/email") { repo ->
            repo.signInWithEmail("b@example.com", "pw-123")
        }
    }

    @Test
    fun signInWindowHasNoStaleSnapshotAndNonSignInCrossAccountResponseIsRejected() = runTest {
        val iat = 1_800_000_000L
        val tokenA = token(iat, "a@example.com", "MANAGER", "acct-a")
        val tokenB = token(iat + 5, "b@example.com", "USER", "acct-b")
        val tokenC = token(iat + 10, "c@example.com", "OWNER", "acct-c")
        var snapshotDuringWindow: AuthorizationSnapshot? = null
        var refreshBearer: String? = null
        lateinit var repository: AuthorizationRepository

        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/auth/exchange" -> TransportResponse(200, "{\"snapshot\":\"$tokenB\"}")
                    "/v1/auth/refresh" -> {
                        refreshBearer = bearer
                        TransportResponse(200, "{\"snapshot\":\"$tokenB\"}")
                    }
                    // Misbehaving server answers a purchase verify with ANOTHER account's snapshot.
                    "/v1/purchases/verify" -> TransportResponse(200, "{\"snapshot\":\"$tokenC\"}")
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore(tokenA)
        repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()
        assertEquals(tokenA, repository.snapshot.value?.token)

        // Between the new sign-in epoch bump and the B snapshot store, A's snapshot is gone:
        // a request starting in that window cannot read A's token at the new epoch.
        val signInResult = repository.exchange("google-id-token-b", "nonce-b", beforeStore = {
            snapshotDuringWindow = repository.snapshot.value
        })
        assertTrue(signInResult is ApiResult.Success)
        assertNull("previous account's snapshot must be cleared in the sign-in window", snapshotDuringWindow)
        assertEquals(tokenB, repository.snapshot.value?.token)
        assertEquals("b@example.com", repository.snapshot.value?.email)

        // A non-sign-in operation must never replace B with another account's snapshot.
        val verifyResult = repository.verifyPurchase("tok-1", "sku-1")
        assertTrue("cross-account non-sign-in response must be rejected", verifyResult is ApiResult.InvalidResponse)
        assertEquals("B's snapshot must remain", tokenB, repository.snapshot.value?.token)
        assertEquals("b@example.com", repository.snapshot.value?.email)
        assertEquals(tokenB, store.token)

        // Subsequent refresh reads B's token, never A's.
        assertTrue(repository.refresh() is ApiResult.Success)
        assertEquals(tokenB, refreshBearer)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.assertRefreshCannotOverwriteSignIn(
        signInPath: String,
        signIn: suspend (AuthorizationRepository) -> ApiResult<AuthorizationSnapshot>
    ) {
        val iat = 1_800_000_000L
        val tokenA = token(iat, "a@example.com", "MANAGER", "acct-a")
        val tokenARefreshed = token(iat + 10, "a@example.com", "MANAGER", "acct-a-refresh")
        // B's snapshot carries an OLDER iat than A's (clock-skew simulation): the new-session
        // reset must clear A so this cannot be rejected as an out-of-order write.
        val tokenB = token(iat - 60, "b@example.com", "USER", "acct-b")
        val refreshGate = CompletableDeferred<Unit>()

        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/auth/refresh" -> {
                        refreshGate.await()
                        TransportResponse(200, "{\"snapshot\":\"$tokenARefreshed\"}")
                    }
                    signInPath -> TransportResponse(200, "{\"snapshot\":\"$tokenB\"}")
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
        assertEquals(tokenA, repository.snapshot.value?.token)

        // Auto-refresh for account A starts first and blocks in flight.
        val pendingRefresh = async { repository.refresh() }
        runCurrent()

        // Account B sign-in completes while A's refresh is still in flight.
        val signInResult = signIn(repository)
        assertTrue(signInResult is ApiResult.Success)
        val bSnapshot = (signInResult as ApiResult.Success).value
        assertEquals("b@example.com", bSnapshot.email)
        assertEquals(UserRole.USER, bSnapshot.role)
        assertEquals(tokenB, bSnapshot.token)
        assertEquals("stored snapshot must be B's", tokenB, repository.snapshot.value?.token)
        assertEquals(tokenB, store.token)

        // A's refresh now completes: its epoch is stale, so it must fail and leave B intact.
        refreshGate.complete(Unit)
        val refreshResult = pendingRefresh.await()
        assertTrue("stale refresh must not return Success with A's snapshot", refreshResult is ApiResult.InvalidResponse)
        assertEquals("B's snapshot must remain authoritative", tokenB, repository.snapshot.value?.token)
        assertEquals(tokenB, store.token)

        // B's identity matches B's snapshot (not A's MANAGER/ENTERPRISE authority).
        assertEquals(UserRole.USER, repository.snapshot.value?.role)
        assertNull(repository.snapshot.value?.team?.find { it.email == "a@example.com" })
    }
}
