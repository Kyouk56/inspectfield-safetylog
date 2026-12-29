package com.safetylog.app.data.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON codec for the bounded failed-dispatch retry outbox. Entries are keyed by the
 * stable inspection syncId so enqueueing the same failed dispatch twice replaces the
 * earlier entry (no duplicate dispatch on retry) and the newest [MAX_ENTRIES] are kept.
 */
object SyncOutboxCodec {
    const val MAX_ENTRIES = 20

    data class Entry(val id: String, val payloadJson: String, val queuedAt: Long)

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
                out.add(Entry(id, payload, obj.optLong("queuedAt", 0L)))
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
        maxEntries: Int = MAX_ENTRIES
    ): String {
        val entries = list(existingJson).filter { it.id != id }.toMutableList()
        entries.add(Entry(id, payloadJson, nowMillis))
        val bounded = if (entries.size > maxEntries) {
            entries.subList(entries.size - maxEntries, entries.size)
        } else {
            entries
        }
        return encode(bounded)
    }

    fun remove(existingJson: String?, id: String): String =
        encode(list(existingJson).filter { it.id != id })

    private fun encode(entries: List<Entry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("id", entry.id)
                put("payload", entry.payloadJson)
                put("queuedAt", entry.queuedAt)
            })
        }
        return array.toString()
    }
}
