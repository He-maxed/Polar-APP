package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ble.BleConnectionState
import com.example.model.ArrhythmiaSnapshot
import com.example.model.RhythmEvent
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.model.SymptomEntry
import com.example.ui.components.ArrhythmiaSnapshotInspectorDialog
import com.example.ui.components.RealtimeEcgCanvas
import com.example.ui.components.SymptomEditorDialog
import com.example.ui.components.SymptomRowCard
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import java.util.Locale

@Composable
fun OscilloscopeView(
    liveBuffer: FloatArray,
    isPaused: Boolean,
    isRecording: Boolean,
    recordingDurationSeconds: Long,
    batteryPercent: Int = 0,
    connectionState: BleConnectionState = BleConnectionState.Disconnected,
    hasBluetoothPermissions: Boolean = true,
    onOpenPermissionsGuard: () -> Unit = {},
    onToggleConnection: () -> Unit = {},
    onTogglePause: () -> Unit,
    onBookmarkSnippet: (String) -> Unit = {},
    heartRateBpm: Int = 0,
    rhythmEvents: List<RhythmEvent> = emptyList(),
    liveSnapshots: List<ArrhythmiaSnapshot> = emptyList(),
    signalQuality: SignalQualityStatus = SignalQualityStatus(),
    onJumpToSnippet: (Long) -> Unit = {},
    onExportSnapshotPdf: (ArrhythmiaSnapshot) -> Unit = {},
    onSaveSnapshotPdf: (ArrhythmiaSnapshot) -> Unit = {},
    onOpenSnapshotInStrip: (ArrhythmiaSnapshot) -> Unit = {},
    onRemoveFalsePositive: (ArrhythmiaSnapshot) -> Unit = {},
    onOpenAllSnapshots: () -> Unit = {},
    symptoms: List<SymptomEntry> = emptyList(),
    lastMarkedSymptom: SymptomEntry? = null,
    onQuickMarkSymptom: () -> Unit = { onBookmarkSnippet("Marked Symptom") },
    onAddBackDatedSymptom: (tag: String, notes: String, severity: String, timestampMs: Long) -> Unit = { _, _, _, _ -> },
    onUpdateSymptom: (entry: SymptomEntry, tag: String, notes: String, severity: String, timestampMs: Long) -> Unit = { _, _, _, _, _ -> },
    onDeleteSymptom: (Long) -> Unit = {},
    onDismissLastMarkedSymptom: () -> Unit = {},
    onInspectSymptomInStrip: (SymptomEntry) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var editingSymptom by remember { mutableStateOf<SymptomEntry?>(null) }
    var showNewBackDateDialog by remember { mutableStateOf(false) }
    var inspectedSnapshot by remember { mutableStateOf<ArrhythmiaSnapshot?>(null) }
    val scrollState = rememberScrollState()

    if (inspectedSnapshot != null) {
        ArrhythmiaSnapshotInspectorDialog(
            snapshot = inspectedSnapshot!!,
            onDismiss = { inspectedSnapshot = null },
            onExportPdf = onExportSnapshotPdf,
            onSavePdf = onSaveSnapshotPdf,
            onOpenInFullStrip = onOpenSnapshotInStrip
        )
    }

    if (editingSymptom != null) {
        val target = editingSymptom!!
        SymptomEditorDialog(
            initialEntry = target,
            onSave = { tag, notes, severity, ts ->
                onUpdateSymptom(target, tag, notes, severity, ts)
                editingSymptom = null
                onDismissLastMarkedSymptom()
            },
            onDismiss = { editingSymptom = null }
        )
    }

    if (showNewBackDateDialog) {
        SymptomEditorDialog(
            initialEntry = null,
            defaultTimestampMs = System.currentTimeMillis() - 5 * 60_000L,
            onSave = { tag, notes, severity, ts ->
                onAddBackDatedSymptom(tag, notes, severity, ts)
                showNewBackDateDialog = false
            },
            onDismiss = { showNewBackDateDialog = false }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(clinicalColors().bg)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Missing Bluetooth Permission Alert
        if (!hasBluetoothPermissions) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MedicalRed.copy(alpha = 0.10f))
                    .border(BorderStroke(1.dp, MedicalRed.copy(alpha = 0.45f)), RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.BluetoothSearching,
                        contentDescription = null,
                        tint = MedicalRed,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Bluetooth permissions required to scan & connect Polar H10.",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MedicalRed
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onOpenPermissionsGuard,
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("btn_live_grant_perms")
                ) {
                    Text("Grant", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Connection status banner when not actively connected
        if (connectionState !is BleConnectionState.Connected) {
            val statusColor = when (connectionState) {
                is BleConnectionState.Error -> MedicalRed
                is BleConnectionState.Connecting, is BleConnectionState.Scanning -> MedicalOrange
                else -> MedicalTeal
            }
            val statusMessage = when (connectionState) {
                is BleConnectionState.Scanning -> "Scanning for Polar H10..."
                is BleConnectionState.Connecting -> "Connecting to ${connectionState.deviceName}..."
                is BleConnectionState.Error -> connectionState.message
                else -> "Polar H10 disconnected. Tap Connect to start Live ECG."
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(statusColor.copy(alpha = 0.08f))
                    .border(BorderStroke(1.dp, statusColor.copy(alpha = 0.35f)), RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.BluetoothSearching,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = statusMessage,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = clinicalColors().textPrimary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                if (connectionState is BleConnectionState.Scanning || connectionState is BleConnectionState.Connecting) {
                    OutlinedButton(
                        onClick = onToggleConnection,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("btn_live_stop_scan")
                    ) {
                        Text("Stop", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onToggleConnection,
                        colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("btn_live_connect")
                    ) {
                        Text("Connect", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Core Monitor Vitals: HR, Recording Time, Contact Quality, Battery
        val hours = recordingDurationSeconds / 3600
        val mins = (recordingDurationSeconds % 3600) / 60
        val secs = recordingDurationSeconds % 60
        val recTimeText = if (isRecording || recordingDurationSeconds > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            "00:00:00"
        }

        val (contactLabel, contactColor) = when {
            connectionState !is BleConnectionState.Connected && signalQuality.state == SignalQualityState.UNKNOWN ->
                "No Strap" to clinicalColors().textSecondary
            signalQuality.state == SignalQualityState.POOR_SKIN_CONTACT ->
                "Poor" to MedicalRed
            signalQuality.state == SignalQualityState.MOTION_ARTIFACT ->
                "Noisy" to MedicalOrange
            signalQuality.state == SignalQualityState.GOOD_CONTACT ->
                "OK (${signalQuality.cleanSignalPercent.toInt()}%)" to MedicalGreen
            else ->
                "Checking" to MedicalTeal
        }

        val batteryColor = when {
            batteryPercent <= 0 -> clinicalColors().textSecondary
            batteryPercent <= 15 -> MedicalRed
            batteryPercent <= 30 -> MedicalOrange
            else -> MedicalGreen
        }

        // Heart rate hero card
        androidx.compose.foundation.layout.Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        listOf(clinicalColors().cardBg, clinicalColors().cardBg, MedicalTeal.copy(alpha = 0.35f))
                    )
                )
                .padding(24.dp)
                .testTag("tile_monitor_hr")
        ) {
            Text("Heart rate", fontSize = 14.sp, color = clinicalColors().textSecondary)
            androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = if (heartRateBpm > 0) "$heartRateBpm" else "--",
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Bold,
                    color = clinicalColors().textPrimary
                )
                Text(
                    " bpm",
                    fontSize = 20.sp,
                    color = MedicalTeal,
                    modifier = Modifier.padding(bottom = 14.dp)
                )
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MonitorMetricTile(
                    icon = Icons.Default.Schedule,
                    label = if (isRecording) "Recording" else "Elapsed",
                    value = recTimeText,
                    accentColor = if (isRecording) MedicalRed else clinicalColors().textSecondary,
                    testTag = "tile_monitor_time",
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MonitorMetricTile(
                    icon = Icons.Default.Sensors,
                    label = "Contact",
                    value = contactLabel,
                    accentColor = contactColor,
                    testTag = "banner_live_signal_quality",
                    modifier = Modifier.weight(1f)
                )
                MonitorMetricTile(
                    icon = Icons.Default.BatteryChargingFull,
                    label = "Battery",
                    value = if (batteryPercent > 0) "$batteryPercent%" else "N/A",
                    accentColor = batteryColor,
                    testTag = "tile_monitor_battery",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Live Single-Lead ECG Canvas (calipers, gain & sweep speed tucked under "Tools")
        RealtimeEcgCanvas(
            buffer = liveBuffer,
            sampleRateHz = 130f,
            heartRateBpm = heartRateBpm,
            isPaused = isPaused,
            onTogglePause = onTogglePause,
            modifier = Modifier.fillMaxWidth()
        )

        // Large Primary "I feel something" Button
        Button(
            onClick = { onQuickMarkSymptom() },
            colors = ButtonDefaults.buttonColors(containerColor = clinicalColors().strongSurface),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .testTag("btn_snippet_record")
        ) {
            Icon(
                imageVector = Icons.Default.BookmarkBorder,
                contentDescription = "Mark symptom now",
                tint = Color.White,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "I feel something",
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Secondary action to back-date an earlier symptom
        OutlinedButton(
            onClick = { showNewBackDateDialog = true },
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("btn_log_earlier_symptom")
        ) {
            Icon(
                imageVector = Icons.Default.Schedule,
                contentDescription = "Log earlier symptom",
                tint = clinicalColors().strongText,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Log earlier symptom",
                color = clinicalColors().strongText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        // One-Tap Symptom Marked Confirmation with Add Details action
        if (lastMarkedSymptom != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MedicalGreen.copy(alpha = 0.12f))
                    .border(BorderStroke(1.dp, MedicalGreen.copy(alpha = 0.35f)), RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MedicalGreen,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Symptom saved with ECG strip (separate from PAC/PVC counts).",
                        fontSize = 11.sp,
                        color = MedicalGreen,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = { editingSymptom = lastMarkedSymptom },
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("btn_add_symptom_details")
                ) {
                    Text("Add Details", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Contact-loss hint only when strap contact is actually poor
        if (connectionState is BleConnectionState.Connected && signalQuality.state == SignalQualityState.POOR_SKIN_CONTACT) {
            Text(
                text = "Moisten H10 electrodes and tighten chest strap. Ectopy and pauses are paused during lead-off.",
                fontSize = 11.sp,
                color = MedicalRed,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MedicalRed.copy(alpha = 0.08f))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }

        // Live Captured Arrhythmias
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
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
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = Icons.Default.MedicalServices,
                            contentDescription = null,
                            tint = MedicalRed,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Captured Events (${liveSnapshots.size})",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = clinicalColors().textPrimary
                        )
                    }

                    if (liveSnapshots.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onOpenAllSnapshots,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_live_open_all_snapshots")
                        ) {
                            Text("View All", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (liveSnapshots.isEmpty()) {
                    Text(
                        text = if (rhythmEvents.isEmpty()) {
                            "Detected PVC, PAC, SVT, couplet, and pause strips will appear here."
                        } else {
                            "${rhythmEvents.size} event(s) logged; collecting lead snapshot buffer."
                        },
                        fontSize = 12.sp,
                        color = clinicalColors().textSecondary,
                        lineHeight = 17.sp
                    )
                } else {
                    liveSnapshots.take(5).forEach { snap ->
                        ArrhythmiaSnapshotCard(
                            snapshot = snap,
                            onInspect = { inspectedSnapshot = snap },
                            onExportPdf = { onExportSnapshotPdf(snap) },
                            onRemoveFalsePositive = { onRemoveFalsePositive(snap) }
                        )
                    }
                }
            }
        }

        // Patient-Marked Symptoms (strictly separate from PAC/PVC/SVT arrhythmia counts)
        if (symptoms.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = clinicalColors().surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Marked Symptoms (${symptoms.size})",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().textPrimary
                    )
                    symptoms.take(5).forEach { entry ->
                        SymptomRowCard(
                            entry = entry,
                            onEdit = { editingSymptom = entry },
                            onDelete = { onDeleteSymptom(entry.id) },
                            onInspectStrip = { onInspectSymptomInStrip(entry) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MonitorMetricTile(
    icon: ImageVector,
    label: String,
    value: String,
    accentColor: Color,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(clinicalColors().surface)
            .border(BorderStroke(1.dp, clinicalColors().border), RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = accentColor,
            modifier = Modifier.size(18.dp)
        )
        Column {
            Text(
                text = label,
                fontSize = 10.sp,
                color = clinicalColors().textSecondary,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = value,
                fontSize = 14.sp,
                color = clinicalColors().textPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}
