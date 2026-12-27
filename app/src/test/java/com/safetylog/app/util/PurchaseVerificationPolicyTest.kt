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
    fun non4xxStatusCodesAreNeverAuthoritative() {
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(300))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(399))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(199))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(0))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(400))
        assertTrue(PurchaseVerificationPolicy.isAuthoritativeRejection(499))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(401))
        assertFalse(PurchaseVerificationPolicy.isAuthoritativeRejection(429))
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
