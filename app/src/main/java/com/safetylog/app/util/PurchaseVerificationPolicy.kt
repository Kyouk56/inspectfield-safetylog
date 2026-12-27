package com.safetylog.app.util

import com.safetylog.app.data.auth.ApiResult

/** What the app does with the locally applied Play grant after a verification attempt. */
enum class PurchaseVerificationAction {
    /** The authorization server confirmed the purchase and issued a snapshot. */
    VERIFIED,

    /** The server explicitly refused the purchase; the local grant must be rolled back. */
    REVERT_LOCAL_GRANT,

    /** Nothing was decided by the server; the Play-backed local grant stays as-is. */
    KEEP_LOCAL_GRANT
}

/**
 * Maps a purchase-verification result onto the local-grant decision.
 *
 * Only an authoritative client rejection revokes the grant: a 4xx status that means the
 * server refused this purchase (400 already-claimed, 402, 403, 409, 422, ...). Transient
 * or non-authoritative answers never cost the payer a purchase Play already acknowledged:
 *  - 401: the cached snapshot expired/was rejected; it is not a verdict on the purchase
 *    (AuthorizationRepository refreshes once and retries before this policy runs).
 *  - 429 and any status outside 4xx (5xx, unexpected): server-side/transient failure.
 *  - InvalidResponse: a signed-out payer has no snapshot to verify with.
 *  - NetworkError: the server proves nothing when unreachable.
 * When the server is configured, the signed snapshot still overrides the local tier
 * wherever it is consulted, so a kept grant is reconciled by the next refresh/verification.
 */
object PurchaseVerificationPolicy {

    fun decide(result: ApiResult<*>): PurchaseVerificationAction = when (result) {
        is ApiResult.Success -> PurchaseVerificationAction.VERIFIED
        is ApiResult.HttpError -> if (isAuthoritativeRejection(result.code)) {
            PurchaseVerificationAction.REVERT_LOCAL_GRANT
        } else {
            PurchaseVerificationAction.KEEP_LOCAL_GRANT
        }
        is ApiResult.NetworkError, is ApiResult.InvalidResponse -> PurchaseVerificationAction.KEEP_LOCAL_GRANT
    }

    /** Client-rejection 4xx only; 401 (stale snapshot) and 429 (rate limit) are not verdicts. */
    internal fun isAuthoritativeRejection(code: Int): Boolean =
        code in 400..499 && code != 401 && code != 429

    /** Log-safe diagnostic; never includes the purchase token or the snapshot. */
    fun reason(result: ApiResult<*>): String = when (result) {
        is ApiResult.Success -> "verified"
        is ApiResult.HttpError -> "HTTP ${result.code}"
        is ApiResult.NetworkError -> "server unreachable: ${result.error.message ?: result.error.javaClass.simpleName}"
        is ApiResult.InvalidResponse -> result.message
    }
}
