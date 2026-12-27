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

    /** A queued banner: told whether the SDK became usable or failed to initialize. */
    private class PendingCallbacks(
        val onReady: () -> Unit,
        val onFailed: () -> Unit
    )

    private val lock = Any()
    private var state = State.IDLE
    // Callers that arrived before the SDK finished initializing. Every one of them fires
    // when initialization completes (onReady) or fails (onFailed), so no banner builds an
    // AdView on a half-ready SDK and a failed init keeps the built-in sponsor banner.
    private val pendingCallbacks = mutableListOf<PendingCallbacks>()

    /** Test seam: how a completion hops to the main thread. */
    internal var runOnMainThread: (() -> Unit) -> Unit = { action ->
        val mainLooper = Looper.getMainLooper()
        if (Looper.myLooper() == mainLooper) action() else Handler(mainLooper).post(action)
    }

    /**
     * Initializes the SDK once and invokes [onReady] on the main thread only once it is
     * usable. Callers that arrive while initialization is still running are queued and all
     * fire on completion; callers after completion are invoked straight away. When
     * initialization fails, queued [onFailed] callbacks fire instead ([onReady] never does)
     * and the slot is released so a later banner instance can retry.
     * Returns a handle that withdraws a still-queued callback (use from onDispose).
     */
    fun ensureInitialized(
        context: Context,
        onReady: () -> Unit = {},
        onFailed: () -> Unit = {}
    ): () -> Unit = enqueue(onReady, onFailed) { onComplete ->
        MobileAds.initialize(context.applicationContext) { onComplete() }
    }

    internal fun enqueue(
        onReady: () -> Unit,
        onFailed: () -> Unit = {},
        start: (onComplete: () -> Unit) -> Unit
    ): () -> Unit {
        val pending = PendingCallbacks(onReady, onFailed)
        var readyNow = false
        var shouldStart = false
        synchronized(lock) {
            when (state) {
                State.INITIALIZED -> readyNow = true
                State.INITIALIZING -> pendingCallbacks.add(pending)
                State.IDLE -> {
                    pendingCallbacks.add(pending)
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
                // Release the slot so a later banner attempt can retry; queued callers are
                // told initialization failed (never that the SDK is ready) so they keep the
                // built-in fallback banner and never build an AdView.
                failInitialization()
            }
        }
        return { synchronized(lock) { pendingCallbacks.remove(pending) } }
    }

    private fun finishInitialization() {
        val callbacks = markFinished(State.INITIALIZED) ?: return
        deliver(callbacks) { it.onReady }
    }

    private fun failInitialization() {
        val callbacks = markFinished(State.IDLE) ?: return
        deliver(callbacks) { it.onFailed }
    }

    /** Returns the drained callbacks, or null when the SDK reported completion twice. */
    private fun markFinished(newState: State): List<PendingCallbacks>? = synchronized(lock) {
        if (state != State.INITIALIZING) return null
        state = newState
        val callbacks = pendingCallbacks.toList()
        pendingCallbacks.clear()
        callbacks
    }

    private fun deliver(callbacks: List<PendingCallbacks>, select: (PendingCallbacks) -> () -> Unit) {
        if (callbacks.isEmpty()) return
        runOnMainThread { callbacks.forEach { select(it)() } }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            state = State.IDLE
            pendingCallbacks.clear()
        }
    }
}
