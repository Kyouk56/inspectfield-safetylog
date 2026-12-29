package com.safetylog.app.util

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.data.model.InspectionRecord
import com.safetylog.app.data.model.InspectorProfile
import com.safetylog.app.domain.ChecklistRegistry
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*

/**
 * Removes path separators, traversal segments and characters that are invalid in
 * Android/SAF filenames. Always returns a non-blank, safe fallback.
 */
internal fun sanitizePdfFileNamePart(value: String): String {
    val cleaned = value
        .replace(Regex("[\\\\/:*?\"<>|]"), "")
        .replace("..", "")
        .trim()
    return cleaned.ifBlank { "asset" }
}

/**
 * Wraps [text] into at most [maxLines] lines of at most [maxChars] characters, breaking on
 * word boundaries where possible. If the text does not fit, the final line ends with an
 * ellipsis so deficiency notes are never silently truncated.
 */
internal fun wrapAndEllipsize(text: String, maxChars: Int, maxLines: Int): List<String> {
    require(maxChars >= 2 && maxLines >= 1) { "maxChars must be >= 2 and maxLines >= 1" }
    val normalized = text.trim().replace(Regex("\\s+"), " ")
    if (normalized.isEmpty()) return emptyList()
    val lines = mutableListOf<String>()
    var remaining = normalized
    while (remaining.isNotEmpty() && lines.size < maxLines) {
        if (remaining.length <= maxChars) {
            lines += remaining
            break
        }
        if (lines.size == maxLines - 1) {
            lines += remaining.take(maxChars - 1).trimEnd() + "\u2026"
            break
        }
        val space = remaining.lastIndexOf(' ', maxChars)
        val cut = if (space > 0) space else maxChars
        lines += remaining.substring(0, cut).trimEnd()
        remaining = remaining.substring(cut).trimStart()
    }
    return lines
}

/**
 * Per-record signature coverage for a consolidated report: how many records have a
 * signature file present, and whether every record shares one identical file (the only
 * case where drawing one signature image for the whole report is truthful).
 */
internal data class SignatureCoverage(
    val recordsCount: Int,
    val signedCount: Int,
    val missingCount: Int,
    val sharedPath: String?
) {
    val allSignedWithSameFile: Boolean get() = recordsCount > 0 && sharedPath != null
    val noSignaturesRecorded: Boolean get() = recordsCount > 0 && signedCount == 0
}

internal fun signatureCoverage(
    records: List<InspectionRecord>,
    fileExists: (String) -> Boolean
): SignatureCoverage {
    val existingPaths = records.map { record ->
        val path = record.signaturePath
        path.isNotBlank() && fileExists(path)
    }
    val signedCount = existingPaths.count { it }
    val uniqueSigned = records.map { it.signaturePath }.filterIndexed { index, _ -> existingPaths[index] }.distinct()
    val sharedPath = if (records.isNotEmpty() && signedCount == records.size && uniqueSigned.size == 1) uniquePaths(uniqueSigned) else null
    return SignatureCoverage(
        recordsCount = records.size,
        signedCount = signedCount,
        missingCount = records.size - signedCount,
        sharedPath = sharedPath
    )
}

private fun uniquePaths(paths: List<String>): String? = paths.singleOrNull()

class InspectionPdfGenerator(private val context: Context) {

    companion object {
        internal const val MAX_CACHED_PDFS = 10
        internal const val PDF_CACHE_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    }

