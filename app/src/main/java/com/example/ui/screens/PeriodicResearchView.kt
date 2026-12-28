package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.filled.Air
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.DirectionsRun
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.HolterReportSummary
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
import com.example.ui.AnalysisSourceMode
import com.example.ui.AppTab
import com.example.ui.DetailedEcgViewState
import com.example.ui.components.HeartRateTrendChart
import com.example.ui.components.StSegmentChart
import com.example.ui.theme.ClinicalBg
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalBlue
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalNavy
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.SvebBlueBg
import com.example.ui.theme.SvebBlueText
import com.example.ui.theme.TotalGrayBg
import com.example.ui.theme.TotalGrayText
import com.example.ui.theme.VebPinkBg
import com.example.ui.theme.VebPinkText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PeriodicResearchView(
    svebCount: Int,
    vebCount: Int,
    totalExtrasystoles: Int,
    extrapolationPerDay: Int,
    sessionTimestamp: String,
    sessionDuration: String,
    rhythmEvents: List<RhythmEvent>,
    capturedSnapshotCount: Int = 0,
    holterReport: HolterReportSummary? = null,
    analysisSourceMode: AnalysisSourceMode = AnalysisSourceMode.CURRENT_SESSION,
    hrHistory: List<Pair<Long, Int>> = emptyList(),
    stHistory: List<StSegmentPoint> = emptyList(),
    stEvents: List<RhythmEvent> = emptyList(),
    signalQuality: SignalQualityStatus = SignalQualityStatus(),
    detailViewState: DetailedEcgViewState = DetailedEcgViewState(),
    onNavigateTab: (AppTab) -> Unit,
    onSearchFromBeginning: () -> Unit,
    onJumpToSnippet: (Long) -> Unit,
    onSelectSourceMode: (AnalysisSourceMode) -> Unit = {},
    onSelectHrZoom: (Int) -> Unit = {},
    onSeekTimestamp: (Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    var showDiagnosisCard by remember { mutableStateOf(true) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ClinicalBg)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Analysis Source Mode Selector (Current Session vs Saved Recording)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = analysisSourceMode == AnalysisSourceMode.CURRENT_SESSION,
                onClick = { onSelectSourceMode(AnalysisSourceMode.CURRENT_SESSION) },
                label = { Text("Current Session", fontSize = 12.sp, fontWeight = FontWeight.Bold) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MedicalTeal,
                    selectedLabelColor = Color.White
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("chip_source_current")
            )
            FilterChip(
                selected = analysisSourceMode == AnalysisSourceMode.SAVED_RECORDING,
                onClick = { onNavigateTab(AppTab.SAVED_RECORDINGS) },
                label = { Text("Saved Recordings", fontSize = 12.sp, fontWeight = FontWeight.Bold) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MedicalNavy,
                    selectedLabelColor = Color.White
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("chip_source_saved")
            )
        }

        // Logical Clinical Sub-Navigation: Holter Report & Captured Snapshots
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { onNavigateTab(AppTab.HOLTER_REPORT) },
                colors = ButtonDefaults.buttonColors(containerColor = MedicalNavy),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("btn_open_holter_report")
            ) {
                Icon(Icons.Default.Assessment, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Holter Report", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }

            OutlinedButton(
                onClick = { onNavigateTab(AppTab.ARRHYTHMIA_SNAPSHOTS) },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalRed),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("btn_open_snapshots")
            ) {
                Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Leads ($capturedSnapshotCount)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Main Periodic Research Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MedicalTeal.copy(alpha = 0.10f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.ShowChart,
                        contentDescription = null,
                        tint = MedicalTeal,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Periodic Research",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = MedicalTeal
                    )
                }

                Text(
                    text = "SVEB (PAC / Supraventricular) · VEB (PVC / Ventricular)",
                    fontSize = 12.sp,
                    color = ClinicalTextSecondary,
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = "Analyzed Session: $sessionTimestamp",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ClinicalTextPrimary
                )

                Text(
                    text = "Duration: $sessionDuration",
                    fontSize = 12.sp,
                    color = ClinicalTextSecondary
                )

                val qualityColor = when (signalQuality.state) {
                    SignalQualityState.POOR_SKIN_CONTACT -> MedicalRed
                    SignalQualityState.MOTION_ARTIFACT -> MedicalOrange
                    SignalQualityState.GOOD_CONTACT -> MedicalGreen
                    SignalQualityState.UNKNOWN -> ClinicalTextSecondary
                }
                Text(
                    text = if (signalQuality.state == SignalQualityState.UNKNOWN) {
                        "Lead Quality: Data unavailable"
                    } else {
                        String.format(
                            Locale.US,
                            "Lead Quality: %.0f%% Clean • %d Contact-Loss • %d Artifact",
                            signalQuality.cleanSignalPercent,
                            signalQuality.leadOffEpisodes,
                            signalQuality.artifactEpisodes
                        )
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = qualityColor
                )

                val hasAnalyzedData = sessionTimestamp != "N/A" ||
                    totalExtrasystoles > 0 ||
                    (holterReport?.totalBeats ?: 0) > 0 ||
                    rhythmEvents.isNotEmpty() ||
                    hrHistory.isNotEmpty()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatPillBox(
                        label = "SVEB (PAC)",
                        value = if (hasAnalyzedData) svebCount.toString() else "-",
                        bgColor = SvebBlueBg,
                        textColor = SvebBlueText,
                        modifier = Modifier.weight(1f)
                    )
                    StatPillBox(
                        label = "VEB (PVC)",
                        value = if (hasAnalyzedData) vebCount.toString() else "-",
                        bgColor = VebPinkBg,
                        textColor = VebPinkText,
                        modifier = Modifier.weight(1f)
                    )
                    StatPillBox(
                        label = "Total",
                        value = if (hasAnalyzedData) totalExtrasystoles.toString() else "-",
                        bgColor = TotalGrayBg,
                        textColor = TotalGrayText,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SvebBlueBg)
                        .border(1.dp, MedicalBlue.copy(alpha = 0.2f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.CalendarToday,
                            contentDescription = null,
                            tint = MedicalBlue,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Extrapolated 24h Burden:",
                            fontSize = 12.sp,
                            color = ClinicalTextSecondary
                        )
                    }
                    val hasSufficientForExtrap = hasAnalyzedData && (holterReport?.durationSeconds ?: 0L) >= 60L
                    Text(
                        text = if (hasSufficientForExtrap) "$extrapolationPerDay / 24h" else "Data unavailable",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = SvebBlueText
                    )
                }

                Button(
                    onClick = { onNavigateTab(AppTab.ECG_STRIP) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("btn_inspect_full_strip"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.ShowChart,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Inspect Full-Length ECG Strip",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // Heart Rate Trend Chart
        HeartRateTrendChart(
            hrPoints = hrHistory,
            sessionStartTimeMs = detailViewState.sessionStartTimeMs,
            sessionEndTimeMs = detailViewState.sessionEndTimeMs,
            currentCursorTimeMs = detailViewState.centerTimeMs,
            windowDurationSeconds = detailViewState.windowDurationSeconds,
            selectedZoomMinutes = detailViewState.hrChartZoomMinutes,
            onSelectZoomMinutes = onSelectHrZoom,
            onSeekTimestamp = onSeekTimestamp,
            modifier = Modifier.testTag("main_hr_trend_chart")
        )

        // Dedicated ST-Segment Trend Chart (strictly separated from arrhythmia metrics)
        StSegmentChart(
            stPoints = stHistory,
            stEvents = stEvents
        )

        // Sub-Feature Navigation Buttons: Wave analysis, HRV, Physical Activity & Diagnostic report
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onNavigateTab(AppTab.WAVES) },
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("btn_wave_analysis"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.BarChart,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Waves",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                OutlinedButton(
                    onClick = { onNavigateTab(AppTab.HRV) },
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("btn_hrv_analysis"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Air,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "HRV Metrics",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                OutlinedButton(
                    onClick = { onNavigateTab(AppTab.ACTIVITY) },
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("btn_activity_analysis"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.DirectionsRun,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Activity",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = { showDiagnosisCard = !showDiagnosisCard },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_diagnostic"),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = if (showDiagnosisCard) MedicalTeal else ClinicalTextSecondary
                )
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.MedicalServices,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (showDiagnosisCard) "Hide Real Clinical Findings" else "Show Real Clinical Findings",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Detected Arrhythmias & Rhythm Events Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.MedicalServices,
                        contentDescription = null,
                        tint = MedicalRed,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Detected Arrhythmias & Rhythm Events",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = ClinicalTextPrimary
                    )
                }

                val arrhythmiaTypes = remember { RhythmEventType.entries.filter { it.isArrhythmia } }
                val arrhythmiaEvents = remember(rhythmEvents) { rhythmEvents.filter { it.type.isArrhythmia } }

                var selectedTypes by remember {
                    mutableStateOf(arrhythmiaTypes.toSet())
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    arrhythmiaTypes.forEach { type ->
                        val isSel = selectedTypes.contains(type)
                        FilterChip(
                            selected = isSel,
                            onClick = {
                                selectedTypes = if (isSel) selectedTypes - type else selectedTypes + type
                            },
                            label = { Text(type.title, fontSize = 11.sp, fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MedicalRed,
                                selectedLabelColor = Color.White
                            ),
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                val filteredEvents = arrhythmiaEvents.filter { selectedTypes.contains(it.type) }

                if (filteredEvents.isEmpty()) {
                    Text(
                        text = if (arrhythmiaEvents.isEmpty()) "No arrhythmias detected in this session." else "No events match the selected arrhythmia filters.",
                        fontSize = 12.sp,
                        color = ClinicalTextSecondary,
                        lineHeight = 17.sp
                    )
                } else {
                    val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                    filteredEvents.take(25).forEach { event ->
                        val startStr = timeFmt.format(Date(event.startTimestampMs))
                        val endStr = timeFmt.format(Date(event.endTimestampMs))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = ClinicalCardBg),
                            border = BorderStroke(1.dp, ClinicalBorder)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = event.type.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MedicalRed
                                    )
                                    Text(
                                        text = "$startStr - $endStr",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ClinicalTextSecondary
                                    )
                                }
                                Text(
                                    text = event.details,
                                    fontSize = 12.sp,
                                    color = ClinicalTextPrimary,
                                    lineHeight = 16.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "Duration: %.1fs", event.durationSeconds),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = ClinicalTextSecondary
                                    )
                                    OutlinedButton(
                                        onClick = { onJumpToSnippet(event.startTimestampMs) },
                                        modifier = Modifier.height(40.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal)
                                    ) {
                                        Text(
                                            text = "Jump to Strip",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Evolution of extrasystoles over time Chart Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Evolution of ectopy over time",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                Spacer(modifier = Modifier.height(8.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(130.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(ClinicalCardBg)
                        .border(1.dp, ClinicalBorder, RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    EvolutionExtrasystolesChart(rhythmEvents = rhythmEvents.filter { it.type.isArrhythmia })
                }
            }
        }

        // 100% Real Clinical Findings Card (replaces hardcoded diagnostic statement)
        if (showDiagnosisCard) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.MedicalServices,
                            contentDescription = null,
                            tint = MedicalTeal,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Electrophysiology Summary (Real Telemetry)",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = ClinicalTextPrimary
                        )
                    }

                    val findings = holterReport?.clinicalFindings
                    if (findings.isNullOrEmpty()) {
                        Text(
                            text = "No ECG beats analyzed yet. Stream Live ECG from your Polar H10 or open a saved recording to compute real rhythm findings.",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = ClinicalTextSecondary
                        )
                    } else {
                        findings.forEach { finding ->
                            Text(
                                text = "• $finding",
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = ClinicalTextPrimary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatPillBox(
    label: String,
    value: String,
    bgColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .padding(vertical = 10.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = textColor
        )
    }
}

@Composable
private fun EvolutionExtrasystolesChart(rhythmEvents: List<RhythmEvent>) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val paddingLeft = 36f
        val paddingBottom = 22f
        val paddingTop = 10f
        val plotH = (h - paddingBottom - paddingTop).coerceAtLeast(1f)
        val plotW = (w - paddingLeft).coerceAtLeast(1f)

        val gridYSteps = 4
        val labelPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.rgb(96, 112, 128)
            textSize = 20f
            isAntiAlias = true
        }
        val maxCount = rhythmEvents.size.coerceAtLeast(0)

        for (i in 0..gridYSteps) {
            val y = paddingTop + plotH * (i.toFloat() / gridYSteps)
            drawLine(
                color = Color(0xFFE2E8F0),
                start = Offset(paddingLeft, y),
                end = Offset(w, y),
                strokeWidth = 1f
            )
            if (maxCount > 0) {
                val tickVal = ((gridYSteps - i) * maxCount) / gridYSteps
                drawContext.canvas.nativeCanvas.drawText(
                    "$tickVal",
                    4f,
                    y + 7f,
                    labelPaint
                )
            }
        }

        if (rhythmEvents.isEmpty()) {
            val emptyPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(96, 112, 128)
                textSize = 24f
                isAntiAlias = true
            }
            drawContext.canvas.nativeCanvas.drawText(
                "Data unavailable — no ectopy events recorded",
                paddingLeft + 8f,
                paddingTop + plotH * 0.5f,
                emptyPaint
            )
        } else if (rhythmEvents.size == 1) {
            val cx = paddingLeft + plotW * 0.5f
            val cy = paddingTop
            drawCircle(color = MedicalTeal, radius = 6f, center = Offset(cx, cy))
            val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            drawContext.canvas.nativeCanvas.drawText(
                tf.format(Date(rhythmEvents.first().startTimestampMs)),
                paddingLeft,
                h - 4f,
                labelPaint
            )
        } else {
            val sortedEvents = rhythmEvents.sortedBy { it.startTimestampMs }
            val startMs = sortedEvents.first().startTimestampMs
            val endMs = sortedEvents.last().startTimestampMs
            val spanMs = (endMs - startMs).coerceAtLeast(1000L).toFloat()

            // True cumulative step chart of real recorded events against real timestamps
            val path = Path()
            val firstY = paddingTop + plotH
            path.moveTo(paddingLeft, firstY)

            var prevY = firstY
            sortedEvents.forEachIndexed { idx, ev ->
                val fracX = ((ev.startTimestampMs - startMs).toFloat() / spanMs).coerceIn(0f, 1f)
                val x = paddingLeft + fracX * plotW
                val cumulativeCount = idx + 1
                val fracY = (cumulativeCount.toFloat() / maxCount.toFloat()).coerceIn(0f, 1f)
                val y = paddingTop + plotH * (1f - fracY)
                path.lineTo(x, prevY)
                path.lineTo(x, y)
                prevY = y
            }
            path.lineTo(w, prevY)

            drawPath(
                path = path,
                color = MedicalTeal,
                style = Stroke(width = 2.5f)
            )

            val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val startText = tf.format(Date(startMs))
            val endText = tf.format(Date(endMs))
            drawContext.canvas.nativeCanvas.drawText(startText, paddingLeft, h - 4f, labelPaint)
            val endW = labelPaint.measureText(endText)
            drawContext.canvas.nativeCanvas.drawText(endText, (w - endW).coerceAtLeast(paddingLeft + 60f), h - 4f, labelPaint)
        }
    }
}
