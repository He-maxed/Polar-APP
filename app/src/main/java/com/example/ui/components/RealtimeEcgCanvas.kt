package com.example.ui.components

import android.graphics.Paint
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.TableRows
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.ClinicalPalette
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalTeal
import com.example.AppPreferences
import java.util.Locale
import kotlin.math.roundToInt

enum class EcgDisplayMode(val label: String) {
    SINGLE_SWEEP("Single Sweep"),
    MULTI_ROW_60S("60s (6 Rows)")
}

enum class EcgTimeScale(val label: String, val windowSeconds: Float, val speedMmPerSec: Float) {
    SPEED_12_5("12.5 mm/s", 10.0f, 12.5f),
    SPEED_25("25 mm/s", 5.0f, 25.0f),
    SPEED_50("50 mm/s", 2.5f, 50.0f)
}

enum class EcgVoltageScale(val label: String, val gainFactor: Float) {
    GAIN_5("0.5x", 0.5f),
    GAIN_10("1.0x", 1.0f),
    GAIN_20("2.0x", 2.0f)
}

/**
 * High-Performance Clinical Canvas ECG Stream Renderer.
 * Keeps the main trace uncluttered; calipers, gain, sweep speed, and layout mode
 * are tucked inside a collapsible "Tools" panel.
 */
