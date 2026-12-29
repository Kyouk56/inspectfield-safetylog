package com.safetylog.app.data.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON codec for the bounded failed-dispatch retry outbox. Entries are keyed by the
 * stable inspection syncId so enqueueing the same failed dispatch twice replaces the
 * earlier entry (no duplicate dispatch on retry) and the newest [MAX_ENTRIES] are kept.
 * Each entry records the owning account email ([Entry.owner]) so an outbox left behind on
 * an account switch is never dispatched to the next account's configured endpoint.
 */
object SyncOutboxCodec {
    const val MAX_ENTRIES = 20

    data class Entry(
        val id: String,
        val payloadJson: String,
        val queuedAt: Long,
        val owner: String = ""
    )

    fun list(existingJson: String?): List<Entry> {
        if (existingJson.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(existingJson)
            val out = ArrayList<Entry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val payload = obj.optString("payload", "")
                if (id.isBlank()) continue
                out.add(
                    Entry(
                        id = id,
                        payloadJson = payload,
                        queuedAt = obj.optLong("queuedAt", 0L),
                        owner = obj.optString("owner", "")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun enqueue(
        existingJson: String?,
        id: String,
        payloadJson: String,
        nowMillis: Long,
        maxEntries: Int = MAX_ENTRIES,
        owner: String = ""
    ): String {
        val entries = list(existingJson).filter { it.id != id }.toMutableList()
        entries.add(Entry(id, payloadJson, nowMillis, owner.trim()))
        val bounded = if (entries.size > maxEntries) {
            entries.subList(entries.size - maxEntries, entries.size)
        } else {
            entries
        }
        return encode(bounded)
    }

    fun remove(existingJson: String?, id: String): String =
        encode(list(existingJson).filter { it.id != id })

    /**
     * Drops entries owned by a different account than [currentOwner] (case-insensitive).
     * Entries with no owner (legacy pre-tag entries) are kept only when [currentOwner] is
     * non-blank; a signed-out (blank) caller keeps nothing tagged to an account.
     */
    fun dropMismatchedOwners(existingJson: String?, currentOwner: String): String {
        val current = currentOwner.trim().lowercase()
        val kept = list(existingJson).filter { entry ->
            val owner = entry.owner.trim().lowercase()
            when {
                owner.isBlank() -> current.isNotEmpty()
                current.isBlank() -> false
                else -> owner == current
            }
        }
        return encode(kept)
    }

    private fun encode(entries: List<Entry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("id", entry.id)
                put("payload", entry.payloadJson)
                put("queuedAt", entry.queuedAt)
                put("owner", entry.owner)
            })
        }
        return array.toString()
    }
}
