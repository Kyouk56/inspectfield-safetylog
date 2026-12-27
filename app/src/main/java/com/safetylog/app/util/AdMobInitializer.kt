package com.safetylog.app.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.ads.MobileAds

/**
 * Initializes the Google Mobile Ads SDK the first time a banner is actually about to
 * load, instead of once at app start.
 *
 * Startup-time initialization tied the SDK to the tier the app happened to have on launch:
 * a paid user who later lapsed saw a banner that never served. Initializing only from the
 * banner keeps the privacy promise that paid tiers never initialize the ads SDK, and a
 * lapse shows ads again because the banner initializes the SDK lazily.
 */
object AdMobInitializer {

    private enum class State { IDLE, INITIALIZING, INITIALIZED }

    private val lock = Any()
    private var state = State.IDLE
    // Callers that arrived before the SDK finished initializing. Every one of them fires
    // when initialization completes, so no banner builds an AdView on a half-ready SDK.
    private val pendingCallbacks = mutableListOf<() -> Unit>()

    /** Test seam: how a completion hops to the main thread. */
    internal var runOnMainThread: (() -> Unit) -> Unit = { action ->
        val mainLooper = Looper.getMainLooper()
        if (Looper.myLooper() == mainLooper) action() else Handler(mainLooper).post(action)
    }

    /**
     * Initializes the SDK once and invokes [onReady] on the main thread only once it is
     * usable. Callers that arrive while initialization is still running are queued and all
     * fire on completion; callers after completion are invoked straight away.
     * Returns a handle that withdraws a still-queued callback (use from onDispose).
     */
    fun ensureInitialized(context: Context, onReady: () -> Unit = {}): () -> Unit =
        enqueue(onReady) { onComplete ->
            MobileAds.initialize(context.applicationContext) { onComplete() }
        }

    internal fun enqueue(onReady: () -> Unit, start: (onComplete: () -> Unit) -> Unit): () -> Unit {
        var readyNow = false
        var shouldStart = false
        synchronized(lock) {
            when (state) {
                State.INITIALIZED -> readyNow = true
                State.INITIALIZING -> pendingCallbacks.add(onReady)
                State.IDLE -> {
                    pendingCallbacks.add(onReady)
                    state = State.INITIALIZING
                    shouldStart = true
                }
            }
        }
        if (readyNow) {
            runOnMainThread(onReady)
            return {}
        }
        if (shouldStart) {
            try {
                start { finishInitialization() }
            } catch (_: Exception) {
                // Release the slot so a later banner attempt can retry; queued callers
                // still get control back so their built-in fallback banner renders.
                failInitialization()
            }
        }
        return { synchronized(lock) { pendingCallbacks.remove(onReady) } }
    }

    private fun finishInitialization() {
        val callbacks = markFinished(State.INITIALIZED) ?: return
        deliver(callbacks)
    }

    private fun failInitialization() {
        val callbacks = markFinished(State.IDLE) ?: return
        deliver(callbacks)
    }

    /** Returns the drained callbacks, or null when the SDK reported completion twice. */
    private fun markFinished(newState: State): List<() -> Unit>? = synchronized(lock) {
        if (state != State.INITIALIZING) return null
        state = newState
        val callbacks = pendingCallbacks.toList()
        pendingCallbacks.clear()
        callbacks
    }

    private fun deliver(callbacks: List<() -> Unit>) {
        if (callbacks.isEmpty()) return
        runOnMainThread { callbacks.forEach { it() } }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            state = State.IDLE
            pendingCallbacks.clear()
        }
    }
}
