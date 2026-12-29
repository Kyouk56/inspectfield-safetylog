package com.safetylog.app.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Readiness gate the UI waits on while startup (vault init, cached snapshot restore,
 * heavy repository construction) runs on a background coroutine.
 *
 * All state transitions are synchronized/atomic. Every startup run takes an attempt token
 * ([startAttempt]); only the latest attempt may publish READY/FAILED and a stale attempt's
 * completion or watchdog timeout is ignored. On timeout/failure the gate is FAILED (never
 * READY) so the UI shows a retry/error screen; [startAttempt] from FAILED begins a clean retry.
 */
internal class StartupGate(val timeoutMs: Long) {

    enum class State { LOADING, READY, FAILED }

    private val lock = Any()
    private var attemptCounter = 0L
    private var currentAttempt = 0L

    private val _state = MutableStateFlow(State.LOADING)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    val isReady: Boolean get() = synchronized(lock) { _state.value == State.READY }
    val isFailed: Boolean get() = synchronized(lock) { _state.value == State.FAILED }
    val currentAttemptToken: Long get() = synchronized(lock) { currentAttempt }

    private fun publishLocked(newState: State) {
        _state.value = newState
        _ready.value = newState == State.READY
        _failed.value = newState == State.FAILED
    }

    /**
     * Begins a startup attempt: allowed for the initial LOADING state (no active attempt yet)
     * or as a retry from FAILED. Returns the attempt token, or null when startup is already
     * in flight or READY (a double-tapped Retry cannot spawn a second concurrent attempt).
     */
    fun startAttempt(): Long? = synchronized(lock) {
        when (_state.value) {
            State.READY -> null
            State.LOADING -> {
                if (currentAttempt != 0L) {
                    null
                } else {
                    attemptCounter++
                    currentAttempt = attemptCounter
                    currentAttempt
                }
            }
            State.FAILED -> {
                attemptCounter++
                currentAttempt = attemptCounter
                publishLocked(State.LOADING)
                currentAttempt
            }
        }
    }

    fun isCurrentAttempt(attempt: Long): Boolean = synchronized(lock) {
        attempt != 0L && attempt == currentAttempt
    }

    /** Marks the current attempt ready. Returns true only on the first LOADING -> READY transition. */
    fun markReady(): Boolean = synchronized(lock) { markReadyLocked(currentAttempt) }

    /** Attempt-scoped variant: a stale attempt can never publish READY. */
    fun markReady(attempt: Long): Boolean = synchronized(lock) {
        if (attempt == 0L || attempt != currentAttempt) false else markReadyLocked(attempt)
    }

    private fun markReadyLocked(@Suppress("UNUSED_PARAMETER") attempt: Long): Boolean {
        if (_state.value != State.LOADING) return false
        publishLocked(State.READY)
        return true
    }

    /** Marks the current attempt failed. Only valid while LOADING; stale attempts are ignored. */
    fun markFailed(): Boolean = synchronized(lock) { markFailedLocked() }

    fun markFailed(attempt: Long): Boolean = synchronized(lock) {
        if (attempt == 0L || attempt != currentAttempt) false else markFailedLocked()
    }

    private fun markFailedLocked(): Boolean {
        if (_state.value != State.LOADING) return false
        publishLocked(State.FAILED)
        return true
    }

    /** Returns the gate to LOADING after a failure so startup can be retried. */
    fun reset(): Boolean = synchronized(lock) {
        if (_state.value != State.FAILED) return@synchronized false
        publishLocked(State.LOADING)
        true
    }

    /**
     * Launches the timeout watchdog on [scope] for [attempt] (defaults to the current
     * attempt). When the timeout elapses and that attempt is still the active LOADING attempt,
     * marks the gate FAILED and runs [onTimeout]. A stale watchdog from a superseded attempt
     * does nothing (it can never fail a newer retry).
     */
    fun startWatchdog(
        scope: CoroutineScope,
        attempt: Long = currentAttemptToken,
        onTimeout: () -> Unit = {}
    ): Job = scope.launch {
        val timedOut = withTimeoutOrNull(timeoutMs) { state.first { it != State.LOADING } } == null
        if (!timedOut) return@launch
        val fired = synchronized(lock) {
            if (attempt == currentAttempt && _state.value == State.LOADING) {
                publishLocked(State.FAILED)
                true
            } else {
                false
            }
        }
        if (fired) onTimeout()
    }
}
