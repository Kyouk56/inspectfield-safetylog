package com.safetylog.app.ui.settings

import com.safetylog.app.data.AccountDeletionAndClearResult
import com.safetylog.app.data.ClearLocalDataResult
import com.safetylog.app.data.auth.AccountDeletionOutcome

/** Pure account/data deletion copy + outcome mapping so the Settings UI is unit-testable. */
object AccountDataPolicy {

    data class AccountDeletionResult(
        /** True only when server confirmation was reached and local data was erased. */
        val success: Boolean,
        val message: String
    )

    const val CLEAR_LOCAL_CONFIRM_TITLE = "Clear Local Data?"
    const val CLEAR_LOCAL_CONFIRM_BODY =
        "This permanently erases local equipment, inspections, defect photos, digital signatures, " +
            "your inspector profile, and cached credentials/team data on this device only. " +
            "Your account and server-side data are not affected. This cannot be undone."

    const val DELETE_ACCOUNT_CONFIRM_TITLE = "Delete Account & Data?"
    const val DELETE_ACCOUNT_CONFIRM_BODY =
        "This permanently deletes your account from the account service — credential, role, " +
            "entitlements, team roster membership and purchase-token bindings — and erases all " +
            "local equipment, inspections, photos, signatures, profile and cached credentials on " +
            "this device. This cannot be undone."

    const val SIGN_IN_REQUIRED_MESSAGE =
        "Sign in to your account first. Deleting your account requires a signed-in session so the " +
            "account service can verify the request. You can still use Clear Local Data on this device."

    const val CLEAR_LOCAL_SUCCESS = "Local data cleared on this device."
    const val CLEAR_LOCAL_FAILURE = "Local data could not be cleared. Try again."

    fun clearLocalMessage(success: Boolean): String =
        if (success) CLEAR_LOCAL_SUCCESS else CLEAR_LOCAL_FAILURE

    /** Truthful message for a structured clear result, naming the steps that failed. */
    fun clearLocalMessage(result: ClearLocalDataResult): String = when {
        result.success -> CLEAR_LOCAL_SUCCESS
        result.failures.isEmpty() -> CLEAR_LOCAL_FAILURE
        else -> "Some local data could not be cleared (${result.failures.joinToString(", ")}). " +
            "Try Clear Local Data again."
    }

    /**
     * Combined "Delete Account & Data" result: never claims full success when the server
     * deletion succeeded but some local data could not be cleared.
     */
    fun accountDeletionResult(result: AccountDeletionAndClearResult): AccountDeletionResult {
        val base = accountDeletionResult(result.outcome)
        if (!base.success) return base
        val local = result.localClear
            ?: return AccountDeletionResult(
                success = false,
                message = "The account is gone from the account service, but local data on this device " +
                    "was not cleared. Use Clear Local Data to erase it."
            )
        if (local.success) return base
        val detail = if (local.failures.isEmpty()) "some local data" else local.failures.joinToString(", ")
        return AccountDeletionResult(
            success = false,
            message = "Your account was deleted from the account service, but some local data could not be cleared: " +
                "$detail. Use Clear Local Data to retry."
        )
    }

    fun accountDeletionResult(outcome: AccountDeletionOutcome): AccountDeletionResult = when (outcome) {
        is AccountDeletionOutcome.Deleted -> AccountDeletionResult(
            success = true,
            message = "Your account was deleted from the account service and local data on this device was erased."
        )
        AccountDeletionOutcome.AlreadyDeleted -> AccountDeletionResult(
            success = true,
            message = "This account was already deleted on the account service. Local data on this device was erased."
        )
        is AccountDeletionOutcome.HttpError -> when {
            // Active deletion tombstone arriving as any status: AccountDataManager treats it
            // as account-gone and performs the local wipe before this result is shown.
            outcome.errorCode == "account_deleted" || outcome.message == "account_deleted" ->
                AccountDeletionResult(
                    success = true,
                    message = "This account was already deleted on the account service. Local data on this device was erased."
                )
            outcome.code == 401 -> AccountDeletionResult(
                success = false,
                message = "Your sign-in expired before the account could be deleted (HTTP 401). " +
                    "Sign in again and retry. No local data was deleted."
            )
            outcome.code == 403 -> AccountDeletionResult(
                success = false,
                message = "The account service refused this deletion request (HTTP 403). No local data was deleted."
            )
            outcome.code in 500..599 -> AccountDeletionResult(
                success = false,
                message = "The account service is unavailable right now (HTTP ${outcome.code}). " +
                    "No local data was deleted; try again later."
            )
            else -> AccountDeletionResult(
                success = false,
                message = "Account deletion failed (HTTP ${outcome.code}: ${outcome.message}). No local data was deleted."
            )
        }
        is AccountDeletionOutcome.NetworkError -> AccountDeletionResult(
            success = false,
            message = "Could not reach the account service. No local data was deleted; " +
                "check your connection and try again."
        )
        is AccountDeletionOutcome.InvalidResponse -> AccountDeletionResult(
            success = false,
            message = if (outcome.message.contains("snapshot", ignoreCase = true) ||
                outcome.message.contains("not configured", ignoreCase = true)
            ) {
                "Deleting your account requires a signed-in session. Sign in again and retry. " +
                    "No local data was deleted."
            } else {
                "The deletion could not be confirmed (${outcome.message}). No local data was deleted."
            }
        )
    }
}