@Composable
fun RealtimeEcgCanvas(
    buffer: FloatArray,
    sampleRateHz: Float = 130f,
    heartRateBpm: Int = 0,
    isPaused: Boolean = false,
    isSignalLive: Boolean = true,
    staleSeconds: Long = 0L,
    onTogglePause: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val palette = clinicalColors()

    // All Tools settings are persisted so the live monitor always keeps the setting
    // chosen once (e.g. 60s (6 Rows)), across tab switches and app restarts.
    var displayMode by remember { mutableStateOf(AppPreferences.getMonitorDisplayMode(context)) }
    var selectedTimeScale by remember { mutableStateOf(AppPreferences.getMonitorTimeScale(context)) }
    var selectedVoltageScale by remember { mutableStateOf(AppPreferences.getMonitorVoltageScale(context)) }
    var toolsExpanded by remember { mutableStateOf(false) }
    var calipersEnabled by remember { mutableStateOf(AppPreferences.isMonitorCalipersEnabled(context)) }
    var caliperX by remember { mutableFloatStateOf(-1f) }
    var caliperY by remember { mutableFloatStateOf(-1f) }

    fun setDisplayMode(mode: EcgDisplayMode) {
        displayMode = mode
        AppPreferences.setMonitorDisplayMode(context, mode)
    }

    fun setTimeScale(scale: EcgTimeScale) {
        selectedTimeScale = scale
        AppPreferences.setMonitorTimeScale(context, scale)
    }

    fun setVoltageScale(scale: EcgVoltageScale) {
        selectedVoltageScale = scale
        AppPreferences.setMonitorVoltageScale(context, scale)
    }

    fun setCalipersEnabled(enabled: Boolean) {
        calipersEnabled = enabled
        AppPreferences.setMonitorCalipersEnabled(context, enabled)
    }

    val waveformPath = remember { Path() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Minimal Canvas Header: Lead Label + Collapsible "Tools" Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Live Single-Lead ECG",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = "130 Hz • ${selectedTimeScale.label} • ${selectedVoltageScale.label}",
                    fontSize = 11.sp,
                    color = palette.textSecondary
                )
            }

            OutlinedButton(
                onClick = { toolsExpanded = !toolsExpanded },
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (toolsExpanded || calipersEnabled) MedicalTeal else palette.border),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("btn_monitor_tools")
            ) {
                Icon(
                    imageVector = Icons.Default.Build,
                    contentDescription = "ECG Tools",
                    tint = if (toolsExpanded || calipersEnabled) MedicalTeal else palette.textPrimary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Tools",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (toolsExpanded || calipersEnabled) MedicalTeal else palette.textPrimary
                )
                Spacer(modifier = Modifier.width(2.dp))
                Icon(
                    imageVector = if (toolsExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = if (toolsExpanded || calipersEnabled) MedicalTeal else palette.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Explicit stale-signal warning so a frozen buffer is never mistaken for live streaming
        if (!isSignalLive && buffer.isNotEmpty()) {
            val ageText = when {
                staleSeconds >= 3600L -> "${staleSeconds / 3600L}h ${(staleSeconds % 3600L) / 60L}m ago"
                staleSeconds >= 60L -> "${staleSeconds / 60L}m ${staleSeconds % 60L}s ago"
                staleSeconds > 0L -> "${staleSeconds}s ago"
                else -> "paused"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(com.example.ui.theme.MedicalOrange.copy(alpha = 0.14f))
                    .border(1.dp, com.example.ui.theme.MedicalOrange.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("banner_ecg_frozen_stale"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "NO LIVE ECG — Showing frozen buffer ($ageText)",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = com.example.ui.theme.MedicalOrange
                )
            }
        }

        // Main Drawing Canvas
        val canvasHeight = if (displayMode == EcgDisplayMode.MULTI_ROW_60S) 320.dp else 250.dp
        val interactiveCalipers = calipersEnabled && displayMode == EcgDisplayMode.SINGLE_SWEEP

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeight)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.paperBg)
                .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                .pointerInput(interactiveCalipers, isPaused) {
                    if (interactiveCalipers) {
                        detectDragGestures { change, _ ->
                            caliperX = change.position.x
                            caliperY = change.position.y
                        }
                    }
                }
                .pointerInput(interactiveCalipers, isPaused) {
                    if (interactiveCalipers) {
                        detectTapGestures { offset ->
                            caliperX = offset.x
                            caliperY = offset.y
                        }
                    }
                }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("realtime_ecg_canvas")
            ) {
                val w = size.width
                val h = size.height

                drawClinicalGrid(w, h, palette)

                if (buffer.isEmpty()) {
                    val emptyPaint = Paint().apply {
                        color = if (palette.isDark) android.graphics.Color.rgb(224, 230, 237) else android.graphics.Color.GRAY
                        textSize = 26f
                        isAntiAlias = true
                        textAlign = Paint.Align.CENTER
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        "Awaiting live ECG stream from Polar H10",
                        w / 2f,
                        h / 2f + 8f,
                        emptyPaint
                    )
                } else if (displayMode == EcgDisplayMode.MULTI_ROW_60S) {
                    val numRows = 6
                    val rowHeight = h / numRows.toFloat()
                    val samplesPerRow = (10f * sampleRateHz).toInt()
                    val totalRequired = numRows * samplesPerRow
                    val bufferLen = buffer.size

                    val textPaint = Paint().apply {
                        color = if (palette.isDark) android.graphics.Color.rgb(224, 230, 237) else android.graphics.Color.DKGRAY
                        textSize = 18f
                        isAntiAlias = true
                    }

                    for (r in 0 until numRows) {
                        val rowTop = r * rowHeight
                        val rowMidY = rowTop + rowHeight / 2f
                        val timeOffsetSec = (numRows - 1 - r) * 10

                        drawLine(
                            color = palette.paperGridMajor,
                            start = Offset(0f, rowMidY),
                            end = Offset(w, rowMidY),
                            strokeWidth = 0.8f
                        )

                        if (r > 0) {
                            drawLine(
                                color = palette.border,
                                start = Offset(0f, rowTop),
                                end = Offset(w, rowTop),
                                strokeWidth = 1f
                            )
                        }

                        val tag = if (timeOffsetSec == 0) "LIVE" else "-${timeOffsetSec}s"
                        drawContext.canvas.nativeCanvas.drawText(tag, 6f, rowMidY - 8f, textPaint)

                        val calX = 42f
                        val calW = 14f
                        val calH = (rowHeight * 0.35f) * selectedVoltageScale.gainFactor
                        val calPath = Path().apply {
                            moveTo(calX, rowMidY)
                            lineTo(calX + 2f, rowMidY)
                            lineTo(calX + 2f, rowMidY - calH)
                            lineTo(calX + calW - 2f, rowMidY - calH)
                            lineTo(calX + calW - 2f, rowMidY)
                            lineTo(calX + calW, rowMidY)
                        }
                        drawPath(path = calPath, color = palette.textSecondary, style = Stroke(width = 1.5f))

                        val startPlotX = calX + calW + 6f
                        val plotWidth = w - startPlotX - 6f
                        val stepX = plotWidth / samplesPerRow.toFloat()
                        val scaleY = (rowHeight * 0.40f) * selectedVoltageScale.gainFactor

                        waveformPath.reset()
                        var rowStarted = false

                        for (s in 0 until samplesPerRow) {
                            val globalPanelIdx = r * samplesPerRow + s
                            val bufIdx = bufferLen - totalRequired + globalPanelIdx
                            if (bufIdx in buffer.indices) {
                                val mv = buffer[bufIdx]
                                val px = startPlotX + s * stepX
                                val py = (rowMidY - (mv * scaleY)).coerceIn(rowTop + 2f, rowTop + rowHeight - 2f)
                                if (!rowStarted) {
                                    waveformPath.moveTo(px, py)
                                    rowStarted = true
                                } else {
                                    waveformPath.lineTo(px, py)
                                }
                            }
                        }

                        if (rowStarted) {
                            drawPath(
                                path = waveformPath,
                                color = if (r == numRows - 1) MedicalTeal else palette.paperTrace,
                                style = Stroke(width = 1.8f)
                            )
                        }
                    }
                } else {
                    val midY = h / 2f
                    drawLine(
                        color = palette.paperGridMajor,
                        start = Offset(0f, midY),
                        end = Offset(w, midY),
                        strokeWidth = 1.0f
                    )

                    val calStartX = 18f
                    val calWidth = 24f
                    val calStepHeight = 36f * selectedVoltageScale.gainFactor
                    val calPath = Path().apply {
                        moveTo(calStartX, midY)
                        lineTo(calStartX + 4f, midY)
                        lineTo(calStartX + 4f, midY - calStepHeight)
                        lineTo(calStartX + calWidth - 4f, midY - calStepHeight)
                        lineTo(calStartX + calWidth - 4f, midY)
                        lineTo(calStartX + calWidth, midY)
                    }
                    drawPath(path = calPath, color = palette.textSecondary, style = Stroke(width = 2.0f))

                    waveformPath.reset()
                    val totalBufferSamples = buffer.size
                    val windowCapacity = (selectedTimeScale.windowSeconds * sampleRateHz).roundToInt().coerceAtLeast(1)
                    val visibleCount = totalBufferSamples.coerceAtMost(windowCapacity)
                    val startIndex = (totalBufferSamples - visibleCount).coerceAtLeast(0)
                    val startX = calStartX + calWidth + 10f
                    val pixelStep = (w - startX) / windowCapacity.toFloat()
                    val xOffsetSlots = windowCapacity - visibleCount
                    val baseScaleY = (h / 3.2f) * selectedVoltageScale.gainFactor

                    var started = false
                    for (i in 0 until visibleCount) {
                        val rawMv = buffer[startIndex + i]
                        val x = startX + ((xOffsetSlots + i) * pixelStep)
                        val y = midY - (rawMv * baseScaleY)
                        if (!started) {
                            waveformPath.moveTo(x, y.coerceIn(4f, h - 4f))
                            started = true
                        } else {
                            waveformPath.lineTo(x, y.coerceIn(4f, h - 4f))
                        }
                    }

                    if (started) {
                        drawPath(path = waveformPath, color = palette.paperTrace, style = Stroke(width = 2.2f))
                    }

                    if (calipersEnabled && caliperX >= 0f && caliperY >= 0f) {
                        drawCaliperCrosshair(caliperX, caliperY, w, h, midY, selectedVoltageScale.gainFactor)
                    }
                }
            }

            // Top-left live status badge
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0xCC263238))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isPaused) "FROZEN" else "LIVE",
                    color = if (isPaused) Color(0xFFFFD54F) else MedicalGreen,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                if (calipersEnabled) {
                    Text(text = "•", color = Color.Gray, fontSize = 10.sp)
                    Text(
                        text = "CALIPERS",
                        color = Color(0xFFFFD54F),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Bottom-right Freeze / Resume Button (full 48.dp touch target)
            IconButton(
                onClick = onTogglePause,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .testTag("btn_realtime_pause")
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (isPaused) MedicalTeal else Color(0xDD37474F)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = if (isPaused) "Resume ECG Stream" else "Freeze ECG Stream",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // Collapsible "Tools" Drawer: Calipers, Gain, Sweep Speed, Display Mode
        AnimatedVisibility(
            visible = toolsExpanded,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardBg)
                    .border(BorderStroke(1.dp, palette.border), RoundedCornerShape(10.dp))
                    .padding(12.dp)
                    .testTag("panel_monitor_tools"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Sweep Speed
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Sweep Speed",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.strongText
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        EcgTimeScale.entries.forEach { scale ->
                            FilterChip(
                                selected = selectedTimeScale == scale,
                                onClick = { setTimeScale(scale) },
                                label = { Text(scale.label, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MedicalTeal,
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier.testTag("chip_sweep_${scale.name}")
                            )
                        }
                    }
                }

                // Gain
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Gain",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.strongText
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        EcgVoltageScale.entries.forEach { voltage ->
                            FilterChip(
                                selected = selectedVoltageScale == voltage,
                                onClick = { setVoltageScale(voltage) },
                                label = { Text(voltage.label, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Color(0xFF37474F),
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier.testTag("chip_gain_${voltage.name}")
                            )
                        }
                    }
                }

                HorizontalDivider(color = palette.border.copy(alpha = 0.7f))

                // Layout & Calipers
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = calipersEnabled,
                        onClick = {
                            val next = !calipersEnabled
                            setCalipersEnabled(next)
                            if (!next) {
                                caliperX = -1f
                                caliperY = -1f
                            } else if (displayMode == EcgDisplayMode.MULTI_ROW_60S) {
                                setDisplayMode(EcgDisplayMode.SINGLE_SWEEP)
                            }
                        },
                        label = { Text("Calipers", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Straighten,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = palette.strongSurface,
                            selectedLabelColor = Color.White,
                            selectedLeadingIconColor = Color.White
                        ),
                        modifier = Modifier.testTag("btn_toggle_calipers")
                    )

                    FilterChip(
                        selected = displayMode == EcgDisplayMode.SINGLE_SWEEP,
                        onClick = { setDisplayMode(EcgDisplayMode.SINGLE_SWEEP) },
                        label = { Text("Single Sweep", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Timeline,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MedicalTeal,
                            selectedLabelColor = Color.White,
                            selectedLeadingIconColor = Color.White
                        ),
                        modifier = Modifier.testTag("chip_mode_sweep")
                    )

                    FilterChip(
                        selected = displayMode == EcgDisplayMode.MULTI_ROW_60S,
                        onClick = {
                            setDisplayMode(EcgDisplayMode.MULTI_ROW_60S)
                            setCalipersEnabled(false)
                        },
                        label = { Text("60s (6 Rows)", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.TableRows,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MedicalTeal,
                            selectedLabelColor = Color.White,
                            selectedLeadingIconColor = Color.White
                        ),
                        modifier = Modifier.testTag("chip_mode_60s")
                    )
                }

                if (calipersEnabled) {
                    Text(
                        text = if (!isPaused) {
                            "Freeze the trace or tap/drag on Single Sweep to place caliper crosshair (approximate mV)."
                        } else {
                            "Tap or drag anywhere on the trace to move caliper crosshair (approximate mV)."
                        },
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawClinicalGrid(width: Float, height: Float, palette: ClinicalPalette) {
    val pxPerMm = 4.2f
    val minorStep = pxPerMm * 1f
    val majorStep = pxPerMm * 5f

    val minorGridColor = palette.paperGridMinor
    val majorGridColor = palette.paperGridMajor

    var x = 0f
    while (x <= width) {
        val isMajor = (x / majorStep).roundToInt() * majorStep == x
        drawLine(
            color = if (isMajor) majorGridColor else minorGridColor,
            start = Offset(x, 0f),
            end = Offset(x, height),
            strokeWidth = if (isMajor) 0.8f else 0.4f
        )
        x += minorStep
    }

    var y = 0f
    while (y <= height) {
        val isMajor = (y / majorStep).roundToInt() * majorStep == y
        drawLine(
            color = if (isMajor) majorGridColor else minorGridColor,
            start = Offset(0f, y),
            end = Offset(width, y),
            strokeWidth = if (isMajor) 0.8f else 0.4f
        )
        y += minorStep
    }
}

private fun DrawScope.drawCaliperCrosshair(
    cx: Float,
    cy: Float,
    width: Float,
    height: Float,
    midY: Float,
    gainFactor: Float
) {
    val caliperColor = Color(0xFFE65100)

    drawLine(
        color = caliperColor,
        start = Offset(cx, 0f),
        end = Offset(cx, height),
        strokeWidth = 1.4f
    )

    drawLine(
        color = caliperColor,
        start = Offset(0f, cy),
        end = Offset(width, cy),
        strokeWidth = 1.4f
    )

    drawCircle(color = caliperColor, radius = 5f, center = Offset(cx, cy))

    val measuredMv = (midY - cy) / ((height / 3.2f) * gainFactor)
    val paint = Paint().apply {
        color = android.graphics.Color.rgb(230, 81, 0)
        textSize = 22f
        isFakeBoldText = true
        isAntiAlias = true
    }

    drawContext.canvas.nativeCanvas.drawText(
        String.format(Locale.US, "%.2f mV", measuredMv),
        (cx + 10f).coerceAtMost(width - 96f),
        (cy - 10f).coerceAtLeast(24f),
        paint
    )
}
