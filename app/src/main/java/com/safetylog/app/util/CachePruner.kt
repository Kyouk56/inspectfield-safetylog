package com.safetylog.app.util

import java.io.File

/**
 * Prunes generated cache files (PDF reports, sync exports) by age and count so the
 * exported evidence/vault caches cannot grow without bound. Newest files are kept.
 */
object CachePruner {

    /**
     * Deletes files in [dir] older than [maxAgeMillis] or beyond the newest [maxFiles].
     * Returns the number of files deleted. Non-file entries and a missing directory are ignored.
     */
    fun prune(
        dir: File,
        maxFiles: Int,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        maxFileSizeBytes: Long = Long.MAX_VALUE
    ): Int {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return 0
        var deleted = 0
        val sorted = files.sortedByDescending { it.lastModified() }
        sorted.forEachIndexed { index, file ->
            val tooOld = maxAgeMillis >= 0 && nowMillis - file.lastModified() > maxAgeMillis
            val tooMany = maxFiles >= 0 && index >= maxFiles
            val tooBig = file.length() > maxFileSizeBytes
            if (tooOld || tooMany || tooBig) {
                if (file.delete()) deleted++
            }
        }
        return deleted
    }
}
