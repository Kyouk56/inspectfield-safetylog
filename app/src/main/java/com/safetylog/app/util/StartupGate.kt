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
 * [markReady] is idempotent. The watchdog does NOT release the gate with unfinished
 * dependencies: on timeout it marks the gate [StartupState.FAILED] so the UI shows a
 * retry/error screen instead of composing screens that would lazily run heavy Keystore
 * work on the main thread. [reset] allows the retry button to start startup again.
 */
internal class StartupGate(val timeoutMs: Long) {

    enum class State { LOADING, READY, FAILED }

    private val _state = MutableStateFlow(State.LOADING)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    val isReady: Boolean get() = _state.value == State.READY
    val isFailed: Boolean get() = _state.value == State.FAILED

    /** Marks startup complete. Returns true only on the first LOADING -> READY transition. */
    fun markReady(): Boolean {
        if (_state.value != State.LOADING) return false
        _state.value = State.READY
        _ready.value = true
        _failed.value = false
        return true
    }

    /** Marks startup failed (timeout or initialization error). Only valid while LOADING. */
    fun markFailed(): Boolean {
        if (_state.value != State.LOADING) return false
        _state.value = State.FAILED
        _ready.value = false
        _failed.value = true
        return true
    }

    /** Returns the gate to LOADING after a failure so startup can be retried. */
    fun reset(): Boolean {
        if (_state.value != State.FAILED) return false
        _state.value = State.LOADING
        _ready.value = false
        _failed.value = false
        return true
    }

    /**
     * Launches the timeout watchdog on [scope]: it completes when startup finishes first,
     * and otherwise runs [onTimeout] and marks the gate FAILED (never READY). The UI then
     * shows a retry/error screen rather than composing the nav graph with unbuilt repos.
     * Cancellation-safe with the scope.
     */
    fun startWatchdog(scope: CoroutineScope, onTimeout: () -> Unit = {}): Job = scope.launch {
        withTimeoutOrNull(timeoutMs) { state.first { it != State.LOADING } }
        if (_state.value == State.LOADING) {
            onTimeout()
            markFailed()
        }
    }
}
