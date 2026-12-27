package com.safetylog.app.util

import com.safetylog.app.data.auth.ApiResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PurchaseVerificationPolicyTest {

    @Test
    fun verifiedPurchaseIsConfirmed() {
        assertEquals(
            PurchaseVerificationAction.VERIFIED,
            PurchaseVerificationPolicy.decide(ApiResult.Success("signed.snapshot.value"))
        )
    }

    @Test
    fun explicitServerRejectionRevertsLocalGrant() {
        // Authoritative client rejections: 400 already-claimed, 402, 403, 409 and other
        // 4xx refusals such as 422.
        for (code in listOf(400, 402, 403, 409, 422)) {
            assertEquals(
                "HTTP $code must revert the local grant",
                PurchaseVerificationAction.REVERT_LOCAL_GRANT,
                PurchaseVerificationPolicy.decide(ApiResult.HttpError(code, "rejected"))
            )
        }
    }

    @Test
    fun transientOrNonAuthoritativeHttpStatusKeepsLocalGrant() {
        // 401 = stale cached snapshot (refresh/retry runs first), 429 = rate limited,
        // 5xx = server-side failure. None of these is a verdict on the purchase.
        for (code in listOf(401, 429, 500, 502, 503, 504)) {
            assertEquals(
                "HTTP $code must keep the local grant",
                PurchaseVerificationAction.KEEP_LOCAL_GRANT,
                PurchaseVerificationPolicy.decide(ApiResult.HttpError(code, "unavailable"))
            )
        }
    }

    @Test
    fun serverMisconfiguration503KeepsLocalGrant() {
        // Server contract: misconfiguration / verification unavailable is 503
        // {"error":"verification_unavailable"}. That is not a verdict on the purchase.
        val result = ApiResult.HttpError(503, "verification_unavailable")
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(503))
    }

    @Test
    fun purchaseNotEntitled402RevertsLocalGrant() {
        // Server contract: 402 {"error":"purchase_not_entitled","code":...} is the
        // per-purchase rejection that must roll the local grant back.
        val result = ApiResult.HttpError(402, "purchase_not_entitled")
        assertEquals(PurchaseVerificationAction.REVERT_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(402))
    }

    @Test
    fun unlistedClientStatusesAreNotAuthoritative() {
        // Only the allow-list reverts; e.g. 404/408/410/413/499 are not purchase verdicts.
        for (code in listOf(404, 408, 410, 413, 499)) {
            assertEquals(
                "HTTP $code must keep the local grant",
                PurchaseVerificationAction.KEEP_LOCAL_GRANT,
                PurchaseVerificationPolicy.decide(ApiResult.HttpError(code, "unexpected"))
            )
        }
    }

    @Test
    fun non4xxStatusCodesAreNeverAuthoritative() {
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(300))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(399))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(199))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(0))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(400))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(402))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(422))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(499))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(401))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(429))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(503))
    }

    @Test
    fun unreachableServerKeepsLocalGrant() {
        assertEquals(
            PurchaseVerificationAction.KEEP_LOCAL_GRANT,
            PurchaseVerificationPolicy.decide(ApiResult.NetworkError(IOException("connect timed out")))
        )
    }

    @Test
    fun signedOutPayerKeepsLocalGrant() {
        // AuthorizationRepository.verifyPurchase answers this when no snapshot is cached.
        assertEquals(
            PurchaseVerificationAction.KEEP_LOCAL_GRANT,
            PurchaseVerificationPolicy.decide(ApiResult.InvalidResponse("No authorization snapshot"))
        )
    }

    @Test
    fun reasonIsLogSafeAndCarriesNoSecrets() {
        val reason = PurchaseVerificationPolicy.reason(ApiResult.HttpError(400, "purchase already claimed"))
        assertTrue(reason.contains("400"))
        assertFalse(reason.contains("signed.snapshot.value"))
        assertEquals("server unreachable: boom", PurchaseVerificationPolicy.reason(ApiResult.NetworkError(IOException("boom"))))
        assertEquals("No authorization snapshot", PurchaseVerificationPolicy.reason(ApiResult.InvalidResponse("No authorization snapshot")))
    }
}
