package com.safetylog.app.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Readiness gate the UI waits on while startup (vault init, cached snapshot restore,
 * billing construction) runs on a background coroutine. [markReady] is idempotent and the
 * optional [startWatchdog] releases the gate after [timeoutMs] even if startup wedged (a
 * stuck Keystore/TEE or hung billing init must never leave the app on the loading screen).
 */
internal class StartupGate(val timeoutMs: Long) {

    private val readySet = AtomicBoolean(false)
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    val isReady: Boolean get() = readySet.get()

    /** Marks startup complete. Returns true only on the first transition. */
    fun markReady(): Boolean {
        if (!readySet.compareAndSet(false, true)) return false
        _ready.value = true
        return true
    }

    /**
     * Launches the timeout watchdog on [scope]: it completes when startup finishes first,
     * and otherwise runs [onTimeout] and releases the gate itself so the UI is never
     * permanently blocked. Cancellation-safe with the scope.
     */
    fun startWatchdog(scope: CoroutineScope, onTimeout: () -> Unit = {}) {
        scope.launch {
            withTimeoutOrNull(timeoutMs) { ready.first { it } }
            if (!isReady) {
                onTimeout()
                markReady()
            }
        }
    }
}
