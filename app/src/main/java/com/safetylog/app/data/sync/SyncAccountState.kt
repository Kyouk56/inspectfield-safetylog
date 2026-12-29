package com.safetylog.app.data.sync

import android.content.Context
import android.content.SharedPreferences

/**
 * Per-account sync state that must be wiped on sign-out / account switch so the next account
 * on the device cannot see the previous account's sync endpoint, pending outbox, pending
 * backup or dedicated enterprise sync token.
 */
object SyncAccountState {
    const val SYNC_PREFS = "safetylog_sync_prefs"
    const val OUTBOX_PREFS = "safetylog_sync_outbox"

    /** Clears the sync config prefs and the failed-dispatch/pending-backup outbox. */
    fun clearAll(context: Context) {
        val app = context.applicationContext
        clearPrefs(
            mapOf(
                SYNC_PREFS to app.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE),
                OUTBOX_PREFS to app.getSharedPreferences(OUTBOX_PREFS, Context.MODE_PRIVATE)
            )
        )
    }

    /** Clears each given prefs file; returns how many cleared successfully. Testable seam. */
    internal fun clearPrefs(prefsByName: Map<String, SharedPreferences>): Int {
        var cleared = 0
        prefsByName.forEach { (_, prefs) ->
            try {
                if (prefs.edit().clear().commit()) cleared++
            } catch (_: Exception) {
                // Best effort; callers treat a missing clear via remaining keys.
            }
        }
        return cleared
    }
}
