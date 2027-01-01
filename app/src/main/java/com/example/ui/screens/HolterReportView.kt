package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dsp.SleepSummary
import com.example.model.ArrhythmiaSnapshot
import com.example.model.HolterReportSummary
import com.example.model.SymptomEntry
import com.example.ui.components.ArrhythmiaSnapshotInspectorDialog
import com.example.ui.components.HeartRateTrendChart
import com.example.ui.components.SleepSummaryCard
import com.example.ui.components.StSegmentChart
import com.example.ui.components.SymptomEditorDialog
import com.example.ui.components.SymptomRowCard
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
fun HolterReportView(
    report: HolterReportSummary?,
    onRebuildReport: () -> Unit,
    onExportFullHolterPdf: () -> Unit,
    onSaveFullHolterPdf: () -> Unit,
    onExportEdf: () -> Unit = {},
    sleepSummary: SleepSummary? = null,
    onExportSnapshotPdf: (ArrhythmiaSnapshot) -> Unit,
    onSaveSnapshotPdf: (ArrhythmiaSnapshot) -> Unit,
    onInspectFullStrip: (ArrhythmiaSnapshot) -> Unit,
    onRemoveFalsePositive: (ArrhythmiaSnapshot) -> Unit = {},
    onViewAllSnapshots: () -> Unit,
    onBack: () -> Unit,
    symptoms: List<SymptomEntry> = report?.symptoms ?: emptyList(),
    onAddBackDatedSymptom: (tag: String, notes: String, severity: String, timestampMs: Long) -> Unit = { _, _, _, _ -> },
    onUpdateSymptom: (entry: SymptomEntry, tag: String, notes: String, severity: String, timestampMs: Long) -> Unit = { _, _, _, _, _ -> },
    onDeleteSymptom: (Long) -> Unit = {},
    onInspectSymptomInStrip: (SymptomEntry) -> Unit = {},
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)

    val scrollState = rememberScrollState()
    var inspectedSnapshot by remember { mutableStateOf<ArrhythmiaSnapshot?>(null) }
    var editingSymptom by remember { mutableStateOf<SymptomEntry?>(null) }
    var showAddSymptomDialog by remember { mutableStateOf(false) }

    if (inspectedSnapshot != null) {
        ArrhythmiaSnapshotInspectorDialog(
            snapshot = inspectedSnapshot!!,
            onDismiss = { inspectedSnapshot = null },
            onExportPdf = onExportSnapshotPdf,
            onSavePdf = onSaveSnapshotPdf,
            onOpenInFullStrip = onInspectFullStrip
        )
    }

    if (editingSymptom != null) {
        val target = editingSymptom!!
        SymptomEditorDialog(
            initialEntry = target,
            onSave = { tag, notes, severity, ts ->
                onUpdateSymptom(target, tag, notes, severity, ts)
                editingSymptom = null
            },
            onDismiss = { editingSymptom = null }
        )
    }

    if (showAddSymptomDialog) {
        val defaultTs = report?.endTimestampMs?.takeIf { it > 0L } ?: System.currentTimeMillis()
        SymptomEditorDialog(
            initialEntry = null,
            defaultTimestampMs = defaultTs,
            onSave = { tag, notes, severity, ts ->
                onAddBackDatedSymptom(tag, notes, severity, ts)
                showAddSymptomDialog = false
            },
            onDismiss = { showAddSymptomDialog = false }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(clinicalColors().bg)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_holter_back")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to Analysis",
                        tint = clinicalColors().textPrimary
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Column {
                    Text(
                        text = "Holter Report",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().textPrimary
                    )
                    Text(
                        text = report?.sessionTitle ?: "Automated Summary — Not clinician-reviewed",
                        fontSize = 12.sp,
                        color = clinicalColors().textSecondary
                    )
                }
            }

            IconButton(
                onClick = onRebuildReport,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("btn_holter_refresh")
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Refresh Holter Report",
                    tint = MedicalTeal
                )
            }
        }

        // Prominent Not Clinician-Reviewed Disclaimer Banner
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MedicalOrange.copy(alpha = 0.12f))
                .border(BorderStroke(1.dp, MedicalOrange.copy(alpha = 0.45f)), RoundedCornerShape(18.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("banner_not_clinician_reviewed"),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "Not clinician-reviewed",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = MedicalOrange
            )
            Text(
                text = "Automated single-lead report. Intervals are estimates and ST values are trend only. Review with a qualified clinician before making medical decisions.",
                fontSize = 11.sp,
                color = clinicalColors().textPrimary,
                lineHeight = 15.sp
            )
        }

        // Prominent PDF Export Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onExportFullHolterPdf,
                colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("btn_export_holter_pdf")
            ) {
                Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Share Holter PDF", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }

            OutlinedButton(
                onClick = onSaveFullHolterPdf,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = clinicalColors().strongText),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("btn_save_holter_pdf")
            ) {
                Icon(Icons.Default.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Save PDF File", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }

        // EDF Export Action (opens in EDFbrowser & external ECG software)
        OutlinedButton(
            onClick = onExportEdf,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("btn_export_holter_edf")
        ) {
            Icon(Icons.Default.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Export ECG as EDF (.edf)", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }

        if (report == null || report.totalBeats == 0) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
                border = BorderStroke(1.dp, clinicalColors().border)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Assessment,
                        contentDescription = null,
                        tint = MedicalTeal,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = "Awaiting Analyzed ECG Cycles",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().textPrimary
                    )
                    Text(
                        text = "Connect Polar H10 for Live ECG, finish a recording, or load a saved recording to populate the clinical Holter summary, hourly tabulation, and calibrated lead strips.",
                        fontSize = 13.sp,
                        color = clinicalColors().textSecondary,
                        textAlign = TextAlign.Center,
                        lineHeight = 18.sp
                    )
                }
            }
            SymptomDiaryReportSection(
                symptoms = symptoms,
                onAddClick = { showAddSymptomDialog = true },
                onEdit = { editingSymptom = it },
                onDelete = onDeleteSymptom,
                onInspectStrip = onInspectSymptomInStrip
            )
            return@Column
        }

        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val durH = report.durationSeconds / 3600
        val durM = (report.durationSeconds % 3600) / 60
        val durS = report.durationSeconds % 60
        val durStr = String.format(Locale.US, "%02dh %02dm %02ds", durH, durM, durS)

        val recSec = report.recordedDurationSeconds.coerceAtLeast(report.durationSeconds)
        val anaSec = report.analyzableDurationSeconds.coerceAtLeast(0L)
        fun fmtHms(sec: Long): String {
            val s = sec.coerceAtLeast(0L)
            return String.format(Locale.US, "%02dh %02dm %02ds", s / 3600, (s % 3600) / 60, s % 60)
        }
        val gapDisplay = if (report.gapCount > 0 || report.totalGapDurationMs > 0L) {
            "${report.gapCount} gap(s) · ${fmtHms(report.totalGapDurationMs / 1000L)}"
        } else {
            "0 gaps"
        }

        // 1. Acquisition Overview Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            border = BorderStroke(1.dp, clinicalColors().border)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Executive Summary",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().strongText
                )
                HorizontalDivider(color = clinicalColors().border)
                ReportKvRow("Start Time", if (report.startTimestampMs > 0L) dateFmt.format(Date(report.startTimestampMs)) else "N/A")
                ReportKvRow("End Time", if (report.endTimestampMs > 0L) dateFmt.format(Date(report.endTimestampMs)) else "N/A")
                ReportKvRow("Recorded Time", if (recSec > 0L) fmtHms(recSec) else "-")
                ReportKvRow("Analyzable Time", if (anaSec > 0L) fmtHms(anaSec) else durStr, MedicalTeal)
                ReportKvRow("Signal Gaps", gapDisplay, if (report.gapCount > 0) MedicalOrange else MedicalGreen)
                ReportKvRow("Total Cardiac Cycles", "${report.totalBeats} beats @ ${report.sampleRateHz.toInt()} Hz")
                ReportKvRow(
                    "Skin Contact / Clean Trace",
                    if (report.totalBeats > 0 || report.cleanSignalPercent > 0f || report.leadOffEpisodes > 0 || report.artifactEpisodes > 0) {
                        String.format(
                            Locale.US,
                            "%.1f%% (%d lead-off, %d artifact)",
                            report.cleanSignalPercent,
                            report.leadOffEpisodes,
                            report.artifactEpisodes
                        )
                    } else {
                        "Data unavailable"
                    },
                    when {
                        report.totalBeats == 0 && report.cleanSignalPercent == 0f -> clinicalColors().textSecondary
                        report.leadOffEpisodes > 0 -> MedicalOrange
                        else -> MedicalGreen
                    }
                )
            }
        }

        // 2. Heart Rate, Ventricular (PVC), & Supraventricular (PAC / SVT) Breakdown
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            border = BorderStroke(1.dp, clinicalColors().border)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Heart Rate Profile",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().strongText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HolterStatTile(
                        "Min HR",
                        if (report.minHrBpm > 0) "${report.minHrBpm} bpm" else "-",
                        if (report.minHrBpm > 0 && report.minHrTimeMs > 0L) timeFmt.format(Date(report.minHrTimeMs)) else "N/A",
                        MedicalBlue,
                        Modifier.weight(1f)
                    )
                    HolterStatTile(
                        "Mean HR",
                        if (report.meanHrBpm > 0) "${report.meanHrBpm} bpm" else "-",
                        if (report.meanHrBpm > 0) "Session Avg" else "N/A",
                        MedicalTeal,
                        Modifier.weight(1f)
                    )
                    HolterStatTile(
                        "Max HR",
                        if (report.maxHrBpm > 0) "${report.maxHrBpm} bpm" else "-",
                        if (report.maxHrBpm > 0 && report.maxHrTimeMs > 0L) timeFmt.format(Date(report.maxHrTimeMs)) else "N/A",
                        MedicalRed,
                        Modifier.weight(1f)
                    )
                }
                ReportKvRow("Sinus Pauses (>= 2.5s)", "${report.pauseCount}", if (report.pauseCount > 0) MedicalRed else clinicalColors().textPrimary)
                ReportKvRow("Longest RR / Pause", if (report.longestPauseMs > 0f) String.format(Locale.US, "%.2f s", report.longestPauseMs / 1000f) else "-")
                ReportKvRow("Severe Bradycardia (<=40 bpm)", "${report.bradycardiaEpisodes} episode(s)")
            }
        }

        // 2b. Overnight / Rest Sleep Summary Card (v1.8.1)
        if (sleepSummary != null) {
            SleepSummaryCard(summary = sleepSummary)
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            border = BorderStroke(1.dp, clinicalColors().border)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Ventricular Ectopy (PVC / VEB) & Supraventricular (PAC / SVT)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().strongText
                )
                HorizontalDivider(color = clinicalColors().border)
                ReportKvRow("Total PVCs (VEB)", String.format(Locale.US, "%d (%.2f%%)", report.pvcTotal, report.pvcBurdenPercent), if (report.pvcTotal > 0) MedicalRed else MedicalGreen)
                ReportKvRow("PVC Couplets / Triplets", "${report.pvcCouplets} / ${report.pvcTriplets}", if (report.pvcCouplets + report.pvcTriplets > 0) MedicalRed else clinicalColors().textPrimary)
                ReportKvRow("NSVT (<30s) / Sustained VT (>=30s)", "${report.nsvtEpisodes} / ${report.vtRuns}", if (report.nsvtEpisodes + report.vtRuns > 0) MedicalRed else clinicalColors().textPrimary)
                ReportKvRow("Bigeminy / Trigeminy", "${report.bigeminyEpisodes} / ${report.trigeminyEpisodes} episode(s)")
                HorizontalDivider(color = clinicalColors().border.copy(alpha = 0.6f))
                ReportKvRow("Total PACs (SVEB)", String.format(Locale.US, "%d (%.2f%%)", report.pacTotal, report.pacBurdenPercent), if (report.pacTotal > 0) MedicalOrange else MedicalGreen)
                ReportKvRow("Atrial Runs / AFib Suspect", "${report.atrialRuns} / ${report.afibEpisodes}")
                ReportKvRow("NS-SVT (<30s) / Sustained SVT (>=30s)", "${report.nsSvtEpisodes} / ${report.svtEpisodes}", if (report.nsSvtEpisodes + report.svtEpisodes > 0) MedicalRed else clinicalColors().textPrimary)
                if (report.nsSvtEpisodes + report.svtEpisodes > 0) {
                    ReportKvRow("Fastest / Longest SVT", String.format(Locale.US, "%d bpm • %.1f s", report.svtFastestBpm, report.svtLongestSec), MedicalRed)
                }
            }
        }

        // 3. Intervals & HRV Summary
        val wRes = report.waveAnalysis
        val hrv = report.hrvResult
        if (wRes != null || hrv != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
                border = BorderStroke(1.dp, clinicalColors().border)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Interval Estimates, ST Trend & HRV Metrics",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().strongText
                    )
                    HorizontalDivider(color = clinicalColors().border)
                    if (wRes != null && wRes.qrsDurationMs > 0f) {
                        ReportKvRow("QRS / PR Interval (est.)", String.format(Locale.US, "~%.0f ms / ~%.0f ms", wRes.qrsDurationMs, wRes.prIntervalMs))
                        ReportKvRow(
                            "QT / QTc Bazett (est.)",
                            String.format(
                                Locale.US,
                                "~%.0f ms / %s",
                                wRes.qtIntervalMs,
                                if (wRes.qtcBazettMs > 0f) String.format(Locale.US, "~%.0f ms", wRes.qtcBazettMs) else "N/A"
                            )
                        )
                        ReportKvRow("ST60 / ST80 (trend only)", String.format(Locale.US, "%.0f µV / %.0f µV", wRes.stLevelMicrovolts, wRes.st80Microvolts))
                    }
                    if (hrv != null && hrv.sdnnMs > 0f) {
                        ReportKvRow("SDNN / RMSSD", String.format(Locale.US, "%.1f ms / %.1f ms", hrv.sdnnMs, hrv.rmssdMs))
                        val respText = if (hrv.averageRespiratoryRateBpm > 0f) String.format(Locale.US, "%.1f brpm", hrv.averageRespiratoryRateBpm) else "N/A"
                        ReportKvRow("pNN50 / Resp Rate", String.format(Locale.US, "%.1f%% / %s", hrv.pnn50Percent, respText))
                    }
                }
            }
        }

        // 4. Heart Rate Trend Chart
        if (report.hrHistory.isNotEmpty()) {
            HeartRateTrendChart(
                hrPoints = report.hrHistory,
                sessionStartTimeMs = report.startTimestampMs,
                sessionEndTimeMs = report.endTimestampMs,
                currentCursorTimeMs = report.startTimestampMs,
                windowDurationSeconds = 6f,
                selectedZoomMinutes = 60,
                onSelectZoomMinutes = {},
                onSeekTimestamp = {}
            )
        }

        // 4b. Dedicated ST-Segment Trend Chart (Strictly separated from arrhythmia metrics)
        StSegmentChart(
            stPoints = report.stHistory,
            stEvents = report.stEvents
        )

        // 5. Hourly / Interval Tabulation Table
        if (report.hourlyStats.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
                border = BorderStroke(1.dp, clinicalColors().border)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Interval / Hourly Breakdown",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().strongText
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(clinicalColors().strongSurface)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        TableCell("Time", Color.White, 1.3f, bold = true)
                        TableCell("Beats", Color.White, 0.8f, bold = true)
                        TableCell("Avg", Color.White, 0.7f, bold = true)
                        TableCell("PVC", Color.White, 0.65f, bold = true)
                        TableCell("PAC", Color.White, 0.65f, bold = true)
                        TableCell("SVT", Color.White, 0.6f, bold = true)
                    }
                    report.hourlyStats.take(48).forEachIndexed { idx, row ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (idx % 2 == 1) clinicalColors().cardBg else Color.Transparent)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            TableCell(row.intervalLabel, clinicalColors().textPrimary, 1.3f)
                            TableCell("${row.totalBeats}", clinicalColors().textPrimary, 0.8f)
                            TableCell(if (row.meanHr > 0) "${row.meanHr}" else "-", MedicalTeal, 0.7f)
                            TableCell("${row.pvcCount}", if (row.pvcCount > 0) MedicalRed else clinicalColors().textSecondary, 0.65f, bold = row.pvcCount > 0)
                            TableCell("${row.pacCount}", if (row.pacCount > 0) MedicalOrange else clinicalColors().textSecondary, 0.65f, bold = row.pacCount > 0)
                            TableCell("${row.svtCount}", if (row.svtCount > 0) MedicalRed else clinicalColors().textSecondary, 0.6f, bold = row.svtCount > 0)
                        }
                    }
                }
            }
        }

        // 6. 100% Real Clinical Findings
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            border = BorderStroke(1.dp, clinicalColors().border)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Clinical Electrophysiology Findings",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().strongText
                )
                HorizontalDivider(color = clinicalColors().border)
                report.clinicalFindings.forEach { finding ->
                    Text(
                        text = "• $finding",
                        fontSize = 12.sp,
                        color = clinicalColors().textPrimary,
                        lineHeight = 18.sp
                    )
                }
            }
        }

        // 7. Patient Symptom Diary & Correlated ECG Strips
        SymptomDiaryReportSection(
            symptoms = symptoms,
            onAddClick = { showAddSymptomDialog = true },
            onEdit = { editingSymptom = it },
            onDelete = onDeleteSymptom,
            onInspectStrip = onInspectSymptomInStrip
        )

        // 8. Key Captured Lead Snapshots
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Key ECG Lead Strip Snapshots (${report.keySnapshots.size})",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = clinicalColors().textPrimary
            )
            OutlinedButton(
                onClick = onViewAllSnapshots,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_holter_view_all_snapshots")
            ) {
                Text("View All", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }

        report.keySnapshots.forEach { snap ->
            ArrhythmiaSnapshotCard(
                snapshot = snap,
                onInspect = { inspectedSnapshot = snap },
                onExportPdf = { onExportSnapshotPdf(snap) },
                onRemoveFalsePositive = { onRemoveFalsePositive(snap) }
            )
        }
    }
}

