package com.safetylog.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Play Store subscription management page for this package. */
const val PLAY_SUBSCRIPTIONS_URL =
    "https://play.google.com/store/account/subscriptions?package=com.safetylog.inspection.app"

/** Release-mode copy: cancellations happen in Google Play, not inside the app. */
const val SUBSCRIPTION_MANAGED_BY_PLAY_COPY =
    "Subscriptions are managed in Google Play. Open the Google Play Store to cancel or change your subscription."

/** Release-mode replacement for the old "payment re-processed" success toasts. */
const val CHECKING_PLAY_SUBSCRIPTION_TOAST = "Checking Google Play for an active subscription…"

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
