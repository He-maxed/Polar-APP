package com.example.ui.screens

import android.graphics.Paint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.filled.LastPage
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.Size
import com.example.data.GapRecordEntity
import com.example.dsp.BeatClassifier
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.ui.DetailedEcgViewState
import com.example.ui.components.HeartRateTrendChart
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalBlue
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DetailStripView(
    viewState: DetailedEcgViewState,
    signal: FloatArray,
    beatAnnotations: List<BeatAnnotation>,
    hrHistory: List<Pair<Long, Int>>,
    sessionTimestamp: String,
    sessionDuration: String,
    onLocateExtrasystoles: () -> Unit,
    onLocateMultiples: () -> Unit,
    onAdjustGain: (Boolean) -> Unit,
    onAdjustVerticalOffset: (Boolean) -> Unit,
    onZoomTemporal: (Boolean) -> Unit,
    onStepCouplet: (Int) -> Unit,
    onSeekTimestamp: (Long) -> Unit,
    onStepTime: (Float) -> Unit,
    onSelectHrZoom: (Int) -> Unit,
    onSetSixRowMode: (Boolean) -> Unit = {},
    sampleTimestamps: LongArray = LongArray(0),
    gaps: List<GapRecordEntity> = emptyList(),
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    if (onBack != null) {
        BackHandler(onBack = onBack)
    }
    val scrollState = rememberScrollState()
    val isSixRowMode = viewState.isSixRowMode

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(clinicalColors().bg)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Navigation Bar and Session Duration Badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Analysis Overview",
                            tint = clinicalColors().textPrimary
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                Text(
                    text = "Full-Length ECG Strip",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().textPrimary
                )
            }

            // Date & Session Duration Badge
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(palette.border.copy(alpha = 0.4f))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "$sessionTimestamp · $sessionDuration",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = clinicalColors().textPrimary
                )
            }
        }

        // Heart Rate Trend Chart with 1h-48h Zoom
        HeartRateTrendChart(
            hrPoints = hrHistory,
            sessionStartTimeMs = viewState.sessionStartTimeMs,
            sessionEndTimeMs = viewState.sessionEndTimeMs,
            currentCursorTimeMs = viewState.centerTimeMs,
            windowDurationSeconds = viewState.windowDurationSeconds,
            selectedZoomMinutes = viewState.hrChartZoomMinutes,
            onSelectZoomMinutes = onSelectHrZoom,
            onSeekTimestamp = onSeekTimestamp,
            modifier = Modifier.testTag("hr_trend_chart")
        )

        // Main ECG Plot Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Event Header & Window Time
                val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                val windowCenterStr = if (viewState.centerTimeMs > 0) timeFmt.format(Date(viewState.centerTimeMs)) else ""

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.Start
                ) {
                    Text(
                        text = viewState.currentEventDescription,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (windowCenterStr.isNotEmpty()) {
                            "Window: $windowCenterStr (±${(viewState.windowDurationSeconds / 2).toInt()}s)"
                        } else {
                            "Window: N/A"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MedicalTeal
                    )
                }

                // View Mode Selector (Single Window vs 6-Row Panel 10s x 6)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = !isSixRowMode,
                        onClick = { onSetSixRowMode(false) },
                        label = { Text("Single Window", fontSize = 11.sp, fontWeight = if (!isSixRowMode) FontWeight.Bold else FontWeight.Normal) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MedicalTeal,
                            selectedLabelColor = Color.White
                        ),
                        modifier = Modifier
                            .height(32.dp)
                            .testTag("chip_view_single")
                    )
                    FilterChip(
                        selected = isSixRowMode,
                        onClick = { onSetSixRowMode(true) },
                        label = { Text("6-Row Panel (10s x 6 = 60s)", fontSize = 11.sp, fontWeight = if (isSixRowMode) FontWeight.Bold else FontWeight.Normal) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MedicalTeal,
                            selectedLabelColor = Color.White
                        ),
                        modifier = Modifier
                            .height(32.dp)
                            .testTag("chip_view_6row")
                    )
                }

                var visibleBeatTypes by remember {
                    mutableStateOf(setOf(BeatType.VEB, BeatType.SVEB, BeatType.NORMAL))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        BeatType.VEB to MedicalRed,
                        BeatType.SVEB to Color(0xFFFFA000),
                        BeatType.NORMAL to MedicalGreen
                    ).forEach { (bType, color) ->
                        val isSel = visibleBeatTypes.contains(bType)
                        FilterChip(
                            selected = isSel,
                            onClick = {
                                visibleBeatTypes = if (isSel) visibleBeatTypes - bType else visibleBeatTypes + bType
                            },
                            label = { Text(bType.code, fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = color,
                                selectedLabelColor = Color.White
                            ),
                            modifier = Modifier.height(24.dp)
                        )
                    }
                }

                val activeAnnotationsFiltered = beatAnnotations.filter { visibleBeatTypes.contains(it.beatType) }

                Spacer(modifier = Modifier.height(8.dp))

                // ECG Canvas with real beat annotations & accurate timing
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isSixRowMode) 320.dp else 210.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(clinicalColors().paperBg)
                        .border(1.dp, palette.border, RoundedCornerShape(18.dp))
                ) {
                    if (isSixRowMode) {
                        EcgSixRowStripCanvas(
                            signal = signal,
                            sampleTimestamps = sampleTimestamps,
                            gaps = gaps,
                            annotations = activeAnnotationsFiltered,
                            centerTimeMs = viewState.centerTimeMs,
                            gainMmPerMv = viewState.gainMmPerMv,
                            verticalOffsetMv = viewState.verticalOffsetMv
                        )
                    } else {
                        EcgStripCanvas(
                            signal = signal,
                            sampleTimestamps = sampleTimestamps,
                            gaps = gaps,
                            annotations = activeAnnotationsFiltered,
                            windowStartMs = viewState.windowStartMs,
                            windowEndMs = viewState.windowEndMs,
                            gainMmPerMv = viewState.gainMmPerMv,
                            verticalOffsetMv = viewState.verticalOffsetMv
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Timeline Scrubber Slider normalized 0f..1f to preserve millisecond accuracy
                if (viewState.sessionEndTimeMs > viewState.sessionStartTimeMs) {
                    val totalSpanMs = (viewState.sessionEndTimeMs - viewState.sessionStartTimeMs).coerceAtLeast(1L)
                    val progress = ((viewState.centerTimeMs - viewState.sessionStartTimeMs).toDouble() / totalSpanMs.toDouble())
                        .toFloat()
                        .coerceIn(0f, 1f)

                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = timeFmt.format(Date(viewState.sessionStartTimeMs)),
                                fontSize = 10.sp,
                                color = clinicalColors().textSecondary
                            )
                            Text(
                                text = "Scrub Timeline (${String.format("%.1f%%", progress * 100f)})",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = clinicalColors().strongText
                            )
                            Text(
                                text = timeFmt.format(Date(viewState.sessionEndTimeMs)),
                                fontSize = 10.sp,
                                color = clinicalColors().textSecondary
                            )
                        }
                        Slider(
                            value = progress,
                            onValueChange = { norm ->
                                val targetMs = viewState.sessionStartTimeMs + (norm.coerceIn(0f, 1f).toDouble() * totalSpanMs).toLong()
                                onSeekTimestamp(targetMs)
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = MedicalTeal,
                                activeTrackColor = MedicalTeal,
                                inactiveTrackColor = palette.border
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .testTag("slider_timeline")
                        )
                    }
                }
            }
        }

        // Stepper Navigation Controls (Fast rewind, Step, Jump to Latest)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ControlKeyButton(
                icon = Icons.Default.FirstPage,
                label = "Start",
                onClick = { onSeekTimestamp(viewState.sessionStartTimeMs) },
                testTag = "btn_nav_start",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.FastRewind,
                label = "-30s",
                onClick = { onStepTime(-30f) },
                testTag = "btn_nav_prev_30",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.ChevronLeft,
                label = "-5s",
                onClick = { onStepTime(-5f) },
                testTag = "btn_nav_prev_5",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.ChevronRight,
                label = "+5s",
                onClick = { onStepTime(5f) },
                testTag = "btn_nav_next_5",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.FastForward,
                label = "+30s",
                onClick = { onStepTime(30f) },
                testTag = "btn_nav_next_30",
                modifier = Modifier.weight(1f)
            )
        }

        // Search & Locating Action Buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ActionTileButton(
                icon = Icons.Default.Search,
                label = "Locate\nExtrasystoles",
                tint = MedicalBlue,
                onClick = onLocateExtrasystoles,
                testTag = "btn_locate_extrasystoles",
                modifier = Modifier.weight(1f)
            )
            ActionTileButton(
                icon = Icons.Default.FilterList,
                label = "Multiples\n(Couplets)",
                tint = MedicalOrange,
                onClick = onLocateMultiples,
                testTag = "btn_locate_multiples",
                modifier = Modifier.weight(1f)
            )
            ActionTileButton(
                icon = Icons.Default.ShowChart,
                label = "Window Zoom\n(±3s - ±10s)",
                tint = MedicalTeal,
                onClick = { onZoomTemporal(false) },
                testTag = "btn_ecg_signal",
                modifier = Modifier.weight(1f)
            )
        }

        // AMPLITUDE Controls
        Text(
            text = "AMPLITUDE & SENSITIVITY",
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = clinicalColors().textSecondary,
            letterSpacing = 1.sp
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ControlKeyButton(
                icon = Icons.Default.UnfoldLess,
                label = "Gain -",
                onClick = { onAdjustGain(false) },
                testTag = "btn_amp_contract",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.UnfoldMore,
                label = "Gain +",
                onClick = { onAdjustGain(true) },
                testTag = "btn_amp_expand",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.ArrowUpward,
                label = "Base Up",
                onClick = { onAdjustVerticalOffset(true) },
                testTag = "btn_amp_up",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.ArrowDownward,
                label = "Base Down",
                onClick = { onAdjustVerticalOffset(false) },
                testTag = "btn_amp_down",
                modifier = Modifier.weight(1f)
            )
        }

        // TEMPORAL ZOOM Controls
        Text(
            text = "TIME SCALE ZOOM",
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = clinicalColors().textSecondary,
            letterSpacing = 1.sp
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ControlKeyButton(
                icon = Icons.Default.ZoomIn,
                label = "Zoom In (Time)",
                onClick = { onZoomTemporal(true) },
                testTag = "btn_temp_zoomin",
                modifier = Modifier.weight(1f)
            )
            ControlKeyButton(
                icon = Icons.Default.ZoomOut,
                label = "Zoom Out (Time)",
                onClick = { onZoomTemporal(false) },
                testTag = "btn_temp_zoomout",
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ActionTileButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .height(78.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(clinicalColors().surface)
            .border(1.5.dp, tint.copy(alpha = 0.8f), RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(8.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            lineHeight = 13.sp
        )
    }
}

@Composable
private fun ControlKeyButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String = "",
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(palette.subtleBg)
            .clickable { onClick() }
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = clinicalColors().strongText,
            modifier = Modifier.size(18.dp)
        )
        if (label.isNotEmpty()) {
            Text(
                text = label,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = clinicalColors().strongText
            )
        }
    }
}

