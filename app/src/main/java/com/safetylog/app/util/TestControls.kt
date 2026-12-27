package com.safetylog.app.util

import com.safetylog.app.BuildConfig

/**
 * Single gate for developer/test-only controls: sandbox auth, role simulation,
 * paid-tier simulation and billing lifecycle simulation.
 *
 * Opt-in only for local debug testing (`-PenableTestControls=true` or
 * `SAFETYLOG_ENABLE_TEST_CONTROLS=true`); off by default in debug builds and
 * always off in release builds, so an end user can never grant themselves a
 * privileged role or paid entitlement.
 */
object TestControls {
    // A release build must never grant sandbox auth, role simulation or paid-tier
    // simulation, even if the enableTestControls Gradle property is set.
    val isEnabled: Boolean = BuildConfig.DEBUG && BuildConfig.ENABLE_TEST_CONTROLS
}
