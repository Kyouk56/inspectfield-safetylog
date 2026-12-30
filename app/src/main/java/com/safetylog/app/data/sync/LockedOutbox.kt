package com.safetylog.app.data.sync

/**
 * Serialized read-modify-write wrapper for the sync outbox JSON. Concurrent post-save
 * enqueue/remove calls (appScope dispatches and startup retries) previously raced on the
 * read-modify-write, which could drop entries or resurrect a removed entry and re-POST a
 * duplicate webhook. Every mutation and read now runs under one monitor.
 */
internal class LockedOutbox(
    private val readJson: () -> String?,
    private val writeJson: (String) -> Unit,
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()

    fun enqueue(id: String, payloadJson: String, owner: String) {
        synchronized(lock) {
            val updated = SyncOutboxCodec.enqueue(
                existingJson = readJson(),
                id = id,
                payloadJson = payloadJson,
                nowMillis = nowMillis(),
                owner = owner
            )
            writeJson(updated)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            val existing = readJson() ?: return
            writeJson(SyncOutboxCodec.remove(existing, id))
        }
    }

    /** Drops entries owned by another account and returns the filtered JSON (after persisting). */
    fun dropMismatchedOwners(currentOwner: String): String = synchronized(lock) {
        val existing = readJson()
        val filtered = SyncOutboxCodec.dropMismatchedOwners(existing, currentOwner)
        if (filtered != (existing ?: "")) writeJson(filtered)
        filtered
    }

    fun list(): List<SyncOutboxCodec.Entry> = synchronized(lock) {
        SyncOutboxCodec.list(readJson())
    }
}
