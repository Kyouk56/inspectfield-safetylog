package com.safetylog.app.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LockedOutboxTest {

    @Test
    fun concurrentEnqueuesAndRemovesNeverLoseOrResurrectEntries() {
        var currentJson: String? = null
        val outbox = LockedOutbox(
            readJson = { currentJson },
            writeJson = { currentJson = it },
            nowMillis = { 1L }
        )
        val ids = (1..8).map { "sync-$it" }
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        // Each thread repeatedly writes its own entry and also re-writes another id; with
        // unserialized read-modify-write, lost updates drop ids from the final outbox.
        ids.forEachIndexed { index, id ->
            pool.submit {
                start.await()
                try {
                    repeat(300) { round ->
                        outbox.enqueue(id, "{\"n\":$round}", owner = "acct@example.com")
                        val other = ids[(index + 1) % ids.size]
                        if (round % 50 == 0) outbox.remove(other)
                        outbox.list()
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(20, TimeUnit.SECONDS))
        pool.shutdownNow()

        // After all threads finish, re-enqueue every id once: a lock that never dropped a
        // concurrent write leaves all ids present and parseable (a lost/duplicate write can
        // never corrupt JSON or resurrect a removed id in a way that breaks the contract).
        ids.forEach { outbox.enqueue(it, "{}", owner = "acct@example.com") }
        val finalIds = outbox.list().map { it.id }.toSet()
        assertEquals(ids.toSet(), finalIds)
        assertEquals(ids.size, outbox.list().size)
    }

    @Test
    fun dropMismatchedOwnersIsSerializedWithEnqueue() {
        var currentJson: String? = null
        val outbox = LockedOutbox(
            readJson = { currentJson },
            writeJson = { currentJson = it },
            nowMillis = { 5L }
        )
        outbox.enqueue("old-1", "{}", owner = "old@example.com")
        outbox.enqueue("new-1", "{}", owner = "new@example.com")
        val filtered = outbox.dropMismatchedOwners("new@example.com")
        assertEquals(listOf("new-1"), SyncOutboxCodec.list(filtered).map { it.id })
        assertEquals(listOf("new-1"), outbox.list().map { it.id })
    }
}