@Composable
private fun SymptomDiaryReportSection(
    symptoms: List<SymptomEntry>,
    onAddClick: () -> Unit,
    onEdit: (SymptomEntry) -> Unit,
    onDelete: (Long) -> Unit,
    onInspectStrip: (SymptomEntry) -> Unit
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("section_holter_symptoms"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
        border = BorderStroke(1.dp, clinicalColors().border)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Patient Symptom Diary (${symptoms.size})",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().strongText
                    )
                    Text(
                        text = "Separate from PAC/PVC/SVT counts",
                        fontSize = 11.sp,
                        color = clinicalColors().textSecondary
                    )
                }
                OutlinedButton(
                    onClick = onAddClick,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("btn_report_add_symptom")
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Mark / Back-date", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            if (symptoms.isEmpty()) {
                Text(
                    text = "No patient symptoms marked for this session. Use one-tap MARK on Live ECG or tap Mark / Back-date to log an earlier symptom.",
                    fontSize = 12.sp,
                    color = clinicalColors().textSecondary,
                    lineHeight = 17.sp
                )
            } else {
                // Tabular overview
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(clinicalColors().strongSurface)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    TableCell("Time", Color.White, 0.95f, bold = true)
                    TableCell("Symptom", Color.White, 1.3f, bold = true)
                    TableCell("HR", Color.White, 0.55f, bold = true)
                    TableCell("Severity / Notes", Color.White, 1.2f, bold = true)
                }
                symptoms.forEachIndexed { idx, s ->
                    val timeLabel = timeFmt.format(Date(s.timestampMs)) + if (s.isBackDated) " *" else ""
                    val detailLabel = buildString {
                        if (s.severity.isNotBlank()) append(s.severity)
                        if (s.notes.isNotBlank()) {
                            if (isNotEmpty()) append(" • ")
                            append(s.notes)
                        }
                        if (isEmpty()) append("-")
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (idx % 2 == 1) clinicalColors().cardBg else Color.Transparent)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        TableCell(timeLabel, clinicalColors().textPrimary, 0.95f)
                        TableCell(s.tag.ifBlank { "Marked" }, clinicalColors().textPrimary, 1.3f, bold = true)
                        TableCell(if (s.heartRateBpm > 0) "${s.heartRateBpm}" else "-", MedicalTeal, 0.55f)
                        TableCell(detailLabel, clinicalColors().textSecondary, 1.2f)
                    }
                }
                if (symptoms.any { it.isBackDated }) {
                    Text(
                        text = "* Back-dated entry (logged after the event occurred).",
                        fontSize = 10.sp,
                        color = MedicalOrange
                    )
                }

                HorizontalDivider(color = clinicalColors().border)

                Text(
                    text = "Correlated ECG Strips",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().textPrimary
                )
                symptoms.forEach { entry ->
                    SymptomRowCard(
                        entry = entry,
                        onEdit = { onEdit(entry) },
                        onDelete = { onDelete(entry.id) },
                        onInspectStrip = { onInspectStrip(entry) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ReportKvRow(
    key: String,
    value: String,
    valueColor: Color? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = key, fontSize = 12.sp, color = clinicalColors().textSecondary)
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor ?: clinicalColors().textPrimary
        )
    }
}

@Composable
private fun HolterStatTile(
    label: String,
    value: String,
    sub: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(color.copy(alpha = 0.08f))
            .border(1.dp, color.copy(alpha = 0.25f), RoundedCornerShape(18.dp))
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = color)
        Text(text = value, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = clinicalColors().textPrimary)
        Text(text = sub, fontSize = 10.sp, color = clinicalColors().textSecondary)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TableCell(
    text: String,
    color: Color,
    weight: Float,
    bold: Boolean = false
) {
    Text(
        text = text,
        color = color,
        fontSize = 11.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        modifier = Modifier.weight(weight)
    )
}
