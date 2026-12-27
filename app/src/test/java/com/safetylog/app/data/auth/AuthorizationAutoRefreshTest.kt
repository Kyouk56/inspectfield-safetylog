package com.safetylog.app.data.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationAutoRefreshTest {

    @Test
    fun autoRefreshKeepsPollingAfterExpiredSnapshot401() = runTest {
        // An expired cached snapshot that refresh rejects with 401 must not end the loop:
        // the loop has to keep polling so a later sign-in / renewed snapshot is picked up.
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    ApiResult.HttpError(401, "snapshot expired")
                }
            )
        }

        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(1, refreshCalls)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("loop must survive a 401 and keep refreshing", 3, refreshCalls)
        job.cancel()
    }

    @Test
    fun autoRefreshSkipsIntervalsWithoutSnapshot() = runTest {
        var hasSnapshot = false
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { hasSnapshot },
                refresh = {
                    refreshCalls++
                    ApiResult.InvalidResponse("not used")
                }
            )
        }
        advanceTimeBy(3_500L)
        runCurrent()
        assertEquals("no snapshot means no refresh call", 0, refreshCalls)

        hasSnapshot = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        job.cancel()
    }
}
