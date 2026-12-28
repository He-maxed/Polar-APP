package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ble.BleConnectionState
import com.example.model.ArrhythmiaSnapshot
import com.example.model.RhythmEvent
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.ui.components.ArrhythmiaSnapshotInspectorDialog
import com.example.ui.components.RealtimeEcgCanvas
import com.example.ui.theme.ClinicalBg
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalNavy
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
    onOpenAllSnapshots: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showSnippetDialog by remember { mutableStateOf(false) }
    var selectedSymptom by remember { mutableStateOf("Palpitations") }
    var snippetSavedToast by remember { mutableStateOf(false) }
    var inspectedSnapshot by remember { mutableStateOf<ArrhythmiaSnapshot?>(null) }
    val scrollState = rememberScrollState()

    val symptoms = listOf(
        "Palpitations",
        "Flutter / Skipped Beat",
        "Dizziness / Presyncope",
        "Chest Discomfort",
        "Shortness of Breath",
        "Fatigue",
        "Routine Clinical Check"
    )

    if (inspectedSnapshot != null) {
        ArrhythmiaSnapshotInspectorDialog(
            snapshot = inspectedSnapshot!!,
            onDismiss = { inspectedSnapshot = null },
            onExportPdf = onExportSnapshotPdf,
            onSavePdf = onSaveSnapshotPdf,
            onOpenInFullStrip = onOpenSnapshotInStrip
        )
    }

    if (showSnippetDialog) {
        AlertDialog(
            onDismissRequest = { showSnippetDialog = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.BookmarkBorder,
                        contentDescription = null,
                        tint = MedicalTeal,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Bookmark 6s Snippet",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        color = ClinicalTextPrimary
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Capture the latest ECG lead strip and save patient symptoms into the permanent Holter snapshot log:",
                        fontSize = 13.sp,
                        color = ClinicalTextSecondary
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        symptoms.forEach { symptom ->
                            val isSel = selectedSymptom == symptom
                            FilterChip(
                                selected = isSel,
                                onClick = { selectedSymptom = symptom },
                                label = { Text(symptom, fontSize = 12.sp) },
                                leadingIcon = if (isSel) {
                                    {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                } else null,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MedicalTeal,
                                    selectedLabelColor = Color.White,
                                    selectedLeadingIconColor = Color.White
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("chip_symptom_$symptom")
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSnippetDialog = false
                        onBookmarkSnippet(selectedSymptom)
                        snippetSavedToast = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("btn_confirm_save_snippet")
                ) {
                    Text("Save Lead Snippet", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { showSnippetDialog = false },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("btn_cancel_snippet")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ClinicalBg)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Live Header Banner with Snippet Record Control
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "ECG Live Stream",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                Text(
                    text = "Continuous 130 Hz Polar H10 Oscilloscope",
                    fontSize = 11.sp,
                    color = ClinicalTextSecondary
                )
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(MedicalNavy)
                    .clickable { showSnippetDialog = true }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("btn_snippet_record"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.BookmarkBorder,
                    contentDescription = "Bookmark ECG Lead Snippet",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "SNIPPET",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Missing Bluetooth Permission Alert
        if (!hasBluetoothPermissions) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MedicalRed.copy(alpha = 0.10f))
                    .border(BorderStroke(1.dp, MedicalRed.copy(alpha = 0.45f)), RoundedCornerShape(10.dp))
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
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .height(40.dp)
                        .testTag("btn_live_grant_perms")
                ) {
                    Text("Grant Perms", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Connection / Auto-Rescan & Reconnect Status Banner when not actively connected
        if (connectionState !is BleConnectionState.Connected) {
            val statusColor = when (connectionState) {
                is BleConnectionState.Error -> MedicalRed
                is BleConnectionState.Connecting, is BleConnectionState.Scanning -> MedicalOrange
                else -> MedicalTeal
            }
            val statusMessage = when (connectionState) {
                is BleConnectionState.Scanning -> "Scanning for Polar H10... Auto-reconnects as soon as band is in range."
                is BleConnectionState.Connecting -> "Connecting to ${connectionState.deviceName}... Auto-rescanning if out of range."
                is BleConnectionState.Error -> connectionState.message
                else -> "Polar H10 disconnected. Tap Connect to start Live ECG."
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(statusColor.copy(alpha = 0.08f))
                    .border(BorderStroke(1.dp, statusColor.copy(alpha = 0.35f)), RoundedCornerShape(10.dp))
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
                        color = ClinicalTextPrimary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                if (connectionState is BleConnectionState.Scanning || connectionState is BleConnectionState.Connecting) {
                    OutlinedButton(
                        onClick = onToggleConnection,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("btn_live_stop_scan")
                    ) {
                        Text("Stop", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onToggleConnection,
                        colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("btn_live_connect")
                    ) {
                        Text("Connect", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Snippet Saved Confirmation Toast
        if (snippetSavedToast) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MedicalGreen.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
                    text = "ECG Lead Snippet saved to Captured Snapshots & Holter log",
                    fontSize = 11.sp,
                    color = MedicalGreen,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // Recording Session Status Banner
        if (isRecording) {
            val recMins = recordingDurationSeconds / 60
            val recSecs = recordingDurationSeconds % 60
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MedicalRed.copy(alpha = 0.08f))
                    .border(BorderStroke(1.dp, MedicalRed.copy(alpha = 0.3f)), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.FiberManualRecord,
                        contentDescription = "Recording Active",
                        tint = MedicalRed,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Holter Background Recording Active",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MedicalRed
                    )
                }
                Text(
                    text = String.format(Locale.US, "%02d:%02d", recMins, recSecs),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MedicalRed
                )
            }
        }

        // Live Chest Strap Skin Contact & Motion/EMG Artifact Monitor
        if (connectionState is BleConnectionState.Connected || signalQuality.state != SignalQualityState.UNKNOWN) {
            val (sqColor, sqTitle, sqDesc) = when (signalQuality.state) {
                SignalQualityState.POOR_SKIN_CONTACT -> Triple(
                    MedicalRed,
                    "Chest Strap Skin Contact Lost (Lead-Off)",
                    "Moisten H10 electrodes and tighten chest strap. Pauses & ectopy gated during lead-off."
                )
                SignalQualityState.MOTION_ARTIFACT -> Triple(
                    MedicalOrange,
                    "Motion / Muscle EMG Artifact (${signalQuality.noiseLevelPercent}% noise)",
                    "Noisy beats held from arrhythmia flags to prevent false PVC/VT alerts."
                )
                SignalQualityState.GOOD_CONTACT -> Triple(
                    MedicalGreen,
                    "Skin Contact OK (${signalQuality.cleanSignalPercent.toInt()}% Clean)",
                    if (signalQuality.bleContactDetected == false) "BLE electrode check stabilizing"
                    else "High-fidelity 130 Hz Polar H10 chest lead lock"
                )
                SignalQualityState.UNKNOWN -> Triple(
                    MedicalTeal,
                    "Acquiring Polar H10 Skin Contact",
                    "Evaluating electrode impedance and baseline stability..."
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(sqColor.copy(alpha = 0.09f))
                    .border(BorderStroke(1.dp, sqColor.copy(alpha = 0.38f)), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("banner_live_signal_quality"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = sqTitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = sqColor
                    )
                    Text(
                        text = sqDesc,
                        fontSize = 11.sp,
                        color = ClinicalTextSecondary
                    )
                }
            }
        }

        // Unclipped High-Performance Oscilloscope (expands cleanly for 60s 6-row & toolbars)
        RealtimeEcgCanvas(
            buffer = liveBuffer,
            sampleRateHz = 130f,
            heartRateBpm = heartRateBpm,
            isPaused = isPaused,
            onTogglePause = onTogglePause,
            modifier = Modifier.fillMaxWidth()
        )

        // Clinical Stream Specs Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sampling: 130 Hz",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = ClinicalTextSecondary
                )
                Text(
                    text = "Filter: 0.5–40 Hz",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = ClinicalTextSecondary
                )
                Text(
                    text = "Captured: ${liveSnapshots.size}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (liveSnapshots.isNotEmpty()) MedicalRed else ClinicalTextSecondary
                )
            }
        }

        // Live Captured PVCs, PACs, SVTs & Lead Snapshots (always retained, PDF-exportable)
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
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = Icons.Default.MedicalServices,
                            contentDescription = null,
                            tint = MedicalRed,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Live Captured PVCs, PACs & SVTs (${liveSnapshots.size})",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = ClinicalTextPrimary
                        )
                    }

                    if (liveSnapshots.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onOpenAllSnapshots,
                            modifier = Modifier
                                .height(40.dp)
                                .testTag("btn_live_open_all_snapshots")
                        ) {
                            Text("View All", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (liveSnapshots.isEmpty()) {
                    Text(
                        text = if (rhythmEvents.isEmpty()) {
                            "Zero-miss monitoring active: every live PVC, PAC, SVT, Couplet, or Pause is automatically preserved here with a calibrated ECG lead snapshot ready for PDF export."
                        } else {
                            "${rhythmEvents.size} rhythm event(s) logged; collecting lead snapshot buffer."
                        },
                        fontSize = 12.sp,
                        color = ClinicalTextSecondary,
                        lineHeight = 17.sp
                    )
                } else {
                    liveSnapshots.take(5).forEach { snap ->
                        ArrhythmiaSnapshotCard(
                            snapshot = snap,
                            onInspect = { inspectedSnapshot = snap },
                            onExportPdf = { onExportSnapshotPdf(snap) }
                        )
                    }
                }
            }
        }
    }
}