/**
 * Accurate ECG Strip Canvas.
 * Renders real calibrated ECG traces, real R-peak beat markers (VEB = Red, SVEB = Amber, Normal = Green),
 * and calibrated X-axis time ticks.
 */
@Composable
private fun EcgStripCanvas(
    signal: FloatArray,
    sampleTimestamps: LongArray,
    gaps: List<GapRecordEntity>,
    annotations: List<BeatAnnotation>,
    windowStartMs: Long,
    windowEndMs: Long,
    gainMmPerMv: Float,
    verticalOffsetMv: Float
) {
    val palette = clinicalColors()
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val leftMargin = 38f
        val bottomMargin = 24f
        val plotW = w - leftMargin - 10f
        val plotH = h - bottomMargin - 10f

        // Draw Holter Paper ECG Grid (5mm major, 1mm minor)
        val pxPerMm = 4.2f
        val xGridStep = pxPerMm * 5f
        val yGridStep = pxPerMm * 5f

        // Major grid lines
        var gx = leftMargin
        while (gx <= w - 10f) {
            drawLine(
                color = palette.paperGridMinor,
                start = Offset(gx, 10f),
                end = Offset(gx, 10f + plotH),
                strokeWidth = 0.75f
            )
            gx += xGridStep
        }

        var gy = 10f
        while (gy <= 10f + plotH) {
            drawLine(
                color = palette.paperGridMinor,
                start = Offset(leftMargin, gy),
                end = Offset(w - 10f, gy),
                strokeWidth = 0.75f
            )
            gy += yGridStep
        }

        // Y-axis ticks and scale (-1.0 to +2.0 mV)
        val mvMin = -1.0f
        val mvMax = 2.0f
        val mvRange = mvMax - mvMin

        val paint = Paint().apply {
            color = android.graphics.Color.DKGRAY
            textSize = 22f
            isAntiAlias = true
        }

        val ySteps = listOf(-1.0f, -0.5f, 0.0f, 0.5f, 1.0f, 1.5f, 2.0f)
        for (v in ySteps) {
            val normY = (v - mvMin) / mvRange
            val yPos = (10f + plotH) - (normY * plotH)
            drawContext.canvas.nativeCanvas.drawText(
                String.format(Locale.US, "%.1f", v),
                4f,
                yPos + 7f,
                paint
            )
        }

        // mV label
        drawContext.canvas.nativeCanvas.drawText("mV", 4f, 22f, paint)

        // Plot Gap Bands & ECG Trace using real sample timestamps when available
        val spanMs = (windowEndMs - windowStartMs).coerceAtLeast(1000L)
        if (windowEndMs > windowStartMs && gaps.isNotEmpty()) {
            val gapLabelPaint = Paint().apply {
                color = android.graphics.Color.rgb(180, 95, 0)
                textSize = 18f
                isFakeBoldText = true
                isAntiAlias = true
            }
            for (g in gaps) {
                val gs = g.startTimestampMs.coerceAtLeast(windowStartMs)
                val ge = g.endTimestampMs.coerceAtMost(windowEndMs)
                if (ge <= gs) continue
                val x1 = leftMargin + ((gs - windowStartMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f) * plotW
                val x2 = leftMargin + ((ge - windowStartMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f) * plotW
                val bandW = (x2 - x1).coerceAtLeast(2f)
                drawRect(
                    color = MedicalOrange.copy(alpha = 0.16f),
                    topLeft = Offset(x1, 10f),
                    size = Size(bandW, plotH)
                )
                if (bandW >= 34f) {
                    drawContext.canvas.nativeCanvas.drawText(
                        "GAP",
                        x1 + (bandW - 32f) / 2f,
                        10f + plotH * 0.5f,
                        gapLabelPaint
                    )
                }
            }
        }

        if (signal.isNotEmpty()) {
            val nSamples = signal.size
            val hasRealTimestamps = sampleTimestamps.size == nSamples && windowEndMs > windowStartMs
            val ecgPath = Path()
            var started = false

            for (i in 0 until nSamples) {
                val x = if (hasRealTimestamps) {
                    leftMargin + (((sampleTimestamps[i] - windowStartMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f)) * plotW
                } else {
                    leftMargin + (i.toFloat() / (nSamples - 1).coerceAtLeast(1).toFloat()) * plotW
                }
                val mv = (signal[i] * (gainMmPerMv / 10.0f)) + verticalOffsetMv
                val normY = (mv - mvMin) / mvRange
                val y = (10f + plotH) - (normY * plotH).coerceIn(0f, plotH)

                val isGapBreak = hasRealTimestamps && i > 0 && (
                    sampleTimestamps[i] - sampleTimestamps[i - 1] >= BeatClassifier.GAP_THRESHOLD_MS ||
                        gaps.any { sampleTimestamps[i - 1] <= it.startTimestampMs && sampleTimestamps[i] >= it.endTimestampMs }
                    )

                if (!started || isGapBreak) {
                    ecgPath.moveTo(x, y)
                    started = true
                } else {
                    ecgPath.lineTo(x, y)
                }
            }

            drawPath(
                path = ecgPath,
                color = MedicalTeal,
                style = Stroke(width = 2.2f)
            )

            // Draw Accurate Detected Beat Marker Dots (V, S, N)
            annotations.forEach { ann ->
                val frac = (ann.timestampMs - windowStartMs).toFloat() / spanMs.toFloat()
                if (frac in 0.02f..0.98f) {
                    val dotX = leftMargin + frac * plotW
                    val dotY = 10f + 16f

                    val dotColor = when (ann.beatType) {
                        BeatType.VEB -> MedicalRed
                        BeatType.SVEB -> Color(0xFFFFA000)
                        BeatType.NORMAL -> MedicalGreen
                        else -> MedicalTeal
                    }

                    drawCircle(
                        color = dotColor,
                        radius = 5.5f,
                        center = Offset(dotX, dotY)
                    )

                    val dotTagPaint = Paint().apply {
                        color = when (ann.beatType) {
                            BeatType.VEB -> android.graphics.Color.RED
                            BeatType.SVEB -> android.graphics.Color.rgb(240, 140, 0)
                            else -> android.graphics.Color.rgb(0, 140, 60)
                        }
                        textSize = 20f
                        isFakeBoldText = true
                        isAntiAlias = true
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        ann.beatType.code,
                        dotX - 6f,
                        dotY - 12f,
                        dotTagPaint
                    )
                }
            }

            // Calibrated X-axis Timestamps across visible window only when real timestamps exist
            if (windowStartMs > 0L && windowEndMs > windowStartMs) {
                val numTicks = 5
                val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                for (i in 0 until numTicks) {
                    val frac = i.toFloat() / (numTicks - 1).toFloat()
                    val tickTimeMs = windowStartMs + (frac * spanMs).toLong()
                    val lbl = timeFmt.format(Date(tickTimeMs))
                    val x = leftMargin + frac * plotW - 28f
                    drawContext.canvas.nativeCanvas.drawText(
                        lbl,
                        x.coerceAtLeast(leftMargin),
                        h - 4f,
                        paint
                    )
                }
            }
        } else {
            val emptyPaint = Paint().apply {
                color = android.graphics.Color.rgb(96, 112, 128)
                textSize = 24f
                isAntiAlias = true
            }
            drawContext.canvas.nativeCanvas.drawText(
                "N/A — No real ECG strip recorded from Polar H10",
                leftMargin + 12f,
                10f + plotH * 0.5f,
                emptyPaint
            )
        }
    }
}

/**
 * 6-Row Panel ECG Canvas (10s x 6 rows = 60s total).
 * Displays target event snippet in Row 3 (middle) with 2 prior rows (prior 20s) and 3 subsequent rows (next 30s).
 */
@Composable
private fun EcgSixRowStripCanvas(
    signal: FloatArray,
    sampleTimestamps: LongArray,
    gaps: List<GapRecordEntity>,
    annotations: List<BeatAnnotation>,
    centerTimeMs: Long,
    gainMmPerMv: Float,
    verticalOffsetMv: Float
) {
    val palette = clinicalColors()
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val numRows = 6
        val rowHeight = h / numRows.toFloat()
        val leftMargin = 38f
        val plotW = w - leftMargin - 10f

        val textPaint = Paint().apply {
            color = android.graphics.Color.DKGRAY
            textSize = 18f
            isAntiAlias = true
        }

        val rowDurationMs = 10000L // 10s per row
        val panelStartMs = centerTimeMs - 20000L // Row 1 & 2 prior 20s, Row 3 center

        val nSamples = signal.size

        if (nSamples <= 0) {
            val emptyPaint = Paint().apply {
                color = android.graphics.Color.rgb(96, 112, 128)
                textSize = 24f
                isAntiAlias = true
            }
            drawContext.canvas.nativeCanvas.drawText(
                "N/A — No real ECG strip recorded from Polar H10",
                leftMargin + 12f,
                h * 0.5f,
                emptyPaint
            )
            return@Canvas
        }

        for (r in 0 until numRows) {
            val rowTop = r * rowHeight
            val rowMidY = rowTop + rowHeight / 2f
            val rStartMs = panelStartMs + r * rowDurationMs
            val rEndMs = rStartMs + rowDurationMs

            // Baseline for row
            drawLine(
                color = palette.paperGridMinor,
                start = Offset(leftMargin, rowMidY),
                end = Offset(w - 10f, rowMidY),
                strokeWidth = 0.8f
            )

            // Row Divider
            if (r > 0) {
                drawLine(
                    color = palette.border,
                    start = Offset(0f, rowTop),
                    end = Offset(w, rowTop),
                    strokeWidth = 1f
                )
            }

            // Row Label
            val labelStr = when (r) {
                2 -> "TARGET EVENT"
                0, 1 -> "-${(2 - r) * 10}s"
                else -> "+${(r - 2) * 10}s"
            }
            drawContext.canvas.nativeCanvas.drawText(labelStr, 4f, rowMidY - 6f, textPaint)

            // Shade any overlapping gaps in this 10s row
            if (gaps.isNotEmpty()) {
                val gapLabelPaint = Paint().apply {
                    color = android.graphics.Color.rgb(180, 95, 0)
                    textSize = 14f
                    isFakeBoldText = true
                    isAntiAlias = true
                }
                for (g in gaps) {
                    val gs = g.startTimestampMs.coerceAtLeast(rStartMs)
                    val ge = g.endTimestampMs.coerceAtMost(rEndMs)
                    if (ge <= gs) continue
                    val x1 = leftMargin + ((gs - rStartMs).toFloat() / rowDurationMs.toFloat()).coerceIn(0f, 1f) * plotW
                    val x2 = leftMargin + ((ge - rStartMs).toFloat() / rowDurationMs.toFloat()).coerceIn(0f, 1f) * plotW
                    val bandW = (x2 - x1).coerceAtLeast(2f)
                    drawRect(
                        color = MedicalOrange.copy(alpha = 0.16f),
                        topLeft = Offset(x1, rowTop + 1f),
                        size = Size(bandW, rowHeight - 2f)
                    )
                    if (bandW >= 28f) {
                        drawContext.canvas.nativeCanvas.drawText("GAP", x1 + 4f, rowMidY + 5f, gapLabelPaint)
                    }
                }
            }

            // Draw ECG trace slice for row using real sample timestamps when available
            val ecgPath = Path()
            var started = false
            val hasRealTimestamps = sampleTimestamps.size == nSamples

            if (hasRealTimestamps) {
                var prevTs = -1L
                for (i in 0 until nSamples) {
                    val ts = sampleTimestamps[i]
                    if (ts < rStartMs || ts > rEndMs) continue
                    val frac = (ts - rStartMs).toFloat() / rowDurationMs.toFloat()
                    val x = leftMargin + frac.coerceIn(0f, 1f) * plotW
                    val mv = (signal[i] * (gainMmPerMv / 10.0f)) + verticalOffsetMv
                    val normY = (mv - (-1.0f)) / 3.0f
                    val y = rowTop + rowHeight - (normY * rowHeight).coerceIn(2f, rowHeight - 2f)
                    val isGapBreak = prevTs > 0L && (ts - prevTs >= BeatClassifier.GAP_THRESHOLD_MS)
                    if (!started || isGapBreak) {
                        ecgPath.moveTo(x, y)
                        started = true
                    } else {
                        ecgPath.lineTo(x, y)
                    }
                    prevTs = ts
                }
            } else {
                val rowSampleStart = ((r * 10f / 60f) * nSamples).toInt().coerceIn(0, nSamples)
                val rowSampleEnd = (((r + 1) * 10f / 60f) * nSamples).toInt().coerceIn(0, nSamples)
                for (i in rowSampleStart until rowSampleEnd) {
                    val frac = (i - rowSampleStart).toFloat() / (rowSampleEnd - rowSampleStart).coerceAtLeast(1).toFloat()
                    val x = leftMargin + frac * plotW
                    val mv = (signal[i] * (gainMmPerMv / 10.0f)) + verticalOffsetMv
                    val normY = (mv - (-1.0f)) / 3.0f
                    val y = rowTop + rowHeight - (normY * rowHeight).coerceIn(2f, rowHeight - 2f)

                    if (!started) {
                        ecgPath.moveTo(x, y)
                        started = true
                    } else {
                        ecgPath.lineTo(x, y)
                    }
                }
            }

            drawPath(
                path = ecgPath,
                color = if (r == 2) MedicalRed else MedicalTeal,
                style = Stroke(width = 1.8f)
            )

            // Draw beat annotation markers (V, S, N) for row
            val rowAnns = annotations.filter { it.timestampMs in rStartMs..rEndMs }
            rowAnns.forEach { ann ->
                val frac = (ann.timestampMs - rStartMs).toFloat() / rowDurationMs.toFloat()
                if (frac in 0.01f..0.99f) {
                    val dotX = leftMargin + frac * plotW
                    val dotY = rowTop + 14f

                    val dotColor = when (ann.beatType) {
                        BeatType.VEB -> MedicalRed
                        BeatType.SVEB -> Color(0xFFFFA000)
                        BeatType.NORMAL -> MedicalGreen
                        else -> MedicalTeal
                    }

                    drawCircle(color = dotColor, radius = 4.5f, center = Offset(dotX, dotY))

                    val dotTagPaint = Paint().apply {
                        color = when (ann.beatType) {
                            BeatType.VEB -> android.graphics.Color.RED
                            BeatType.SVEB -> android.graphics.Color.rgb(240, 140, 0)
                            else -> android.graphics.Color.rgb(0, 140, 60)
                        }
                        textSize = 16f
                        isFakeBoldText = true
                        isAntiAlias = true
                    }
                    drawContext.canvas.nativeCanvas.drawText(ann.beatType.code, dotX - 5f, dotY - 6f, dotTagPaint)
                }
            }
        }
    }
}
