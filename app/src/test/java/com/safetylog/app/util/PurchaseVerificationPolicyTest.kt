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
        // The only authoritative purchase verdicts the worker emits: 402 purchase_not_entitled
        // and 403 purchase_token_replay.
        for (code in listOf(402, 403)) {
            assertEquals(
                "HTTP $code must revert the local grant",
                PurchaseVerificationAction.REVERT_LOCAL_GRANT,
                PurchaseVerificationPolicy.decide(ApiResult.HttpError(code, "rejected"))
            )
            assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(code))
        }
    }

    @Test
    fun malformedRequestStatusesAreNotPurchaseVerdicts() {
        // Worker contract: 400 is only bad_request (malformed/oversized body), and 409/422
        // are never emitted at all. None of them says anything about the purchase.
        for (code in listOf(400, 409, 422)) {
            assertEquals(
                "HTTP $code must keep the local grant",
                PurchaseVerificationAction.KEEP_LOCAL_GRANT,
                PurchaseVerificationPolicy.decide(ApiResult.HttpError(code, "bad_request"))
            )
            assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(code))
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
    fun productMismatch402KeepsTheLocalGrantAndNeverBlacklists() {
        // Server contract: 402 {error: "purchase_not_entitled", code: "product_mismatch"}
        // is a binding mismatch, not a verdict on a live purchase. It must not revert the
        // grant or record a rejection.
        val result = ApiResult.HttpError(402, "purchase_not_entitled", "product_mismatch")
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(result))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(result))
        // Also tolerate a body where the code is carried in the message.
        val messageOnly = ApiResult.HttpError(402, PurchaseVerificationPolicy.PRODUCT_MISMATCH_CODE)
        assertEquals(PurchaseVerificationAction.KEEP_LOCAL_GRANT, PurchaseVerificationPolicy.decide(messageOnly))
    }

    @Test
    fun other402CodesAnd403StayAuthoritative() {
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(ApiResult.HttpError(402, "purchase_not_entitled", "not_entitled")))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(ApiResult.HttpError(402, "purchase_not_entitled", "not_found")))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(ApiResult.HttpError(402, "purchase_not_entitled", "account_mismatch")))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(ApiResult.HttpError(403, "purchase_token_replay")))
        assertEquals(
            PurchaseVerificationAction.REVERT_LOCAL_GRANT,
            PurchaseVerificationPolicy.decide(ApiResult.HttpError(402, "purchase_not_entitled", "not_entitled"))
        )
        assertEquals(
            PurchaseVerificationAction.REVERT_LOCAL_GRANT,
            PurchaseVerificationPolicy.decide(ApiResult.HttpError(403, "purchase_token_replay"))
        )
    }

    @Test
    fun reasonIncludesTheServerErrorCodeForDiagnostics() {
        val reason = PurchaseVerificationPolicy.reason(ApiResult.HttpError(402, "purchase_not_entitled", "product_mismatch"))
        assertTrue(reason.contains("402"))
        assertTrue(reason.contains("product_mismatch"))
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
        assertFalse("400 is only bad_request, not a purchase verdict", PurchaseVerificationPolicy.isAuthoritativeRejection(400))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(402))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(403))
        assertFalse("409/422 are never emitted by the worker", PurchaseVerificationPolicy.isAuthoritativeRejection(409))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(422))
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
    fun missingSnapshotIsDetectedSeparatelyFromOtherInvalidResponses() {
        // A missing snapshot means verification never reached the server: the caller must
        // leave the purchase pending (no acknowledgement) instead of treating it as a verdict.
        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.InvalidResponse("No authorization snapshot")))
        assertTrue(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.InvalidResponse(PurchaseVerificationPolicy.NO_SNAPSHOT_MESSAGE)))
        assertFalse(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.InvalidResponse("Server returned an invalid signed snapshot")))
        assertFalse(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.HttpError(503, "verification_unavailable")))
        assertFalse(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.NetworkError(IOException("connect timed out"))))
        assertFalse(PurchaseVerificationPolicy.isMissingSnapshot(ApiResult.Success("signed.snapshot.value")))
    }

    @Test
    fun reasonIsLogSafeAndCarriesNoSecrets() {
        val reason = PurchaseVerificationPolicy.reason(ApiResult.HttpError(402, "purchase_not_entitled"))
        assertTrue(reason.contains("402"))
        assertFalse(reason.contains("signed.snapshot.value"))
        assertEquals("server unreachable: boom", PurchaseVerificationPolicy.reason(ApiResult.NetworkError(IOException("boom"))))
        assertEquals("No authorization snapshot", PurchaseVerificationPolicy.reason(ApiResult.InvalidResponse("No authorization snapshot")))
    }
}