    /**
     * Downscales during decode so peak memory is a small thumbnail rather than the
     * full-resolution signature. OutOfMemoryError is caught explicitly — it is an
     * Error, not an Exception, and previously crashed the whole export.
     */
    private fun decodeSignature(path: String): android.graphics.Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val targetWidth = 110 * 2
        val targetHeight = 40 * 2
        var sample = 1
        while (bounds.outWidth / sample > targetWidth || bounds.outHeight / sample > targetHeight) {
            sample *= 2
        }
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Exception) {
        null
    }

    private fun ellipsizeTag(tag: String, maxChars: Int): String {
        return if (tag.length <= maxChars) tag else tag.take(maxChars - 1) + "\u2026"
    }

    fun generateReport(
        profile: InspectorProfile?,
        itemsWithRecords: List<Pair<EquipmentItem, InspectionRecord>>
    ): File {
        val document = PdfDocument()
        try {
            val pageWidth = 612
            val pageHeight = 792
            var pageNumber = 1

            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val shortDateFormat = SimpleDateFormat("MM/dd/yy", Locale.US)
            val generatedDateStr = dateFormat.format(Date())

            var pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
            var page = document.startPage(pageInfo)
            var canvas = page.canvas

            val paint = Paint().apply { isAntiAlias = true }

            fun drawHeader(c: android.graphics.Canvas, pNum: Int) {
                // Header Top Bar
                paint.color = Color.rgb(15, 23, 42) // Slate 900
                c.drawRect(0f, 0f, pageWidth.toFloat(), 18f, paint)

                // Document Header Title
                paint.color = Color.rgb(15, 23, 42)
                paint.textSize = 18f
                paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                val title = profile?.companyName?.takeIf { it.isNotBlank() } ?: "Commercial Safety Compliance Report"
                c.drawText(title, 40f, 48f, paint)

                paint.textSize = 9.5f
                paint.typeface = Typeface.DEFAULT
                paint.color = Color.DKGRAY
                val inspector = profile?.inspectorName?.takeIf { it.isNotBlank() } ?: "Not recorded"
                val cert = profile?.certificationNumber?.takeIf { it.isNotBlank() } ?: "N/A"
                c.drawText("Inspector: $inspector  |  Cert #: $cert", 40f, 65f, paint)
                c.drawText("Generated: $generatedDateStr  |  Page $pNum", 40f, 79f, paint)

                // Table Header Bar
                paint.color = Color.rgb(241, 245, 249) // Slate 100
                c.drawRect(40f, 96f, 572f, 116f, paint)

                paint.color = Color.BLACK
                paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                paint.textSize = 8.5f

                c.drawText("TAG ID", 48f, 110f, paint)
                c.drawText("LOCATION", 120f, 110f, paint)
                c.drawText("EQUIPMENT TYPE", 260f, 110f, paint)
                c.drawText("STATUS", 420f, 110f, paint)
                c.drawText("SIGNED", 470f, 110f, paint)
                c.drawText("DATE", 520f, 110f, paint)

                paint.strokeWidth = 1f
                paint.color = Color.rgb(203, 213, 225)
                c.drawLine(40f, 116f, 572f, 116f, paint)
            }

            drawHeader(canvas, pageNumber)

            var currentY = 122f

            itemsWithRecords.forEachIndexed { index, (equipment, record) ->
                if (currentY + 20f > 660f) {
                    document.finishPage(page)
                    pageNumber++
                    pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
                    page = document.startPage(pageInfo)
                    canvas = page.canvas
                    drawHeader(canvas, pageNumber)
                    currentY = 122f
                }

                currentY += 20f

                // Alternate row background
                if (index % 2 == 1) {
                    paint.color = Color.rgb(248, 250, 252)
                    canvas.drawRect(40f, currentY - 14f, 572f, currentY + 6f, paint)
                }

                paint.typeface = Typeface.DEFAULT
                paint.textSize = 8.5f
                paint.color = Color.rgb(30, 41, 59)
                canvas.drawText(ellipsizeTag(equipment.tagId, 12), 48f, currentY, paint)
                canvas.drawText(equipment.locationDescription.take(22), 120f, currentY, paint)
                canvas.drawText(equipment.equipmentType.take(24), 260f, currentY, paint)

                if (record.overallStatus.equals("PASSED", ignoreCase = true)) {
                    paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    paint.color = Color.rgb(21, 128, 61) // Emerald Green
                    canvas.drawText("PASSED", 420f, currentY, paint)
                } else {
                    paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    paint.color = Color.rgb(220, 38, 38) // Crimson Red
                    canvas.drawText("DEFICIENT", 420f, currentY, paint)
                }

                paint.typeface = Typeface.DEFAULT
                paint.color = Color.GRAY
                // Per-item signature truth: never present one record's signature as if it
                // covered every row. Imported records have no local signature file.
                val hasSigFile = record.signaturePath.isNotBlank() && File(record.signaturePath).exists()
                paint.textSize = 7.5f
                canvas.drawText(if (hasSigFile) "YES" else "NO", 470f, currentY, paint)
                paint.textSize = 8.5f
                canvas.drawText(shortDateFormat.format(Date(record.timestamp)), 520f, currentY, paint)
            }

            // Draw Summary and Signature Block at Footer
            paint.color = Color.rgb(226, 232, 240)
            paint.strokeWidth = 1f
            canvas.drawLine(40f, 690f, 572f, 690f, paint)

            val passedCount = itemsWithRecords.count { it.second.overallStatus.equals("PASSED", ignoreCase = true) }
            val deficientCount = itemsWithRecords.count { it.second.overallStatus.equals("DEFICIENT", ignoreCase = true) }

            paint.textSize = 8.5f
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            paint.color = Color.DKGRAY
            canvas.drawText("Total Items Inspected: ${itemsWithRecords.size}   |   Passed: $passedCount   |   Deficient: $deficientCount", 40f, 706f, paint)

            paint.typeface = Typeface.DEFAULT
            paint.textSize = 7.5f
            paint.color = Color.GRAY
            // NFPA 10 covers portable extinguishers only; these reports also cover AEDs,
            // eyewash stations, fire doors and emergency lighting. Do not print a specific
            // standard as a blanket certification for every equipment type.
            canvas.drawText("Recorded against applicable life-safety inspection protocols and local ordinances.", 40f, 720f, paint)

            // Draw signature only when truthful: a single record, or every row shares the same
            // signature file. Mixed/missing signatures print an explicit note instead of
            // misleadingly labelling one record's signature as the technician signature.
            val coverage = signatureCoverage(itemsWithRecords.map { it.second }) { path -> File(path).exists() }
            val drawableSigPath = when {
                itemsWithRecords.size == 1 && coverage.signedCount == 1 ->
                    itemsWithRecords.first().second.signaturePath
                coverage.allSignedWithSameFile -> coverage.sharedPath
                else -> null
            }
            var sigBitmap: android.graphics.Bitmap? = null
            var scaledSig: android.graphics.Bitmap? = null
            if (!drawableSigPath.isNullOrBlank()) {
                try {
                    sigBitmap = decodeSignature(drawableSigPath)
                    if (sigBitmap != null) {
                        scaledSig = android.graphics.Bitmap.createScaledBitmap(sigBitmap, 110, 40, true)
                        canvas.drawBitmap(scaledSig, 450f, 715f, null)
                    }
                } catch (_: OutOfMemoryError) {
                } catch (_: Exception) {
                }
            }
            paint.textSize = 8f
            paint.color = Color.DKGRAY
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (scaledSig != null) {
                val label = if (itemsWithRecords.size == 1) "Technician Signature" else "Technician Signature (shared)"
                canvas.drawText(label, 450f, 765f, paint)
            } else if (coverage.noSignaturesRecorded) {
                canvas.drawText("Signature Not Recorded", 450f, 765f, paint)
            } else {
                paint.textSize = 7f
                canvas.drawText("Signatures recorded per item", 450f, 758f, paint)
                canvas.drawText("(${coverage.signedCount}/${coverage.recordsCount} signed)", 450f, 768f, paint)
            }

            document.finishPage(page)

            // Recycle bitmaps only after the page has been finished.
            if (scaledSig != null && scaledSig != sigBitmap) {
                scaledSig.recycle()
            }
            sigBitmap?.recycle()

            val pdfDir = File(context.cacheDir, "pdf").apply { mkdirs() }
            CachePruner.prune(pdfDir, MAX_CACHED_PDFS, PDF_CACHE_MAX_AGE_MS)
            val outputFile = File(pdfDir, "InspectionReport_${System.currentTimeMillis()}.pdf")
            val tempFile = File(pdfDir, "${outputFile.name}.tmp")
            try {
                FileOutputStream(tempFile).use { out ->
                    document.writeTo(out)
                }
                // Only publish a complete file; a failed write must not leave a truncated
                // PDF that the UI then offers to share as a valid report.
                if (!tempFile.renameTo(outputFile)) {
                    tempFile.copyTo(outputFile, overwrite = true)
                }
            } finally {
                tempFile.delete()
            }

            return outputFile
        } finally {
            document.close()
        }
    }

    /**
     * Generates a single-asset certified inspection & audit log document.
     * Contains asset identification, location, assigned checklist protocol,
     * assigned review schedule, and full chronological inspection history with
     * timestamp, checks breakdown, defect notes, and digital technician signature.
     */
    fun generateSingleAssetReport(
        profile: InspectorProfile?,
        equipment: EquipmentItem,
        inspections: List<InspectionRecord>
    ): File {
        val document = PdfDocument()
        try {
            val pageWidth = 612
            val pageHeight = 792
            var pageNumber = 1

            val dateTimeFormat = SimpleDateFormat("MMMM dd, yyyy • hh:mm a", Locale.US)
            val generatedDateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

            var pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
            var page = document.startPage(pageInfo)
            var canvas = page.canvas

            val paint = Paint().apply { isAntiAlias = true }

            fun drawSingleAssetHeader(c: android.graphics.Canvas, pNum: Int) {
                // Header Top Bar
                paint.color = Color.rgb(15, 23, 42) // Slate 900
                c.drawRect(0f, 0f, pageWidth.toFloat(), 18f, paint)

                // Header Title
                paint.color = Color.rgb(15, 23, 42)
                paint.textSize = 18f
                paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                val title = profile?.companyName?.takeIf { it.isNotBlank() } ?: "Life-Safety Equipment Audit Record"
                c.drawText(title, 40f, 48f, paint)

                paint.textSize = 9.5f
                paint.typeface = Typeface.DEFAULT
                paint.color = Color.DKGRAY
                val inspector = profile?.inspectorName?.takeIf { it.isNotBlank() } ?: "Not recorded"
                val cert = profile?.certificationNumber?.takeIf { it.isNotBlank() } ?: "N/A"
                c.drawText("Inspector: $inspector  |  Cert #: $cert", 40f, 65f, paint)
                c.drawText("Generated: $generatedDateStr  |  Page $pNum", 40f, 79f, paint)

                paint.strokeWidth = 1f
                paint.color = Color.rgb(203, 213, 225)
                c.drawLine(40f, 90f, 572f, 90f, paint)
            }

            drawSingleAssetHeader(canvas, pageNumber)

            // Asset Overview Card Box
            paint.color = Color.rgb(241, 245, 249) // Slate 100
            canvas.drawRoundRect(40f, 98f, 572f, 185f, 8f, 8f, paint)

            // Tag ID badge
            paint.color = Color.rgb(15, 23, 42)
            paint.textSize = 14f
            paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            canvas.drawText("TAG ID: ${ellipsizeTag(equipment.tagId, 24)}", 52f, 118f, paint)

            paint.color = Color.rgb(234, 88, 12) // Safety Orange
            paint.textSize = 10f
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("EQUIPMENT: ${equipment.equipmentType}", 240f, 118f, paint)

            paint.color = Color.DKGRAY
            paint.textSize = 9f
            paint.typeface = Typeface.DEFAULT
            canvas.drawText("Location: ${equipment.locationDescription}", 52f, 136f, paint)
            canvas.drawText("Serial #: ${equipment.serialNumber.ifBlank { "N/A" }}   |   Install Date: ${equipment.installDate ?: "N/A"}", 52f, 150f, paint)

            val protocolName = equipment.assignedChecklist.ifBlank {
                ChecklistRegistry.getChecklistForType(equipment.equipmentType).categoryName
            }
            val freq = equipment.reviewFrequency.ifBlank { "Monthly" }
            val nextReview = equipment.assignedReviewDate.ifBlank { "Scheduled" }
            val reviewTime = equipment.assignedReviewTime.ifBlank { "09:00 AM" }

            paint.color = Color.rgb(30, 41, 59)
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("Assigned Protocol: $protocolName", 52f, 166f, paint)
            canvas.drawText("Review Frequency: $freq   |   Next Review: $nextReview • $reviewTime", 52f, 178f, paint)

            // Logs Section Header
            paint.color = Color.rgb(15, 23, 42)
            paint.textSize = 12f
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("CHRONOLOGICAL INSPECTION LOGS & SIGNED RECORDS", 40f, 210f, paint)

            paint.color = Color.GRAY
            paint.textSize = 8.5f
            paint.typeface = Typeface.DEFAULT
            canvas.drawText("Total Recorded Audits: ${inspections.size}", 40f, 222f, paint)

            var currentY = 230f
            val protocol = ChecklistRegistry.getChecklistByName(protocolName)

            val pageBitmaps = mutableListOf<android.graphics.Bitmap>()

            if (inspections.isEmpty()) {
                paint.color = Color.DKGRAY
                paint.textSize = 10f
                canvas.drawText("No inspection records logged yet for this asset.", 40f, 260f, paint)
            } else {
                inspections.forEachIndexed { index, record ->
                    if (currentY + 92f > 660f) {
                        document.finishPage(page)
                        // Recycle bitmaps only after the page has been finished.
                        pageBitmaps.forEach { it.recycle() }
                        pageBitmaps.clear()
                        pageNumber++
                        pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
                        page = document.startPage(pageInfo)
                        canvas = page.canvas
                        drawSingleAssetHeader(canvas, pageNumber)
                        currentY = 105f
                    }

                    val isPassed = record.overallStatus.equals("PASSED", ignoreCase = true)

                    // Entry Box
                    paint.color = if (index % 2 == 0) Color.rgb(248, 250, 252) else Color.WHITE
                    canvas.drawRoundRect(40f, currentY, 572f, currentY + 84f, 6f, 6f, paint)

                    paint.color = Color.rgb(226, 232, 240)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1f
                    canvas.drawRoundRect(40f, currentY, 572f, currentY + 84f, 6f, 6f, paint)
                    paint.style = Paint.Style.FILL

                    // Left Accent Indicator
                    paint.color = if (isPassed) Color.rgb(21, 128, 61) else Color.rgb(220, 38, 38)
                    canvas.drawRect(40f, currentY, 46f, currentY + 84f, paint)

                    // Date Time & Status
                    paint.textSize = 9.5f
                    paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    paint.color = Color.rgb(15, 23, 42)
                    canvas.drawText("Date & Time: ${dateTimeFormat.format(Date(record.timestamp))}", 54f, currentY + 16f, paint)

                    paint.color = if (isPassed) Color.rgb(21, 128, 61) else Color.rgb(220, 38, 38)
                    canvas.drawText(if (isPassed) "PASSED" else "DEFICIENT", 410f, currentY + 16f, paint)

                    // Checklist summary
                    paint.color = Color.DKGRAY
                    paint.typeface = Typeface.DEFAULT
                    paint.textSize = 8f
                    // Derive the count from the recorded check flags. The previous literal
                    // "5/5" claimed every check passed even when the stored flags disagreed.
                    val checkFlags = listOf(
                        record.isPressureOk,
                        record.isHoseIntact,
                        record.isPinSealed,
                        record.isSignagePresent,
                        record.isAccessUnobstructed
                    )
                    val passedChecks = checkFlags.count { it }
                    val checksSummary = when {
                        isPassed && passedChecks == checkFlags.size ->
                            "\u2713 $passedChecks/${checkFlags.size} ${protocol.categoryName} checks verified and compliant"
                        isPassed ->
                            "\u2713 $passedChecks/${checkFlags.size} checks recorded; overall status PASSED \u2014 review checklist details"
                        else -> "\u26A0 Deficiencies identified during verification checklist"
                    }
                    canvas.drawText(checksSummary, 54f, currentY + 32f, paint)

                    // Notes: up to 3 wrapped lines inside the entry box; an ellipsis marks
                    // any text that still does not fit so deficiency notes are never cut silently.
                    val notesText = record.notes?.takeIf { it.isNotBlank() } ?: "Regular periodic inspection recorded."
                    val noteLines = wrapAndEllipsize("Notes: $notesText", maxChars = 84, maxLines = 3)
                    noteLines.forEachIndexed { lineIndex, line ->
                        canvas.drawText(line, 54f, currentY + 46f + lineIndex * 10f, paint)
                    }

                    // Draw Technician Signature for each log (explicit "Not recorded" otherwise)
                    val sigPath = record.signaturePath
                    var drewSignature = false
                    if (sigPath.isNotBlank() && File(sigPath).exists()) {
                        try {
                            val sigBitmap = decodeSignature(sigPath)
                            if (sigBitmap != null) {
                                val scaledSig = android.graphics.Bitmap.createScaledBitmap(sigBitmap, 90, 32, true)
                                canvas.drawBitmap(scaledSig, 470f, currentY + 28f, null)
                                drewSignature = true
                                pageBitmaps.add(scaledSig)
                                if (scaledSig != sigBitmap) {
                                    pageBitmaps.add(sigBitmap)
                                } else {
                                    // avoid double-recycle; scaledSig already added
                                }
                            }
                        } catch (_: OutOfMemoryError) {
                        } catch (_: Exception) {
                        }
                    }
                    paint.textSize = 7.5f
                    paint.color = Color.GRAY
                    canvas.drawText(
                        if (drewSignature) "Technician Signature" else "Signature Not Recorded",
                        458f,
                        currentY + 70f,
                        paint
                    )

                    currentY += 92f
                }
            }

            // Draw Footer
            paint.color = Color.rgb(226, 232, 240)
            paint.strokeWidth = 1f
            canvas.drawLine(40f, 750f, 572f, 750f, paint)

            paint.typeface = Typeface.DEFAULT
            paint.textSize = 7.5f
            paint.color = Color.GRAY
            // Neutral attribution: SafetyLog records inspections, it does not certify compliance.
            canvas.drawText("Inspection record generated by SafetyLog. Retain as part of your local inspection history.", 40f, 765f, paint)

            document.finishPage(page)
            // Recycle bitmaps only after the page has been finished.
            pageBitmaps.forEach { it.recycle() }
            pageBitmaps.clear()

            val pdfDir = File(context.cacheDir, "pdf").apply { mkdirs() }
            CachePruner.prune(pdfDir, MAX_CACHED_PDFS, PDF_CACHE_MAX_AGE_MS)
            val outputFile = File(pdfDir, "SafetyLog_${sanitizePdfFileNamePart(equipment.tagId)}_AuditRecord_${System.currentTimeMillis()}.pdf")
            val tempFile = File(pdfDir, "${outputFile.name}.tmp")
            try {
                FileOutputStream(tempFile).use { out ->
                    document.writeTo(out)
                }
                if (!tempFile.renameTo(outputFile)) {
                    tempFile.copyTo(outputFile, overwrite = true)
                }
            } finally {
                tempFile.delete()
            }

            return outputFile
        } finally {
            document.close()
        }
    }
}
