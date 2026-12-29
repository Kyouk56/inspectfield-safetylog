package com.safetylog.app.ui.inspection

/** Pure copy mapping for the post-save sync/backup indicators (no Compose/Android deps). */
data class InspectionSyncBanner(
    val title: String,
    val detail: String,
    val isError: Boolean,
    val isPending: Boolean
)

object InspectionSyncStatusPolicy {

    fun banner(
        saved: Boolean,
        syncDispatchPending: Boolean,
        syncDispatchError: String?,
        pendingWebhookDispatches: Int,
        backupPending: Boolean,
        backupError: String?
    ): InspectionSyncBanner? {
        if (!saved) return null
        val parts = mutableListOf<String>()
        var pending = false
        var error = false
        if (syncDispatchPending) {
            parts += "Dispatching to company webhook…"
            pending = true
        }
        if (!syncDispatchError.isNullOrBlank()) {
            error = true
            parts += "Webhook dispatch failed: $syncDispatchError"
        }
        if (!syncDispatchPending && pendingWebhookDispatches > 0) {
            val noun = if (pendingWebhookDispatches == 1) "delivery" else "deliveries"
            parts += "$pendingWebhookDispatches webhook $noun queued for retry"
        }
        if (backupPending) {
            parts += "Backing up encrypted vault…"
            pending = true
        }
        if (!backupError.isNullOrBlank()) {
            error = true
            parts += "Cloud backup failed: $backupError"
        }
        return InspectionSyncBanner(
            title = "Inspection Saved",
            detail = if (parts.isEmpty()) "Stored in the local vault." else parts.joinToString(" • "),
            isError = error,
            isPending = pending
        )
    }
}
