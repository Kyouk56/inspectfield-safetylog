package com.safetylog.app.data.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * Local request-sequence ordering within a session epoch: a later-arriving stale response
 * (equal-iat tie, e.g. an old refresh finishing after updateTeam) must not overwrite the
 * newer stored snapshot, while genuinely newer requests still store normally.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationRequestSequenceTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    /** Signed snapshot token with an identical issued-at (second resolution) but distinct jti. */
    private fun token(iat: Long, jti: String): String {
        val claims = JSONObject()
            .put("v", 1)
            .put("sub", "google-123")
            .put("email", "inspector@example.com")
            .put("role", "MANAGER")
            .put("tier", "INDIVIDUAL_PRO")
            .put("effectiveTier", "INDIVIDUAL_PRO")
            .put("paymentStatus", "ACTIVE")
            .put("seats", 3)
            .put("iat", iat)
            .put("exp", iat + 900)
            .put("jti", jti)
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
    fun equalIatStaleRefreshCompletingAfterNewerTeamUpdateIsRejected() = runTest {
        val iat = 1_800_000_000L
        val initial = token(iat, "initial")
        val refreshedStale = token(iat, "stale-refresh")
        val teamUpdate = token(iat, "team-update")
        val teamUpdateNewer = token(iat, "team-update-2")

        val refreshGate = CompletableDeferred<Unit>()
        val teamGate = CompletableDeferred<Unit>()
        var teamCalls = 0
        val transport = object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse =
                when (path) {
                    "/v1/auth/refresh" -> {
                        refreshGate.await()
                        TransportResponse(200, "{\"snapshot\":\"$refreshedStale\"}")
                    }
                    "/v1/admin/team" -> {
                        teamCalls++
                        if (teamCalls == 1) {
                            teamGate.await()
                            TransportResponse(200, "{\"snapshot\":\"$teamUpdate\"}")
                        } else {
                            TransportResponse(200, "{\"snapshot\":\"$teamUpdateNewer\"}")
                        }
                    }
                    else -> TransportResponse(404, "{}")
                }
        }
        val store = FakeSnapshotStore(initial)
        val repository = AuthorizationRepository(
            api = AuthorizationApi(transport),
            snapshotStore = store,
            publicKeySpkiBase64 = publicKey,
            persistenceDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        repository.restoreCachedSnapshot()
        assertEquals(initial, repository.snapshot.value?.token)

        // Refresh starts first (lower request sequence) and blocks in flight.
        val pendingRefresh = async { repository.refresh() }
        runCurrent()
        // Team update starts second (higher request sequence) and also blocks.
        val pendingTeam = async { repository.updateTeam(emptyList()) }
        runCurrent()

        // The NEWER request finishes first and stores its snapshot.
        teamGate.complete(Unit)
        val teamResult = pendingTeam.await()
        assertTrue(teamResult is ApiResult.Success)
        assertEquals(teamUpdate, repository.snapshot.value?.token)
        assertEquals(teamUpdate, store.token)

        // The OLDER refresh finishes later with the same iat: it must be dropped (equal-iat tie).
        refreshGate.complete(Unit)
        val refreshResult = pendingRefresh.await()
        assertTrue(refreshResult is ApiResult.Success)
        assertEquals(
            "stale lower-sequence response must not overwrite the newer stored decision",
            teamUpdate,
            repository.snapshot.value?.token
        )
        assertEquals(teamUpdate, store.token)

        // A genuinely newer request (higher sequence, equal iat) still stores normally.
        val newerResult = repository.updateTeam(emptyList())
        assertTrue(newerResult is ApiResult.Success)
        assertEquals(teamUpdateNewer, repository.snapshot.value?.token)
        assertNotNull(repository.snapshot.value)
    }
}
