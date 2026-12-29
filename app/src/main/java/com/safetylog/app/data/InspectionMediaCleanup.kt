package com.safetylog.app.data

import android.content.Context
import com.safetylog.app.data.model.InspectionRecord
import java.io.File

/**
 * Deletes on-device inspection media (signature PNGs and defect photos) belonging to
 * equipment or records that are being removed from the vault. Only files inside the
 * app's own files/cache directories are ever deleted; external or content URIs are
 * ignored so a crafted record path cannot delete unrelated files.
 */
class InspectionMediaCleanup(context: Context) {

    private val allowedRoots: List<File> = listOfNotNull(
        context.filesDir?.canonicalFile,
        context.cacheDir?.canonicalFile
    )

    private fun isInsideAllowedRoot(file: File): Boolean = try {
        val canonical = file.canonicalFile
        allowedRoots.any { root -> canonical.path == root.path || canonical.path.startsWith(root.path + File.separator) }
    } catch (_: Exception) {
        false
    }

    /** Deletes the signature/photo files referenced by [records]; returns how many were removed. */
    fun deleteForRecords(records: List<InspectionRecord>): Int {
        var deleted = 0
        records.forEach { record ->
            listOf(record.signaturePath, record.photoUri).forEach { rawPath ->
                if (deleteLocalFile(rawPath)) deleted++
            }
        }
        return deleted
    }

    private fun deleteLocalFile(rawPath: String?): Boolean {
        if (rawPath.isNullOrBlank()) return false
        if (rawPath.startsWith("content://", ignoreCase = true)) return false
        val path = rawPath.removePrefix("file://")
        if (!path.startsWith("/")) return false
        val file = File(path)
        if (!isInsideAllowedRoot(file)) return false
        return try {
            if (file.exists() && file.isFile) file.delete() else false
        } catch (_: Exception) {
            false
        }
    }
}
