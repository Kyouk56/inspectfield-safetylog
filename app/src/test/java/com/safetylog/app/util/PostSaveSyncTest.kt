package com.safetylog.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PostSaveSyncTest {

    @Test
    fun postSaveWorkSurvivesViewModelScopeCancellation() = runTest {
        val appScope = CoroutineScope(coroutineContext + Job())
        val viewModelScope = CoroutineScope(coroutineContext + Job())
        val gate = CompletableDeferred<Unit>()
        var successes = 0
        var failures = 0
        var sawCancellation = false

        PostSaveSync.launch(
            scope = appScope,
            onSuccess = { successes++ },
            onFailure = { failures++ }
        ) {
            try {
                gate.await()
                Result.success("ok")
            } catch (e: CancellationException) {
                sawCancellation = true
                throw e
            }
        }
        runCurrent()

        // Auto-navigation pops the screen; the ViewModel scope is cancelled mid-request.
        viewModelScope.cancel()
        runCurrent()
        assertFalse("viewModelScope cancellation must not cancel app-scoped work", sawCancellation)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, successes)
        assertEquals(0, failures)
        appScope.cancel()
    }

    @Test
    fun realCancellationIsNeverReportedAsFailure() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val gate = CompletableDeferred<Unit>()
        var successes = 0
        var failures = 0
        val job = PostSaveSync.launch(
            scope = scope,
            onSuccess = { successes++ },
            onFailure = { failures++ }
        ) {
            gate.await()
            Result.success("ok")
        }
        runCurrent()
        scope.cancel()
        job.join()
        runCurrent()
        assertEquals("cancellation is not a dispatch failure", 0, failures)
        assertEquals(0, successes)
    }

    @Test
    fun failedResultAndThrownExceptionInvokeFailureCallback() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        var messages = mutableListOf<String?>()

        PostSaveSync.launch(scope, onFailure = { messages.add(it) }) {
            Result.failure(IOException("timeout"))
        }
        runCurrent()
        assertEquals(listOf<String?>("timeout"), messages)

        PostSaveSync.launch(scope, onFailure = { messages.add(it) }) {
            throw IllegalStateException("boom")
        }
        runCurrent()
        assertEquals(listOf("timeout", "boom"), messages)

        var success = false
        PostSaveSync.launch(scope, onSuccess = { success = true }, onFailure = { messages.add(it) }) {
            Result.success("done")
        }
        runCurrent()
        assertTrue(success)
        assertEquals(2, messages.size)
        scope.cancel()
    }
}
