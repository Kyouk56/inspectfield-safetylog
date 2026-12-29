package com.safetylog.app.ui.inspection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectionSyncStatusPolicyTest {

    @Test
    fun noBannerBeforeSave() {
        assertNull(
            InspectionSyncStatusPolicy.banner(
                saved = false,
                syncDispatchPending = false,
                syncDispatchError = null,
                pendingWebhookDispatches = 0,
                backupPending = false,
                backupError = null
            )
        )
    }

    @Test
    fun savedWithoutConfiguredSyncShowsLocalOnlyCopy() {
        val banner = InspectionSyncStatusPolicy.banner(
            saved = true,
            syncDispatchPending = false,
            syncDispatchError = null,
            pendingWebhookDispatches = 0,
            backupPending = false,
            backupError = null
        )
        assertNotNull(banner)
        assertEquals("Inspection Saved", banner!!.title)
        assertTrue(banner.detail.contains("local vault"))
        assertFalse(banner.isError)
        assertFalse(banner.isPending)
    }

    @Test
    fun pendingDispatchAndBackupAreFlaggedAsPending() {
        val banner = InspectionSyncStatusPolicy.banner(
            saved = true,
            syncDispatchPending = true,
            syncDispatchError = null,
            pendingWebhookDispatches = 0,
            backupPending = true,
            backupError = null
        )!!
        assertTrue(banner.isPending)
        assertFalse(banner.isError)
        assertTrue(banner.detail.contains("webhook"))
        assertTrue(banner.detail.contains("Backing up"))
    }

    @Test
    fun failuresAndQueuedRetriesAreSurfacedAsErrorsWithCount() {
        val banner = InspectionSyncStatusPolicy.banner(
            saved = true,
            syncDispatchPending = false,
            syncDispatchError = "HTTP 500",
            pendingWebhookDispatches = 2,
            backupPending = false,
            backupError = "Permission denied"
        )!!
        assertTrue(banner.isError)
        assertFalse(banner.isPending)
        assertTrue(banner.detail.contains("HTTP 500"))
        assertTrue(banner.detail.contains("2 webhook deliveries queued for retry"))
        assertTrue(banner.detail.contains("Permission denied"))
    }

    @Test
    fun singleQueuedDeliveryIsSingular() {
        val banner = InspectionSyncStatusPolicy.banner(
            saved = true,
            syncDispatchPending = false,
            syncDispatchError = null,
            pendingWebhookDispatches = 1,
            backupPending = false,
            backupError = null
        )!!
        assertTrue(banner.detail.contains("1 webhook delivery queued for retry"))
    }
}
