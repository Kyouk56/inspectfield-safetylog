package com.safetylog.app.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncOutboxCodecTest {

    @Test
    fun enqueueDeduplicatesBySyncIdAndKeepsNewestPayload() {
        val first = SyncOutboxCodec.enqueue(null, "sync-1", "{\"a\":1}", 100L)
        assertEquals(1, SyncOutboxCodec.list(first).size)
        // Same syncId replaces the previous entry (no duplicate dispatch on retry).
        val second = SyncOutboxCodec.enqueue(first, "sync-1", "{\"a\":2}", 200L)
        val entries = SyncOutboxCodec.list(second)
        assertEquals(1, entries.size)
        assertEquals("{\"a\":2}", entries[0].payloadJson)
        assertEquals(200L, entries[0].queuedAt)
    }

    @Test
    fun outboxIsBoundedToTheNewestEntries() {
        var json: String? = null
        for (i in 1..25) {
            json = SyncOutboxCodec.enqueue(json, "sync-$i", "{\"n\":$i}", i.toLong())
        }
        val entries = SyncOutboxCodec.list(json)
        assertEquals(SyncOutboxCodec.MAX_ENTRIES, entries.size)
        // Oldest entries were dropped; newest kept.
        assertEquals("sync-6", entries.first().id)
        assertEquals("sync-25", entries.last().id)
    }

    @Test
    fun removeDeletesOnlyTheRequestedEntry() {
        var json = SyncOutboxCodec.enqueue(null, "a", "{}", 1L)
        json = SyncOutboxCodec.enqueue(json, "b", "{}", 2L)
        json = SyncOutboxCodec.remove(json, "a")
        val entries = SyncOutboxCodec.list(json)
        assertEquals(listOf("b"), entries.map { it.id })
        assertTrue(SyncOutboxCodec.list(SyncOutboxCodec.remove(json, "missing")).map { it.id } == listOf("b"))
    }

    @Test
    fun corruptOutboxJsonIsTreatedAsEmpty() {
        assertEquals(emptyList<SyncOutboxCodec.Entry>(), SyncOutboxCodec.list("not-json"))
        assertEquals(emptyList<SyncOutboxCodec.Entry>(), SyncOutboxCodec.list(null))
        assertEquals(emptyList<SyncOutboxCodec.Entry>(), SyncOutboxCodec.list(""))
    }

    @Test
    fun entriesCarryOwnerAndOtherAccountsEntriesAreDropped() {
        var json = SyncOutboxCodec.enqueue(null, "a", "{}", 1L, owner = "old@example.com")
        json = SyncOutboxCodec.enqueue(json, "b", "{}", 2L, owner = "new@example.com")
        json = SyncOutboxCodec.enqueue(json, "c", "{}", 3L, owner = "NEW@example.com")

        val keptForNew = SyncOutboxCodec.dropMismatchedOwners(json, "new@example.com")
        assertEquals(listOf("b", "c"), SyncOutboxCodec.list(keptForNew).map { it.id })

        // Signed-out (blank owner) keeps nothing tagged to an account.
        val keptSignedOut = SyncOutboxCodec.dropMismatchedOwners(json, "")
        assertEquals(emptyList<SyncOutboxCodec.Entry>(), SyncOutboxCodec.list(keptSignedOut))
    }
}
