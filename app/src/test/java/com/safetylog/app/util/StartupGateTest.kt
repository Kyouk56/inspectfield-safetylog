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

        assertTrue(gate.markReady())
        assertTrue(gate.isReady)
        assertTrue(gate.ready.value)

        assertFalse("a second markReady must not count as a transition", gate.markReady())
        assertTrue(gate.isReady)
    }

    @Test
    fun watchdogReleasesTheGateWhenStartupWedges() = runTest {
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
        assertTrue("a wedged startup must never leave the UI gate closed", gate.isReady)

        // A later completion from the startup coroutine is an idempotent no-op.
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(1, timeouts)
        assertFalse(gate.markReady())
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
        assertEquals("a cancelled watchdog never releases the gate", 0, timeouts)
        assertFalse(gate.isReady)
    }
}
