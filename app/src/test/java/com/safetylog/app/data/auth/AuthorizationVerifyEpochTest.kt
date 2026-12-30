package com.safetylog.app.data.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import com.safetylog.app.util.PurchaseVerificationPolicy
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
 * A purchase verification that races sign-out / account switch / session rejection must not
 * return any non-success verdict (402/403/429/5xx/Network) that the caller would record as a
 * rejection against the new/current account. All outcomes become the missing-snapshot
 * InvalidResponse so no verdict is recorded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationVerifyEpochTest {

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

    private sealed class Verdict {
        data class Http(val code: Int, val body: String) : Verdict()
        data object Network : Verdict()
    }

    @Test
    fun non401VerificationVerdictsRacingSignOutOrAccountSwitchBecomeMissingSnapshot() = runTest {
        val tokenA = signedToken("a@example.com", 1_800_000_000L)
        val tokenB = signedToken("b@example.com", 1_800_000_010L)
        val verdicts = listOf(
            Verdict.Http(402, "{\"error\":\"purchase_not_entitled\"}"),
            Verdict.Http(403, "{\"error\":\"forbidden\"}"),
            Verdict.Http(429, "{\"error\":\"rate_limited\"}"),
            Verdict.Http(503, "{\"error\":\"verification_unavailable\"}"),
            Verdict.Network
        )
        for ((index, verdict) in verdicts.withIndex()) {
            for (switchMode in listOf("clear", "signIn")) {
                val gate = CompletableDeferred<Unit>()
                val transport = object : AuthorizationTransport {
                    override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                        when (path) {
                            "/v1/purchases/verify" -> {
                                gate.await()
                                when (verdict) {
                                    is Verdict.Http -> TransportResponse(verdict.code, verdict.body)
                                    Verdict.Network -> throw IOException("offline")
                                }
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

                val pending = async { repository.verifyPurchase("tok-$index-$switchMode", "sku-1") }
                runCurrent()

                if (switchMode == "clear") {
                    repository.clear()
                } else {
                    val signIn = repository.exchange("id-token-b", "nonce-b")
                    assertTrue(signIn is ApiResult.Success)
                }
                gate.complete(Unit)
                val result = pending.await()
                assertTrue(
                    "verdict $verdict after $switchMode must be dropped as missing snapshot, was $result",
                    result is ApiResult.InvalidResponse
                )
                assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(result))
                if (switchMode == "clear") {
                    assertNull(repository.snapshot.value)
                } else {
                    assertEquals("B's snapshot must not be replaced by A's verdict", tokenB, repository.snapshot.value?.token)
                    assertEquals("b@example.com", repository.snapshot.value?.email)
                }
            }
        }
    }
}
