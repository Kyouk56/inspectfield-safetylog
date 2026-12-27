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
        // Each consecutive failure doubles the wait, capped at maxBackoffMs.
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    ApiResult.HttpError(401, "snapshot expired")
                },
                maxBackoffMs = 4_000L
            )
        }

        advanceTimeBy(500L)
        runCurrent()
        assertEquals("first refresh waits one interval", 0, refreshCalls)

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, refreshCalls)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("first failure doubles the wait (2s)", 2, refreshCalls)

        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals("second failure doubles again (4s)", 3, refreshCalls)

        advanceTimeBy(3_999L)
        runCurrent()
        assertEquals("backoff is capped at maxBackoffMs, not doubled past it", 3, refreshCalls)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals("loop must survive 401s and keep refreshing", 4, refreshCalls)
        job.cancel()
    }

    @Test
    fun successResetsBackoffToTheBaseInterval() = runTest {
        val accepted = AuthorizationSnapshot(
            token = "tok",
            email = "inspector@example.com",
            role = UserRole.USER,
            tier = SubscriptionTier.INDIVIDUAL_PRO,
            effectiveTier = SubscriptionTier.INDIVIDUAL_PRO,
            paymentStatus = PaymentStatus.ACTIVE,
            seats = 1,
            team = emptyList(),
            expiresAtEpochSeconds = 0L
        )
        val results: MutableList<ApiResult<AuthorizationSnapshot>> = mutableListOf(
            ApiResult.HttpError(503, "verification unavailable"),
            ApiResult.Success(accepted),
            ApiResult.HttpError(503, "verification unavailable"),
            ApiResult.Success(accepted)
        )
        var refreshCalls = 0
        val job = backgroundScope.launch {
            AuthorizationRepository.runAutoRefreshLoop(
                intervalMs = 1_000L,
                hasSnapshot = { true },
                refresh = {
                    refreshCalls++
                    results.removeAt(0)
                },
                maxBackoffMs = 4_000L
            )
        }

        // t=1000 failure -> next wait 2s
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, refreshCalls)
        // t=3000 success -> next wait resets to 1s
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(2, refreshCalls)
        // t=4000 failure -> next wait 2s again
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(3, refreshCalls)
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(3, refreshCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(4, refreshCalls)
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

    @Test
    fun refreshDelayDoublesPerFailureAndCaps() {
        assertEquals(300_000L, AuthorizationRepository.refreshDelayMs(300_000L, 0, 1_800_000L))
        assertEquals(600_000L, AuthorizationRepository.refreshDelayMs(300_000L, 1, 1_800_000L))
        assertEquals(1_200_000L, AuthorizationRepository.refreshDelayMs(300_000L, 2, 1_800_000L))
        assertEquals(1_800_000L, AuthorizationRepository.refreshDelayMs(300_000L, 3, 1_800_000L))
        assertEquals(1_800_000L, AuthorizationRepository.refreshDelayMs(300_000L, 50, 1_800_000L))
        assertEquals("negative failure counts behave like zero", 300_000L, AuthorizationRepository.refreshDelayMs(300_000L, -2, 1_800_000L))
        assertEquals("an interval above the cap is clamped", 500L, AuthorizationRepository.refreshDelayMs(1_000L, 0, 500L))
    }
}
