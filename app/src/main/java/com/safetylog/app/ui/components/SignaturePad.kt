package com.safetylog.app.ui.components

import android.graphics.Bitmap
import android.graphics.Matrix
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.safetylog.app.ui.theme.*
import java.io.File
import java.io.FileOutputStream

@Composable
fun SignaturePad(
    onSignatureCaptured: (String) -> Unit,
    modifier: Modifier = Modifier,
    existingSignaturePath: String? = null
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()
    val paths = remember { mutableStateListOf<Path>() }
    var currentPath by remember { mutableStateOf<Path?>(null) }
    // Confirmation lives only for this composition. After process death a restored pad could
    // otherwise show "Signature Captured" while the ViewModel's signaturePath is null; the
    // ViewModel path is the single source of truth for a captured signature.
    var isConfirmed by remember { mutableStateOf(false) }
    var currentSignaturePath by remember { mutableStateOf(existingSignaturePath?.takeIf { it.isNotBlank() }) }
    val hasExistingSignature = !existingSignaturePath.isNullOrBlank()
    LaunchedEffect(existingSignaturePath) {
        // A blank path means the host cleared/started redrawing: keep currentSignaturePath so
        // the superseded file can still be deleted once a new capture succeeds.
        if (existingSignaturePath.isNullOrBlank()) {
            isConfirmed = false
        } else {
            currentSignaturePath = existingSignaturePath
        }
    }
    val isCaptured = isConfirmed || hasExistingSignature
    var drawTrigger by remember { mutableLongStateOf(0L) }
    var canvasSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    // Bumped on every new stroke / Clear so an in-flight IO save that finishes after the
    // pad was cleared or redrawn is discarded instead of resurrecting a stale signature.
    var captureGeneration by remember { mutableIntStateOf(0) }
    // Single in-flight capture: a second Save while the first IO write is pending would
    // write another file and orphan the first (only the last path is reported).
    var isSaveInFlight by remember { mutableStateOf(false) }

    val isDark = LocalIsDarkTheme.current
    val padBg = if (isDark) DarkSurfaceCard else Color(0xFFF8FAFC)
    val inkColor = if (isDark) Color.White else Color(0xFF0F172A)
    val guideColor = if (isDark) Slate400 else Slate500

    suspend fun persistDrawnBitmap(
        generation: Int,
        previousPath: String?,
        pathSnapshot: List<android.graphics.Path>,
        capturedWidth: Int,
        capturedHeight: Int
    ): SignatureCaptureOutcome {
        val signatureFile = withContext(Dispatchers.IO) {
            val bitmap = Bitmap.createBitmap(800, 300, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = android.graphics.Canvas(bitmap)
                    canvas.drawColor(android.graphics.Color.WHITE)

                    val paint = android.graphics.Paint().apply {
                        color = android.graphics.Color.BLACK
                        strokeWidth = 6f
                        style = android.graphics.Paint.Style.STROKE
                        isAntiAlias = true
                        strokeCap = android.graphics.Paint.Cap.ROUND
                        strokeJoin = android.graphics.Paint.Join.ROUND
                    }

                    // D-19: transform the path into the target bitmap's coordinate space instead
                    // of scaling the canvas. Transforming the path keeps strokeWidth uniform.
                    val scaleX = if (capturedWidth > 0) 800f / capturedWidth else 1f
                    val scaleY = if (capturedHeight > 0) 300f / capturedHeight else 1f
                    val transform = Matrix().apply { setScale(scaleX, scaleY) }
                    pathSnapshot.forEach { source ->
                        val transformed = android.graphics.Path(source).apply { transform(transform) }
                        canvas.drawPath(transformed, paint)
                        transformed.close()
                    }

                    val signatureDir = File(context.filesDir, "signatures").apply { mkdirs() }
                    val file = File(signatureDir, "sig_${System.currentTimeMillis()}.png")
                    FileOutputStream(file).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    file
            } catch (_: Exception) {
                // Failed to persist signature; do not report success.
                null
            } finally {
                bitmap.recycle()
            }
        }
        if (signatureFile == null) return SignatureCaptureOutcome.FAILED
        if (generation != captureGeneration) {
            // Cleared or redrawn while the IO save was running: this file is stale.
            withContext(Dispatchers.IO) { deleteOwnedSignatureFiles(context, listOf(signatureFile.absolutePath)) }
            return SignatureCaptureOutcome.STALE
        }
        isConfirmed = true
        currentSignaturePath = signatureFile.absolutePath
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSignatureCaptured(signatureFile.absolutePath)
        // The replaced signature file is now superseded; only one sig_*.png is kept.
        withContext(Dispatchers.IO) { deleteOwnedSignatureFiles(context, listOf(previousPath)) }
        return SignatureCaptureOutcome.SAVED
    }

    fun saveDrawnBitmap() {
        if (paths.isEmpty() || isSaveInFlight) return
        // Snapshot the mutable drawing state on the composition/pointer thread. The IO
        // worker below then renders from stable copies instead of live Compose Paths.
        val pathSnapshot = paths.map { android.graphics.Path(it.asAndroidPath()) }
        val capturedWidth = canvasSize.width
        val capturedHeight = canvasSize.height
        val generation = captureGeneration
        val previousPath = currentSignaturePath
        isSaveInFlight = true
        coroutineScope.launch {
            try {
                val outcome = persistDrawnBitmap(generation, previousPath, pathSnapshot, capturedWidth, capturedHeight)
                if (outcome == SignatureCaptureOutcome.FAILED && generation == captureGeneration) {
                    // Write failed: the drag start already cleared the host path, so restore the
                    // previous signature (its file was never deleted) and report the failure
                    // instead of silently dropping a valid signature.
                    if (!previousPath.isNullOrBlank()) {
                        isConfirmed = true
                        currentSignaturePath = previousPath
                        onSignatureCaptured(previousPath)
                    }
                    Toast.makeText(context, "Could not save signature. Please try again.", Toast.LENGTH_SHORT).show()
                }
            } finally {
                isSaveInFlight = false
            }
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Technician Digital Signature",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (isCaptured) {
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                "Signature Captured",
                                color = if (isDark) StatusPassedTextDark else StatusPassedText,
                                fontWeight = FontWeight.Bold
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (isDark) StatusPassedTextDark else StatusPassed,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = if (isDark) StatusPassedContainerDark else StatusPassedContainer
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(padBg)
                    .border(
                        width = if (isCaptured) 2.dp else 1.dp,
                        color = if (isCaptured) StatusPassed else MaterialTheme.colorScheme.outlineVariant,
                        shape = RoundedCornerShape(10.dp)
                    )
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { canvasSize = it }
                        .semantics {
                            contentDescription = "Technician signature drawing pad. Draw your signature with a finger or stylus."
                        }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    isConfirmed = false
                                    captureGeneration++
                                    // The previous capture is now superseded: clear the host's
                                    // signature path immediately so Save cannot persist the old
                                    // signature while the new stroke's async save is pending.
                                    if (!currentSignaturePath.isNullOrBlank() || !existingSignaturePath.isNullOrBlank()) {
                                        onSignatureCaptured("")
                                    }
                                    val path = Path().apply { moveTo(offset.x, offset.y) }
                                    currentPath = path
                                    paths.add(path)
                                    drawTrigger++
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    currentPath?.lineTo(change.position.x, change.position.y)
                                    drawTrigger++
                                },
                                onDragEnd = {
                                    currentPath = null
                                    drawTrigger++
                                    saveDrawnBitmap()
                                }
                            )
                        }
                ) {
                    @Suppress("UNUSED_VARIABLE")
                    val trigger = drawTrigger
                    paths.forEach { path ->
                        drawPath(
                            path = path,
                            color = inkColor,
                            style = Stroke(width = 4.dp.toPx())
                        )
                    }
                }

                if (paths.isEmpty() && !isCaptured) {
                    Text(
                        text = "Sign here with finger or stylus",
                        style = MaterialTheme.typography.bodyMedium,
                        color = guideColor,
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else if (paths.isEmpty() && isCaptured) {
                    Text(
                        text = "Signature Saved",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = StatusPassed,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        captureGeneration++
                        val clearedPath = currentSignaturePath
                        currentSignaturePath = null
                        paths.clear()
                        drawTrigger++
                        isConfirmed = false
                        onSignatureCaptured("")
                        coroutineScope.launch {
                            withContext(Dispatchers.IO) { deleteOwnedSignatureFiles(context, listOf(clearedPath)) }
                        }
                    },
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    enabled = paths.isNotEmpty() || isCaptured,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Clear,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Clear", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                Button(
                    onClick = { if (!isSaveInFlight) saveDrawnBitmap() },
                    enabled = paths.isNotEmpty() && !isSaveInFlight,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusPassed),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (isSaveInFlight) "Saving…" else "Save Signature",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private enum class SignatureCaptureOutcome { SAVED, STALE, FAILED }

/**
 * Deletes superseded signature files, but only files that actually live in this app's
 * private `files/signatures` directory (sig_*.png) so an arbitrary path is never removed.
 */
internal fun deleteOwnedSignatureFiles(context: android.content.Context, paths: List<String?>) {
    val signaturesDir = try {
        File(context.filesDir, "signatures").canonicalFile
    } catch (_: Exception) {
        return
    }
    paths.forEach { path ->
        if (path.isNullOrBlank()) return@forEach
        try {
            val file = File(path).canonicalFile
            if (file.parentFile == signaturesDir && file.name.startsWith("sig_") && file.name.endsWith(".png")) {
                file.delete()
            }
        } catch (_: Exception) {
            // Best-effort cleanup; a failed delete leaves a harmless orphan file.
        }
    }
}
