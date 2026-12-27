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
 * Only an authoritative verdict on this purchase revokes the grant. The server contract is:
 *  - 402 `purchase_not_entitled` (with a `code`) and 403 `purchase_token_replay` are the
 *    per-purchase refusals: this purchase is not entitled, or its token is bound to another
 *    account. Both roll the local grant back.
 *  - 400 is only `bad_request` (malformed or oversized request), never a verdict on the
 *    purchase; 409/422 are never emitted by the worker.
 *  - 503 `verification_unavailable` means the server is misconfigured or Play is
 *    unreachable; it says nothing about the purchase.
 *  - 401: the cached snapshot expired/was rejected; it is not a verdict on the purchase
 *    (AuthorizationRepository refreshes once and retries before this policy runs).
 *  - 429: rate limited; the answer will come on a later attempt.
 *  - Any other status, InvalidResponse (signed-out payer has no snapshot) or
 *    NetworkError (server unreachable) proves nothing about the purchase.
 * When the server is configured the signed snapshot overrides the local tier wherever it
 * is consulted, so a kept grant is not authoritative. No refresh reconciles a purchase
 * verdict: the app re-requests verification with bounded in-process retries after KEEP,
 * and a verification that could not start because no snapshot was cached leaves the
 * purchase pending instead of acknowledging it.
 *
 * Known trade-off (KEEP acknowledges, retries can later reject): an inconclusive verdict
 * acknowledges the purchase so a paying customer is not auto-refunded by Play during a
 * server outage, and then retries with a bounded budget. If such a retry later receives an
 * authoritative 402/403, the local grant is rolled back and the token is recorded as
 * rejected, but the Play purchase was already acknowledged and is therefore NOT refunded
 * automatically — an operator has to refund it in Play Console or the server has to revoke
 * it. The alternative (staying unacknowledged until a verdict) would auto-refund every
 * legitimate payer during any outage, so the acknowledgement-first order is deliberate.
 */
object PurchaseVerificationPolicy {

    /** Message [com.safetylog.app.data.auth.AuthorizationRepository.verifyPurchase] returns without a snapshot. */
    const val NO_SNAPSHOT_MESSAGE = "No authorization snapshot"

    /** HTTP statuses that are an authoritative refusal of the purchase being verified. */
    private val AUTHORITATIVE_REJECTION_CODES = setOf(402, 403)

    /**
     * True when verification never reached the server because no signed snapshot was
     * cached yet (restore not finished, or the payer is signed out). The purchase must
     * stay unacknowledged and pending for a later retry.
     */
    fun isMissingSnapshot(result: ApiResult<*>): Boolean =
        result is ApiResult.InvalidResponse && result.message == NO_SNAPSHOT_MESSAGE

    fun decide(result: ApiResult<*>): PurchaseVerificationAction = when (result) {
        is ApiResult.Success -> PurchaseVerificationAction.VERIFIED
        is ApiResult.HttpError -> if (isAuthoritativeRejection(result.code)) {
            PurchaseVerificationAction.REVERT_LOCAL_GRANT
        } else {
            PurchaseVerificationAction.KEEP_LOCAL_GRANT
        }
        is ApiResult.NetworkError, is ApiResult.InvalidResponse -> PurchaseVerificationAction.KEEP_LOCAL_GRANT
    }

    /** Allow-list, not "any 4xx": 400/409/422, 503/401/429 and unlisted statuses never revert a payer's grant. */
    internal fun isAuthoritativeRejection(code: Int): Boolean =
        code in AUTHORITATIVE_REJECTION_CODES

    /** Log-safe diagnostic; never includes the purchase token or the snapshot. */
    fun reason(result: ApiResult<*>): String = when (result) {
        is ApiResult.Success -> "verified"
        is ApiResult.HttpError -> "HTTP ${result.code}"
        is ApiResult.NetworkError -> "server unreachable: ${result.error.message ?: result.error.javaClass.simpleName}"
        is ApiResult.InvalidResponse -> result.message
    }
}
