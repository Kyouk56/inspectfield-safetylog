package com.safetylog.app.ui.settings

import com.safetylog.app.data.AccountDeletionAndClearResult
import com.safetylog.app.data.ClearLocalDataResult
import com.safetylog.app.data.LocalClearFailureCollector
import com.safetylog.app.data.auth.AccountDeletionOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AccountDataClearPolicyTest {

    private fun deleted() = AccountDeletionOutcome.Deleted(
        credential = true,
        role = true,
        entitlement = true,
        rosterMember = false,
        bindings = 0
    )

    @Test
    fun collectorAggregatesFailuresAndSucceedsOnlyWhenAllStepsPass() {
        val collector = LocalClearFailureCollector()
        var ran = 0
        collector.run("reminders") { ran++ }
        collector.run("database") { throw IOException("db locked") }
        collector.run("pdf cache") { throw IllegalStateException("denied") }
        collector.run("sync token") { ran++ }
        val result = collector.result()
        assertFalse(result.success)
        assertTrue(result.partialFailure)
        assertEquals(listOf("database", "pdf cache"), result.failures)
        assertEquals(2, ran)

        val clean = LocalClearFailureCollector()
        clean.run("database") { }
        assertTrue(clean.result().success)
        assertEquals(emptyList<String>(), clean.result().failures)
    }

    @Test
    fun clearLocalMessageNamesFailedStepsInsteadOfClaimingSuccess() {
        val partial = AccountDataPolicy.clearLocalMessage(
            ClearLocalDataResult(success = false, failures = listOf("database", "signature files"))
        )
        assertTrue(partial.contains("could not be cleared"))
        assertTrue(partial.contains("database"))
        assertTrue(partial.contains("signature files"))

        assertFalse(partial.contains("Local data cleared"))
        assertEquals(
            AccountDataPolicy.CLEAR_LOCAL_SUCCESS,
            AccountDataPolicy.clearLocalMessage(ClearLocalDataResult.SUCCESS)
        )
        assertEquals(
            AccountDataPolicy.CLEAR_LOCAL_FAILURE,
            AccountDataPolicy.clearLocalMessage(ClearLocalDataResult(false, emptyList()))
        )
    }

    @Test
    fun accountDeletedWithPartialLocalFailureIsReportedTruthfully() {
        val partial = AccountDataPolicy.accountDeletionResult(
            AccountDeletionAndClearResult(
                outcome = deleted(),
                localClear = ClearLocalDataResult(success = false, failures = listOf("database"))
            )
        )
        assertFalse("partial local wipe must not report full success", partial.success)
        assertTrue(partial.message.contains("account was deleted"))
        assertTrue(partial.message.contains("could not be cleared"))
        assertTrue(partial.message.contains("database"))

        val full = AccountDataPolicy.accountDeletionResult(
            AccountDeletionAndClearResult(outcome = deleted(), localClear = ClearLocalDataResult.SUCCESS)
        )
        assertTrue(full.success)
        assertTrue(full.message.contains("erased"))
    }

    @Test
    fun serverFailureStillReportsNoLocalDataDeleted() {
        val failed = AccountDataPolicy.accountDeletionResult(
            AccountDeletionAndClearResult(
                outcome = AccountDeletionOutcome.HttpError(503, "unavailable"),
                localClear = null
            )
        )
        assertFalse(failed.success)
        assertTrue(failed.message.contains("503"))
        assertTrue(failed.message.contains("No local data was deleted"))
    }
}
