package com.safetylog.app.ui.components

import android.graphics.Bitmap
import android.graphics.Matrix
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
    val hasExistingSignature = !existingSignaturePath.isNullOrBlank()
    LaunchedEffect(existingSignaturePath) {
        if (existingSignaturePath.isNullOrBlank()) isConfirmed = false
    }
    val isCaptured = isConfirmed || hasExistingSignature
    var drawTrigger by remember { mutableLongStateOf(0L) }
    var canvasSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }

    val isDark = LocalIsDarkTheme.current
    val padBg = if (isDark) DarkSurfaceCard else Color(0xFFF8FAFC)
    val inkColor = if (isDark) Color.White else Color(0xFF0F172A)
    val guideColor = if (isDark) Slate400 else Slate500

    fun saveDrawnBitmap() {
        if (paths.isEmpty()) return
        // Snapshot the mutable drawing state on the composition/pointer thread. The IO
        // worker below then renders from stable copies instead of live Compose Paths.
        val pathSnapshot = paths.map { android.graphics.Path(it.asAndroidPath()) }
        val capturedWidth = canvasSize.width
        val capturedHeight = canvasSize.height
        coroutineScope.launch {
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
            if (signatureFile != null) {
                isConfirmed = true
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSignatureCaptured(signatureFile.absolutePath)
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
                modifier = Modifier.fillMaxWidth().weight(1f),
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
                        paths.clear()
                        drawTrigger++
                        isConfirmed = false
                        onSignatureCaptured("")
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
                    onClick = { saveDrawnBitmap() },
                    enabled = paths.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = StatusPassed),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Signature", fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
