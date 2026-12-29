package com.safetylog.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.safetylog.app.BuildConfig

/** Play Store subscription management page for this package. */
val PLAY_SUBSCRIPTIONS_URL: String =
    "https://play.google.com/store/account/subscriptions?package=${BuildConfig.APPLICATION_ID}"

/** Release-mode copy: cancellations happen in Google Play, not inside the app. */
const val SUBSCRIPTION_MANAGED_BY_PLAY_COPY =
    "Subscriptions are managed in Google Play. Open the Google Play Store to cancel or change your subscription."

/** Release-mode replacement for the old "payment re-processed" success toasts. */
const val CHECKING_PLAY_SUBSCRIPTION_TOAST = "Checking Google Play for an active subscription…"

/** Shown when a release user selects Standard Free while a live recurring subscription exists. */
const val SUBSCRIPTION_MANAGED_BY_PLAY_TOAST =
    "Manage or cancel your subscription in Google Play. Your plan stays active until you cancel it there."

/** Shown when the privileged-mutation gate is closed (offline / stale snapshot / rejected session). */
const val PAYWALL_MUTATION_BLOCKED_MESSAGE =
    "Sign in and reconnect to manage billing. Changes need a fresh verified session."

/** Shown when Google Play billing could not launch the checkout in a release build. */
const val BILLING_LAUNCH_UNAVAILABLE_TOAST =
    "Google Play billing is unavailable right now. Please try again."

/**
 * Opens the Play Store subscription management page. Falls back to a toast when no
 * browser / Play Store activity is available instead of crashing.
 */
fun openPlaySubscriptions(context: Context) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_SUBSCRIPTIONS_URL))
        context.startActivity(intent)
    } catch (_: Exception) {
        Toast.makeText(context, "Unable to open Google Play. Manage subscriptions in the Play Store app.", Toast.LENGTH_LONG).show()
    }
}
