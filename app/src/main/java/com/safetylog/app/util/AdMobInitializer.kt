package com.safetylog.app.util

import android.content.Context
import com.google.android.gms.ads.MobileAds
import java.util.concurrent.atomic.AtomicBoolean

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
    private val initialized = AtomicBoolean(false)

    /**
     * Initializes the SDK once and invokes [onReady] on the main thread when it is usable
     * (immediately for later callers that find it already initialized).
     */
    fun ensureInitialized(context: Context, onReady: () -> Unit = {}) {
        if (!markInitialized()) {
            onReady()
            return
        }
        try {
            MobileAds.initialize(context.applicationContext) { onReady() }
        } catch (_: Exception) {
            // Release the slot so a later banner attempt can retry.
            initialized.set(false)
            onReady()
        }
    }

    /** Claims the one-shot initialization slot; returns true only for the first caller. */
    internal fun markInitialized(): Boolean = initialized.compareAndSet(false, true)

    internal fun resetForTests() {
        initialized.set(false)
    }
}
