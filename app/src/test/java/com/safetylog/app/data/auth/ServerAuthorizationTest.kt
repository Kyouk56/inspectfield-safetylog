package com.safetylog.app.data.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class ServerAuthorizationTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun sign(claims: String, key: java.security.PrivateKey = keyPair.private): String {
        val input = "${encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}")}.${encode(claims)}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(key)
            update(input.toByteArray(Charsets.US_ASCII))
        }.sign()
        return "$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(signature)}"
    }

    private fun claims(role: String = "MANAGER", expOffset: Long = 900) = JSONObject()
        .put("v", 1)
        .put("sub", "google-123")
        .put("email", "inspector@example.com")
        .put("role", role)
        .put("tier", "ENTERPRISE")
        .put("effectiveTier", "ENTERPRISE")
        .put("paymentStatus", "ACTIVE")
        .put("seats", 12)
        .put("team", org.json.JSONArray().put(JSONObject()
            .put("id", "member-1")
            .put("email", "tech@example.com")
            .put("role", "USER")
            .put("addedEpochMs", 1700000000123L)
            .put("isActive", true)))
        .put("iat", System.currentTimeMillis() / 1000)
        .put("exp", System.currentTimeMillis() / 1000 + expOffset)
        .toString()

    @Test
    fun signedSnapshotIsVerifiedAndParsed() {
        val snapshot = AuthorizationSnapshot.parseAndVerify(sign(claims()), publicKeyBase64)
        assertNotNull(snapshot)
        assertEquals("inspector@example.com", snapshot!!.email)
        assertEquals(UserRole.MANAGER, snapshot.role)
        assertEquals(SubscriptionTier.ENTERPRISE, snapshot.tier)
        assertEquals(12, snapshot.seats)
        assertEquals(1, snapshot.team.size)
        assertEquals("tech@example.com", snapshot.team.first().email)
        assertEquals(1700000000123L, snapshot.team.first().addedEpochMs)
        assertFalse(snapshot.isExpired)
    }

    @Test
    fun tamperedSnapshotIsRejected() {
        val original = sign(claims(role = "USER"))
        val parts = original.split(".")
        // Replace the payload with one claiming OWNER but keep the original signature.
        val forgedPayload = encode(claims(role = "OWNER"))
        val forged = "${parts[0]}.$forgedPayload.${parts[2]}"
        assertNull(AuthorizationSnapshot.parseAndVerify(forged, publicKeyBase64))
    }

    @Test
    fun wrongPublicKeyAndMalformedTokensAreRejected() {
        val token = sign(claims())
        val otherKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertNull(AuthorizationSnapshot.parseAndVerify(token, Base64.getEncoder().encodeToString(otherKey.public.encoded)))
        assertNull(AuthorizationSnapshot.parseAndVerify("not.a.jwt", publicKeyBase64))
        assertNull(AuthorizationSnapshot.parseAndVerify(token, ""))
    }

    @Test
    fun expiredSnapshotIsFlagged() {
        val snapshot = AuthorizationSnapshot.parseAndVerify(sign(claims(expOffset = -10)), publicKeyBase64)
        assertNotNull(snapshot)
        assertTrue(snapshot!!.isExpired)
    }

    @Test
    fun apiMapsSuccessAndFailures() = runBlocking {
        val token = sign(claims())
        val successTransport = FakeTransport(TransportResponse(200, "{\"snapshot\":\"$token\"}"))
        val api = AuthorizationApi(successTransport)
        val result = api.exchange("google-id-token", "nonce-123")
        assertTrue(result is ApiResult.Success)
        val parsed = AuthorizationSnapshot.parseAndVerify((result as ApiResult.Success).value, publicKeyBase64)
        assertEquals(UserRole.MANAGER, parsed!!.role)
        assertTrue(successTransport.lastBody!!.contains("nonce-123"))

        val denied = AuthorizationApi(FakeTransport(TransportResponse(401, "{\"error\":\"unauthorized\"}")))
        val deniedResult = denied.refresh(token)
        assertTrue(deniedResult is ApiResult.HttpError)
        assertEquals(401, (deniedResult as ApiResult.HttpError).code)

        val malformed = AuthorizationApi(FakeTransport(TransportResponse(200, "{}")))
        assertTrue(malformed.refresh(token) is ApiResult.InvalidResponse)

        val ioErrorApi = AuthorizationApi(object : AuthorizationTransport {
            override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse {
                throw java.io.IOException("Simulated network drop")
            }
        })
        assertTrue(ioErrorApi.exchange("id", "nonce-123") is ApiResult.NetworkError)
        assertTrue(ioErrorApi.refresh(token) is ApiResult.NetworkError)
        assertTrue(ioErrorApi.verifyPurchase("tok", "sku", token) is ApiResult.NetworkError)
    }

    @Test
    fun exchangeRequiresNonBlankNonceAndAlwaysSendsIt() = runBlocking {
        val token = sign(claims())
        val transport = FakeTransport(TransportResponse(200, "{\"snapshot\":\"$token\"}"))
        val api = AuthorizationApi(transport)

        // The server requires the nonce bound into the Google credential.
        val blank = api.exchange("google-id-token", "   ")
        assertTrue(blank is ApiResult.InvalidResponse)
        assertNull("a blank nonce must not be sent to the server", transport.lastBody)

        val ok = api.exchange("google-id-token", "nonce-abc")
        assertTrue(ok is ApiResult.Success)
        val body = JSONObject(transport.lastBody!!)
        assertEquals("nonce-abc", body.getString("nonce"))
        assertEquals("google-id-token", body.getString("idToken"))
    }

    @Test
    fun effectiveAdFreeTrustsCachedSignedSnapshotAndNeverHidesLocalGrant() {
        val free = AuthorizationSnapshot.parseAndVerify(
            sign(JSONObject(claims()).put("tier", "FREE").put("effectiveTier", "FREE").toString()),
            publicKeyBase64
        )!!
        val pro = AuthorizationSnapshot.parseAndVerify(
            sign(JSONObject(claims()).put("tier", "INDIVIDUAL_PRO").put("effectiveTier", "INDIVIDUAL_PRO").toString()),
            publicKeyBase64
        )!!
        val expiredFree = AuthorizationSnapshot.parseAndVerify(
            sign(JSONObject(claims(expOffset = -30)).put("tier", "FREE").put("effectiveTier", "FREE").toString()),
            publicKeyBase64
        )!!
        val expiredPro = AuthorizationSnapshot.parseAndVerify(
            sign(JSONObject(claims(expOffset = -30)).put("tier", "INDIVIDUAL_PRO").put("effectiveTier", "INDIVIDUAL_PRO").toString()),
            publicKeyBase64
        )!!

        // Server configured + signed snapshot: the snapshot can grant ad-free ...
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, pro, localAdFree = false))
        // ... a free snapshot grants nothing and never hides a local paid grant.
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, free, localAdFree = false))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, free, localAdFree = true))
        // Expired-but-in-grace snapshots still grant what the server issued (offline paid users keep it) ...
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, expiredFree, localAdFree = false))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, expiredFree, localAdFree = true))
        assertTrue("an expired paid snapshot still grants ad-free offline", AuthorizationPolicy.resolveEffectiveAdFree(true, expiredPro, localAdFree = false))
        // ... and never hide a local paid grant.
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, expiredPro, localAdFree = true))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, free, localAdFree = true))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, expiredFree, localAdFree = true))
        // No snapshot or no server: local billing flag decides.
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, null, localAdFree = true))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, null, localAdFree = false))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(false, free, localAdFree = true))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(false, free, localAdFree = false))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(false, pro, localAdFree = false))
    }

    @Test
    fun missingOrUnparsablePaymentStatusFailsClosedToCancelled() {
        val withoutStatus = JSONObject(claims()).apply { remove("paymentStatus") }.toString()
        val missing = AuthorizationSnapshot.parseAndVerify(sign(withoutStatus), publicKeyBase64)
        assertNotNull(missing)
        assertEquals(PaymentStatus.CANCELLED, missing!!.paymentStatus)

        val bogusStatus = JSONObject(claims()).put("paymentStatus", "DEFINITELY_ACTIVE").toString()
        val bogus = AuthorizationSnapshot.parseAndVerify(sign(bogusStatus), publicKeyBase64)
        assertNotNull(bogus)
        assertEquals(PaymentStatus.CANCELLED, bogus!!.paymentStatus)
    }

    @Test
    fun entitlementHelpersUseCachedSignedSnapshotEvenWhenExpired() {
        val enterprise = { offset: Long ->
            JSONObject(claims(expOffset = offset))
                .put("tier", "ENTERPRISE")
                .put("effectiveTier", "ENTERPRISE")
                .toString()
        }
        val active = AuthorizationSnapshot.parseAndVerify(sign(enterprise(900)), publicKeyBase64)!!
        val expired = AuthorizationSnapshot.parseAndVerify(sign(enterprise(-30)), publicKeyBase64)!!
        val expiredFree = AuthorizationSnapshot.parseAndVerify(
            sign(
                JSONObject(claims(expOffset = -30))
                    .put("tier", "FREE")
                    .put("effectiveTier", "FREE")
                    .toString()
            ),
            publicKeyBase64
        )!!

        // Server configured + signed snapshot: the snapshot wins over local flags.
        assertTrue(AuthorizationPolicy.isProEntitlement(true, active, localIsPro = false))
        assertTrue(AuthorizationPolicy.allowsSharingEntitlement(true, active, localAllowsSharing = false))

        // An expired snapshot still within the offline grace keeps enforcing what the
        // server issued, so an offline paid user keeps Pro quota and sharing and
        // Dashboard/Inspection agree.
        assertTrue(AuthorizationPolicy.isProEntitlement(true, expired, localIsPro = false))
        assertTrue(AuthorizationPolicy.isProEntitlement(true, expired, localIsPro = true))
        assertTrue(AuthorizationPolicy.allowsSharingEntitlement(true, expired, localAllowsSharing = false))
        assertFalse(
            "a cached free decision still wins over a stale local paid flag",
            AuthorizationPolicy.isProEntitlement(true, expiredFree, localIsPro = true)
        )

        // No snapshot: local flags are the fallback.
        assertTrue(AuthorizationPolicy.isProEntitlement(true, null, localIsPro = true))
        assertFalse(AuthorizationPolicy.isProEntitlement(true, null, localIsPro = false))
        assertTrue(AuthorizationPolicy.allowsSharingEntitlement(true, null, localAllowsSharing = true))

        // Server not configured: local flags only, even when a snapshot is cached.
        assertFalse(AuthorizationPolicy.isProEntitlement(false, active, localIsPro = false))
        assertTrue(AuthorizationPolicy.isProEntitlement(false, active, localIsPro = true))
        assertFalse(AuthorizationPolicy.isProEntitlement(false, null, localIsPro = false))

        // AD_FREE removes ads but is not a Pro tier and grants no sharing.
        val adFree = JSONObject(claims()).put("tier", "AD_FREE").put("effectiveTier", "AD_FREE").toString()
        val adFreeSnapshot = AuthorizationSnapshot.parseAndVerify(sign(adFree), publicKeyBase64)!!
        assertFalse(AuthorizationPolicy.isProEntitlement(true, adFreeSnapshot, localIsPro = true))
        assertFalse(AuthorizationPolicy.allowsSharingEntitlement(true, adFreeSnapshot, localAllowsSharing = true))
    }

    @Test
    fun readOnlyRoleComesFromSignedSnapshotElseLocalUser() {
        val manager = AuthorizationSnapshot.parseAndVerify(sign(claims(role = "MANAGER")), publicKeyBase64)!!
        val expired = AuthorizationSnapshot.parseAndVerify(sign(claims(role = "MANAGER", expOffset = -30)), publicKeyBase64)!!

        assertEquals(UserRole.MANAGER, AuthorizationPolicy.resolveReadOnlyRole(true, manager, UserRole.USER))
        // Cached snapshot still drives read-only role while within the offline grace.
        assertEquals(UserRole.MANAGER, AuthorizationPolicy.resolveReadOnlyRole(true, expired, UserRole.USER))
        // No server: local signed-in role, otherwise USER.
        assertEquals(UserRole.ACCOUNT_ADMIN, AuthorizationPolicy.resolveReadOnlyRole(false, manager, UserRole.ACCOUNT_ADMIN))
        assertEquals(UserRole.USER, AuthorizationPolicy.resolveReadOnlyRole(false, null, null))
    }

    @Test
    fun offlineGraceIsBoundedToTwentyFourHoursAfterSnapshotExpiry() {
        assertEquals(24L * 3600, AuthorizationPolicy.OFFLINE_GRACE_SECONDS)

        val enterprise = JSONObject(claims(expOffset = -30))
            .put("tier", "ENTERPRISE")
            .put("effectiveTier", "ENTERPRISE")
            .toString()
        val expired = AuthorizationSnapshot.parseAndVerify(sign(enterprise), publicKeyBase64)!!
        val graceEnd = expired.expiresAtEpochSeconds + AuthorizationPolicy.OFFLINE_GRACE_SECONDS

        // At the edge of the grace window the expired snapshot is still authoritative.
        assertNotNull(AuthorizationPolicy.cachedAuthoritativeSnapshot(true, expired, nowEpochSeconds = graceEnd))
        assertTrue(AuthorizationPolicy.isProEntitlement(true, expired, localIsPro = false, nowEpochSeconds = graceEnd))
        assertTrue(AuthorizationPolicy.allowsSharingEntitlement(true, expired, localAllowsSharing = false, nowEpochSeconds = graceEnd))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, expired, localAdFree = false, nowEpochSeconds = graceEnd))
        assertEquals(
            UserRole.MANAGER,
            AuthorizationPolicy.resolveReadOnlyRole(true, expired, UserRole.USER, nowEpochSeconds = graceEnd)
        )

        // One second past the grace the snapshot is stale and the local rule decides.
        val beyond = graceEnd + 1
        assertNull(AuthorizationPolicy.cachedAuthoritativeSnapshot(true, expired, nowEpochSeconds = beyond))
        assertFalse(
            "stale snapshot must not grant Pro after the grace",
            AuthorizationPolicy.isProEntitlement(true, expired, localIsPro = false, nowEpochSeconds = beyond)
        )
        assertFalse(
            AuthorizationPolicy.allowsSharingEntitlement(true, expired, localAllowsSharing = false, nowEpochSeconds = beyond)
        )
        assertFalse(
            "stale snapshot must not grant ad-free after the grace",
            AuthorizationPolicy.resolveEffectiveAdFree(true, expired, localAdFree = false, nowEpochSeconds = beyond)
        )
        // Local flags are the fallback again, and OR-local still never hides a paid grant.
        assertTrue(AuthorizationPolicy.isProEntitlement(true, expired, localIsPro = true, nowEpochSeconds = beyond))
        assertTrue(AuthorizationPolicy.allowsSharingEntitlement(true, expired, localAllowsSharing = true, nowEpochSeconds = beyond))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, expired, localAdFree = true, nowEpochSeconds = beyond))
        assertEquals(
            "local role is the fallback past the grace",
            UserRole.ACCOUNT_ADMIN,
            AuthorizationPolicy.resolveReadOnlyRole(true, expired, UserRole.ACCOUNT_ADMIN, nowEpochSeconds = beyond)
        )
        assertEquals(
            "no local role falls back to USER past the grace",
            UserRole.USER,
            AuthorizationPolicy.resolveReadOnlyRole(true, expired, null, nowEpochSeconds = beyond)
        )
    }

    @Test
    fun rejectedSessionTrustsNothingLocalUntilANewSnapshot() {
        val enterprise = AuthorizationSnapshot.parseAndVerify(sign(claims()), publicKeyBase64)!!

        // Sanity: without a rejection the fresh snapshot grants the server decision.
        assertTrue(AuthorizationPolicy.isProEntitlement(true, enterprise, localIsPro = false))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(true, enterprise, localAdFree = false))

        // Rejected session: no Pro/sharing/ad-free and role USER even with local paid flags
        // and a cached manager snapshot.
        assertFalse(AuthorizationPolicy.isProEntitlement(true, enterprise, localIsPro = true, sessionRejected = true))
        assertFalse(AuthorizationPolicy.allowsSharingEntitlement(true, enterprise, localAllowsSharing = true, sessionRejected = true))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, enterprise, localAdFree = true, sessionRejected = true))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, null, localAdFree = true, sessionRejected = true))
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveReadOnlyRole(true, enterprise, UserRole.ACCOUNT_ADMIN, sessionRejected = true)
        )

        // Without a configured server the flag is irrelevant: local-only build behavior.
        assertTrue(AuthorizationPolicy.isProEntitlement(false, enterprise, localIsPro = true, sessionRejected = true))
        assertTrue(AuthorizationPolicy.resolveEffectiveAdFree(false, enterprise, localAdFree = true, sessionRejected = true))
        assertEquals(
            UserRole.MANAGER,
            AuthorizationPolicy.resolveReadOnlyRole(false, enterprise, UserRole.MANAGER, sessionRejected = true)
        )
    }

    @Test
    fun dashboardSnapshotFieldsHonourTheSameOfflineGraceAsTheHelpers() {
        // Enterprise/manager snapshot expired 30s ago: inside the 24h grace it decides the
        // dashboard; one second past exp+24h every field falls back to the local state.
        val enterprise = AuthorizationSnapshot.parseAndVerify(sign(claims(expOffset = -30)), publicKeyBase64)!!
        val localTeam = listOf(
            TeamMember(
                id = "local-1",
                email = "local@example.com",
                name = "Local Inspector",
                role = UserRole.USER,
                addedEpochMs = 1L,
                isActive = true
            )
        )
        val graceEnd = enterprise.expiresAtEpochSeconds + AuthorizationPolicy.OFFLINE_GRACE_SECONDS

        val inGrace = AuthorizationPolicy.dashboardSnapshotFields(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = false,
            localTier = SubscriptionTier.FREE,
            localEffectiveTier = SubscriptionTier.FREE,
            localPaymentStatus = PaymentStatus.CANCELLED,
            localTeam = localTeam,
            localSeats = 2,
            nowEpochSeconds = graceEnd
        )
        assertTrue(inGrace.authoritative)
        assertEquals(SubscriptionTier.ENTERPRISE, inGrace.tier)
        assertEquals(SubscriptionTier.ENTERPRISE, inGrace.effectiveTier)
        assertEquals(PaymentStatus.ACTIVE, inGrace.paymentStatus)
        assertEquals(12, inGrace.seats)
        assertEquals(enterprise.team, inGrace.team)

        // exp + 24h + 1s: the snapshot is stale, so no dashboard field may come from it.
        val beyond = graceEnd + 1
        val past = AuthorizationPolicy.dashboardSnapshotFields(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = false,
            localTier = SubscriptionTier.FREE,
            localEffectiveTier = SubscriptionTier.FREE,
            localPaymentStatus = PaymentStatus.CANCELLED,
            localTeam = localTeam,
            localSeats = 2,
            nowEpochSeconds = beyond
        )
        assertFalse("past the grace the snapshot must not be authoritative", past.authoritative)
        assertEquals(SubscriptionTier.FREE, past.tier)
        assertEquals(SubscriptionTier.FREE, past.effectiveTier)
        assertEquals(PaymentStatus.CANCELLED, past.paymentStatus)
        assertEquals(localTeam, past.team)
        assertEquals(2, past.seats)

        // The quota/ad-free/role helpers agree at the same instant (Dashboard and
        // Inspection cannot disagree about a stale snapshot).
        assertFalse(AuthorizationPolicy.isProEntitlement(true, enterprise, localIsPro = false, nowEpochSeconds = beyond))
        assertFalse(AuthorizationPolicy.allowsSharingEntitlement(true, enterprise, localAllowsSharing = false, nowEpochSeconds = beyond))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, enterprise, localAdFree = false, nowEpochSeconds = beyond))
        assertEquals(
            UserRole.USER,
            AuthorizationPolicy.resolveReadOnlyRole(true, enterprise, localRole = null, nowEpochSeconds = beyond)
        )

        // A rejected session trusts nothing from the snapshot either, and the helpers grant
        // nothing from the local flags.
        val rejected = AuthorizationPolicy.dashboardSnapshotFields(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = true,
            localTier = SubscriptionTier.INDIVIDUAL_PRO,
            localEffectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
            localPaymentStatus = PaymentStatus.ACTIVE,
            localTeam = localTeam,
            localSeats = 2
        )
        assertFalse(rejected.authoritative)
        assertEquals("rejected session display must match enforcement: FREE tier", SubscriptionTier.FREE, rejected.tier)
        assertEquals(SubscriptionTier.FREE, rejected.effectiveTier)
        assertEquals(PaymentStatus.CANCELLED, rejected.paymentStatus)
        assertEquals(localTeam, rejected.team)
        assertEquals(2, rejected.seats)
        assertFalse(AuthorizationPolicy.isProEntitlement(true, enterprise, localIsPro = true, sessionRejected = true))
        assertFalse(AuthorizationPolicy.resolveEffectiveAdFree(true, enterprise, localAdFree = true, sessionRejected = true))

        // Without a configured server the local state always decides.
        val localOnly = AuthorizationPolicy.dashboardSnapshotFields(
            serverConfigured = false,
            snapshot = enterprise,
            sessionRejected = false,
            localTier = SubscriptionTier.AD_FREE,
            localEffectiveTier = SubscriptionTier.AD_FREE,
            localPaymentStatus = PaymentStatus.ACTIVE,
            localTeam = localTeam,
            localSeats = 2,
            nowEpochSeconds = graceEnd
        )
        assertFalse(localOnly.authoritative)
        assertEquals(SubscriptionTier.AD_FREE, localOnly.effectiveTier)
        assertEquals(localTeam, localOnly.team)
    }

    @Test
    fun paywallTierStatusMatchesDashboardSnapshotRule() {
        val enterprise = AuthorizationSnapshot.parseAndVerify(sign(claims(expOffset = -30)), publicKeyBase64)!!
        val graceEnd = enterprise.expiresAtEpochSeconds + AuthorizationPolicy.OFFLINE_GRACE_SECONDS

        // Inside the grace the signed Enterprise/ACTIVE snapshot overrides local FREE/CANCELLED.
        val inGrace = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = false,
            localTier = SubscriptionTier.FREE,
            localEffectiveTier = SubscriptionTier.FREE,
            localPaymentStatus = PaymentStatus.CANCELLED,
            nowEpochSeconds = graceEnd
        )
        assertEquals(SubscriptionTier.ENTERPRISE, inGrace.tier)
        assertEquals(SubscriptionTier.ENTERPRISE, inGrace.effectiveTier)
        assertEquals(PaymentStatus.ACTIVE, inGrace.paymentStatus)

        // Past the grace the local tier/payment status decide again.
        val past = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = false,
            localTier = SubscriptionTier.AD_FREE,
            localEffectiveTier = SubscriptionTier.AD_FREE,
            localPaymentStatus = PaymentStatus.GRACE_PERIOD,
            nowEpochSeconds = graceEnd + 1
        )
        assertEquals(SubscriptionTier.AD_FREE, past.tier)
        assertEquals(SubscriptionTier.AD_FREE, past.effectiveTier)
        assertEquals(PaymentStatus.GRACE_PERIOD, past.paymentStatus)

        // A rejected session locks paywalls to FREE / CANCELLED.
        val rejected = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = true,
            snapshot = enterprise,
            sessionRejected = true,
            localTier = SubscriptionTier.INDIVIDUAL_PRO,
            localEffectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
            localPaymentStatus = PaymentStatus.ACTIVE
        )
        assertEquals(SubscriptionTier.FREE, rejected.tier)
        assertEquals(SubscriptionTier.FREE, rejected.effectiveTier)
        assertEquals(PaymentStatus.CANCELLED, rejected.paymentStatus)

        // Without a configured server the local billing flow always decides.
        val localOnly = AuthorizationPolicy.paywallTierStatus(
            serverConfigured = false,
            snapshot = enterprise,
            sessionRejected = true,
            localTier = SubscriptionTier.INDIVIDUAL_PRO,
            localEffectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
            localPaymentStatus = PaymentStatus.ACTIVE,
            nowEpochSeconds = graceEnd
        )
        assertEquals(SubscriptionTier.INDIVIDUAL_PRO, localOnly.tier)
        assertEquals(PaymentStatus.ACTIVE, localOnly.paymentStatus)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun graceTickFlowEmitsImmediatelyThenOnIntervalAndStopsWhenCancelled() = runTest {
        var now = 1_000L
        val ticks = mutableListOf<Long>()
        val job = backgroundScope.launch {
            AuthorizationPolicy.graceTickFlow(intervalMs = 60_000L, nowEpochSeconds = { now })
                .collect { ticks += it }
        }
        runCurrent()
        assertEquals("first tick is immediate so the caller starts with the current time", listOf(1_000L), ticks)

        now = 61_000L
        advanceTimeBy(59_999L)
        runCurrent()
        assertEquals("no tick before the interval elapses", listOf(1_000L), ticks)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(1_000L, 61_000L), ticks)

        now = 121_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(1_000L, 61_000L, 121_000L), ticks)

        job.cancel()
        now = 181_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals("a cancelled ticker stops emitting", listOf(1_000L, 61_000L, 121_000L), ticks)
        assertEquals(60_000L, AuthorizationPolicy.GRACE_TICK_INTERVAL_MS)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun graceTickFlowWhenActiveOnlyTicksWhileASnapshotExists() = runTest {
        val snapshot = MutableStateFlow<Any?>(null)
        var now = 1_000L
        val ticks = mutableListOf<Long>()
        val job = backgroundScope.launch {
            AuthorizationPolicy.graceTickFlowWhenActive(
                snapshotFlow = snapshot,
                intervalMs = 60_000L,
                nowEpochSeconds = { now }
            ).collect { ticks += it }
        }
        runCurrent()
        assertEquals("null snapshot emits once so the caller starts with the current time", listOf(1_000L), ticks)

        // With no snapshot there is no grace to expire: no further ticks.
        now = 61_000L
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals(listOf(1_000L), ticks)

        // Once a snapshot exists the flow ticks every interval.
        snapshot.value = "signed"
        runCurrent()
        assertEquals(listOf(1_000L, 61_000L), ticks)
        now = 121_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(1_000L, 61_000L, 121_000L), ticks)

        // A snapshot disappearing stops the ticking again after one emission.
        snapshot.value = null
        runCurrent()
        assertEquals(listOf(1_000L, 61_000L, 121_000L, 121_000L), ticks)
        now = 181_000L
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals("no ticks while the snapshot stays null", 4, ticks.size)

        job.cancel()
    }

    @Test
    fun nonHttpsTransportConfigYieldsInvalidResponseInsteadOfThrowing() = runBlocking {
        val insecure = HttpAuthorizationTransport("http://evil.example.com")
        assertFalse(insecure.isSecureBaseUrl)
        val result = AuthorizationApi(insecure).refresh("token")
        assertTrue(result is ApiResult.InvalidResponse)

        assertTrue(HttpAuthorizationTransport("https://auth.example.com").isSecureBaseUrl)
        assertTrue(HttpAuthorizationTransport("http://localhost:8787").isSecureBaseUrl)
        assertTrue(HttpAuthorizationTransport("http://127.0.0.1:8787").isSecureBaseUrl)
        assertFalse(HttpAuthorizationTransport("").isSecureBaseUrl)
        assertFalse(HttpAuthorizationTransport("http://localhost.evil.com").isSecureBaseUrl)
        assertFalse(HttpAuthorizationTransport("http://10.0.0.8:8787").isSecureBaseUrl)
    }

    @Test
    fun failClosedPolicyRequiresConfigSnapshotAndConnectivity() {
        assertTrue(AuthorizationPolicy.privilegedActionAllowed(false, false, true, false, true))
        assertFalse(AuthorizationPolicy.privilegedActionAllowed(false, false, true, false, false))
        assertFalse(AuthorizationPolicy.privilegedActionAllowed(true, false, true, false, false))
        assertFalse(AuthorizationPolicy.privilegedActionAllowed(true, true, true, false, false))
        assertFalse(AuthorizationPolicy.privilegedActionAllowed(true, true, false, false, false))
        assertTrue(AuthorizationPolicy.privilegedActionAllowed(true, true, false, true, false))
    }

    private class FakeTransport(private val response: TransportResponse) : AuthorizationTransport {
        var lastBody: String? = null
        var lastBearer: String? = null
        override suspend fun request(method: String, path: String, body: String?, bearer: String?): TransportResponse {
            lastBody = body
            lastBearer = bearer
            return response
        }
    }
}
