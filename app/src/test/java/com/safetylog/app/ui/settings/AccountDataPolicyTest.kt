package com.safetylog.app.ui.settings

import com.safetylog.app.data.auth.AccountDeletionOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDataPolicyTest {

    @Test
    fun clearLocalMessagesDistinguishSuccessFromFailure() {
        assertTrue(AccountDataPolicy.clearLocalMessage(true).contains("cleared"))
        assertTrue(AccountDataPolicy.clearLocalMessage(false).contains("could not"))
        assertTrue(AccountDataPolicy.CLEAR_LOCAL_CONFIRM_BODY.contains("this device only"))
        assertTrue(AccountDataPolicy.CLEAR_LOCAL_CONFIRM_BODY.contains("not affected"))
    }

    @Test
    fun confirmedAndAlreadyDeletedAreSuccessAndMentionLocalErase() {
        val deleted = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.Deleted(
                credential = true,
                role = true,
                entitlement = false,
                rosterMember = false,
                bindings = 1
            )
        )
        assertTrue(deleted.success)
        assertTrue(deleted.message.contains("erased"))

        val already = AccountDataPolicy.accountDeletionResult(AccountDeletionOutcome.AlreadyDeleted)
        assertTrue(already.success)
        assertTrue(already.message.contains("already deleted"))
        assertTrue(already.message.contains("erased"))
    }

    @Test
    fun accountDeletedErrorCodeOnAnyStatusIsTreatedAsAlreadyDeleted() {
        val result = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.HttpError(401, "account_deleted", "account_deleted")
        )
        assertTrue(result.success)
        assertTrue(result.message.contains("already deleted"))
    }

    @Test
    fun httpFailuresAreNotSuccessAndSayNothingWasDeletedLocally() {
        val expired = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.HttpError(401, "unauthorized")
        )
        assertFalse(expired.success)
        assertTrue(expired.message.contains("Sign in again"))
        assertTrue(expired.message.contains("No local data was deleted"))

        val forbidden = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.HttpError(403, "forbidden")
        )
        assertFalse(forbidden.success)
        assertTrue(forbidden.message.contains("403"))

        val serverDown = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.HttpError(503, "unavailable")
        )
        assertFalse(serverDown.success)
        assertTrue(serverDown.message.contains("503"))

        val other = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.HttpError(400, "bad request", "invalid")
        )
        assertFalse(other.success)
        assertTrue(other.message.contains("400"))
    }

    @Test
    fun networkAndInvalidResponsesAreFailures() {
        val network = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.NetworkError(java.io.IOException("offline"))
        )
        assertFalse(network.success)
        assertTrue(network.message.contains("Could not reach"))
        assertTrue(network.message.contains("No local data was deleted"))

        val noSnapshot = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.InvalidResponse("No authorization snapshot")
        )
        assertFalse(noSnapshot.success)
        assertTrue(noSnapshot.message.contains("signed-in session"))

        val generic = AccountDataPolicy.accountDeletionResult(
            AccountDeletionOutcome.InvalidResponse("Malformed body")
        )
        assertFalse(generic.success)
        assertTrue(generic.message.contains("Malformed body"))
    }

    @Test
    fun signInRequiredMessageAndDestructiveDialogCopyAreExplicit() {
        assertTrue(AccountDataPolicy.SIGN_IN_REQUIRED_MESSAGE.contains("Sign in"))
        assertTrue(AccountDataPolicy.DELETE_ACCOUNT_CONFIRM_BODY.contains("cannot be undone"))
        assertTrue(AccountDataPolicy.DELETE_ACCOUNT_CONFIRM_BODY.contains("purchase-token bindings"))
        assertEquals("Delete Account & Data?", AccountDataPolicy.DELETE_ACCOUNT_CONFIRM_TITLE)
        assertEquals("Clear Local Data?", AccountDataPolicy.CLEAR_LOCAL_CONFIRM_TITLE)
    }
}
