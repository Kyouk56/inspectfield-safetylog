package com.safetylog.app.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartupGateTest {

    @Test
    fun markReadyIsIdempotentAndOnlyFirstTransitionReturnsTrue() {
        val gate = StartupGate(timeoutMs = 15_000L)
        assertFalse(gate.isReady)
        assertFalse(gate.ready.value)
        assertFalse(gate.failed.value)

        assertTrue(gate.markReady())
        assertTrue(gate.isReady)
        assertTrue(gate.ready.value)
        assertFalse(gate.failed.value)

        assertFalse("a second markReady must not count as a transition", gate.markReady())
        assertTrue(gate.isReady)
        assertFalse("a ready gate cannot be failed", gate.markFailed())
        assertTrue(gate.isReady)
    }

    @Test
    fun watchdogMarksFailedInsteadOfReleasingGateWhenStartupWedges() = runTest {
        val gate = StartupGate(timeoutMs = 15_000L)
        var timeouts = 0
        gate.startWatchdog(backgroundScope) { timeouts++ }

        advanceTimeBy(14_999L)
        runCurrent()
        assertEquals(0, timeouts)
        assertFalse(gate.isReady)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals("watchdog fires once the timeout elapses", 1, timeouts)
        assertTrue("timeout must surface the retry/error state", gate.isFailed)
        assertTrue(gate.failed.value)
        assertFalse("timeout must never compose the nav graph with unfinished deps", gate.isReady)
        assertFalse(gate.ready.value)

        // A late startup completion cannot silently flip a failed gate to ready.
        assertFalse(gate.markReady())
        assertTrue(gate.isFailed)

        // Retry resets a failed gate; next startup can succeed.
        assertTrue(gate.reset())
        assertFalse(gate.isFailed)
        assertTrue(gate.markReady())
        assertTrue(gate.isReady)
        assertFalse("reset is only allowed from FAILED", gate.reset())
    }

    @Test
    fun watchdogDoesNotFireWhenStartupFinishesInTime() = runTest {
        val gate = StartupGate(timeoutMs = 15_000L)
        var timeouts = 0
        gate.startWatchdog(backgroundScope) { timeouts++ }

        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(gate.markReady())

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(0, timeouts)
        assertTrue(gate.isReady)
    }

    @Test
    fun watchdogCancelsWithItsScope() = runTest {
        val gate = StartupGate(timeoutMs = 15_000L)
        var timeouts = 0
        val scope = CoroutineScope(coroutineContext + Job())
        gate.startWatchdog(scope) { timeouts++ }
        scope.cancel()

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals("a cancelled watchdog never fires", 0, timeouts)
        assertFalse(gate.isReady)
        assertFalse(gate.isFailed)
    }

    @Test
    fun attemptTokensPreventStaleCompletionAndDuplicateRetries() = runTest {
        val gate = StartupGate(timeoutMs = 1_000L)
        val first = gate.startAttempt()
        assertTrue(first != null && first > 0L)
        // A second startAttempt while LOADING is rejected (double-tapped Retry / re-entry).
        assertEquals("no concurrent attempt while one is loading", null, gate.startAttempt())

        // First attempt wedges and times out -> FAILED.
        var timeouts = 0
        gate.startWatchdog(backgroundScope, first!!) { timeouts++ }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, timeouts)
        assertTrue(gate.isFailed)

        // Retry begins a fresh attempt.
        val second = gate.startAttempt()
        assertTrue(second != null && second != first)
        assertFalse(gate.isFailed)
        assertFalse(gate.isReady)

        // The stale first attempt's late completion / failure is ignored.
        assertFalse("stale attempt must not publish READY", gate.markReady(first))
        assertFalse("stale attempt must not publish FAILED", gate.markFailed(first))
        assertFalse(gate.isReady)
        assertFalse(gate.isFailed)

        // A stale watchdog from attempt 1 timing out must not fail attempt 2.
        val gate2 = StartupGate(timeoutMs = 1_000L)
        val a1 = gate2.startAttempt()!!
        val staleWatchdog = gate2.startWatchdog(backgroundScope, a1) {}
        gate2.markFailed(a1)
        val a2 = gate2.startAttempt()!!
        advanceTimeBy(500L)
        runCurrent()
        assertFalse("stale watchdog must not fail newer attempt", gate2.isFailed)
        assertFalse(gate2.isCurrentAttempt(a1))
        assertTrue(gate2.isCurrentAttempt(a2))
        staleWatchdog.cancel()

        // Current attempt publishes READY; no further attempts are accepted.
        assertTrue(gate.markReady(second!!))
        assertTrue(gate.isReady)
        assertEquals(null, gate.startAttempt())
        assertFalse("failed gate cannot go ready from a newer stale token", gate.markReady(first))
    }
}
