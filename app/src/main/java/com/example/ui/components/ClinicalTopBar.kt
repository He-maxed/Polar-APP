package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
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
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import java.util.Locale

@Composable
fun ClinicalTopBar(
    connectionState: BleConnectionState,
    recordingDurationSeconds: Long,
    isRecording: Boolean,
    onToggleConnection: () -> Unit,
    onToggleRecording: () -> Unit,
    allSurvivalPermissionsGranted: Boolean = true,
    onOpenPermissionsGuard: () -> Unit = {},
    onOpenAdvancedSettings: () -> Unit = {},
    signalQuality: SignalQualityStatus = SignalQualityStatus(),
    isEcgDataFlowing: Boolean = true,
    modifier: Modifier = Modifier
) {
    var showStopConfirmationDialog by remember { mutableStateOf(false) }
    var showDisconnectConfirmationDialog by remember { mutableStateOf(false) }

    if (showStopConfirmationDialog) {
        AlertDialog(
            onDismissRequest = { showStopConfirmationDialog = false },
            title = {
                Text(
                    text = "Stop Holter Recording?",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = clinicalColors().textPrimary
                )
            },
            text = {
                Text(
                    text = "Are you sure you want to stop recording? All ECG, ACC, and HR data plus arrhythmia logs will be saved safely.",
                    fontSize = 13.sp,
                    color = clinicalColors().textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showStopConfirmationDialog = false
                        onToggleRecording()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dialog_confirm_stop_rec")
                ) {
                    Text("Stop & Save", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { showStopConfirmationDialog = false },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dialog_cancel_stop_rec")
                ) {
                    Text("Keep Recording")
                }
            }
        )
    }

    if (showDisconnectConfirmationDialog) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirmationDialog = false },
            title = {
                Text(
                    text = "Disconnect Polar H10?",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = clinicalColors().textPrimary
                )
            },
            text = {
                Text(
                    text = "Are you sure you want to disconnect from your Polar H10 strap? Live ECG streaming and arrhythmia capture will pause until you reconnect.",
                    fontSize = 13.sp,
                    color = clinicalColors().textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDisconnectConfirmationDialog = false
                        onToggleConnection()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dialog_confirm_disconnect")
                ) {
                    Text("Disconnect", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { showDisconnectConfirmationDialog = false },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dialog_cancel_disconnect")
                ) {
                    Text("Keep Connected")
                }
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(clinicalColors().surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header Title & REC / STOP Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Polar ECG Clinical",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = clinicalColors().textPrimary
                    )
                    val statusSub = when {
                        isRecording && connectionState is BleConnectionState.Disconnected ->
                            "Recording • H10 disconnected"
                        isRecording && connectionState is BleConnectionState.Scanning ->
                            "Recording • Scanning for H10..."
                        isRecording && connectionState is BleConnectionState.Connecting ->
                            "Recording • Reconnecting H10..."
                        isRecording && connectionState is BleConnectionState.Connected && !isEcgDataFlowing ->
                            "Recording • Waiting for ECG..."
                        isRecording && signalQuality.state == SignalQualityState.POOR_SKIN_CONTACT ->
                            "Recording • Poor skin contact"
                        isRecording -> "Recording active"
                        connectionState is BleConnectionState.Connected && signalQuality.state == SignalQualityState.POOR_SKIN_CONTACT ->
                            "Connected • Poor skin contact"
                        connectionState is BleConnectionState.Connected && signalQuality.state == SignalQualityState.MOTION_ARTIFACT ->
                            "Connected • Motion artifact"
                        connectionState is BleConnectionState.Connected && !connectionState.isStreaming ->
                            "H10 connected • Starting stream..."
                        connectionState is BleConnectionState.Connected ->
                            "H10 connected"
                        connectionState is BleConnectionState.Scanning ->
                            "Scanning for Polar H10..."
                        connectionState is BleConnectionState.Connecting ->
                            "Connecting..."
                        else -> "Disconnected"
                    }
                    val statusColor = when {
                        isRecording && (connectionState !is BleConnectionState.Connected || !isEcgDataFlowing) -> MedicalOrange
                        signalQuality.state == SignalQualityState.POOR_SKIN_CONTACT -> MedicalRed
                        signalQuality.state == SignalQualityState.MOTION_ARTIFACT -> MedicalOrange
                        isRecording -> MedicalRed
                        connectionState is BleConnectionState.Connected -> MedicalGreen
                        connectionState is BleConnectionState.Scanning || connectionState is BleConnectionState.Connecting -> MedicalOrange
                        else -> clinicalColors().textSecondary
                    }
                    Text(
                        text = statusSub,
                        fontSize = 11.sp,
                        fontWeight = if (connectionState is BleConnectionState.Connected || isRecording) FontWeight.SemiBold else FontWeight.Normal,
                        color = statusColor
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                val hours = recordingDurationSeconds / 3600
                val mins = (recordingDurationSeconds % 3600) / 60
                val secs = recordingDurationSeconds % 60
                val timerString = if (hours > 0L) {
                    String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
                } else {
                    String.format(Locale.US, "%02d:%02d", mins, secs)
                }

                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(if (isRecording) MedicalRed else MedicalTeal)
                        .clickable {
                            if (isRecording) {
                                showStopConfirmationDialog = true
                            } else {
                                onToggleRecording()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("topbar_corner_rec_btn"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                        contentDescription = if (isRecording) "Stop Recording" else "Start Recording",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isRecording) "STOP ($timerString)" else "START REC",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Streamlined Action Row: Connect/Disconnect, Conditional Permissions Button, Advanced Settings
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TopBarPillButton(
                    icon = {
                        Box(contentAlignment = Alignment.TopEnd) {
                            Icon(
                                imageVector = if (connectionState is BleConnectionState.Connected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                                contentDescription = "Bluetooth Connection",
                                tint = if (connectionState is BleConnectionState.Connected) MedicalTeal else clinicalColors().textPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            if (connectionState is BleConnectionState.Connected) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(MedicalGreen)
                                )
                            }
                        }
                    },
                    label = when (connectionState) {
                        is BleConnectionState.Connected -> "Disconnect"
                        is BleConnectionState.Connecting -> "Connecting"
                        is BleConnectionState.Scanning -> "Scanning"
                        else -> "Connect"
                    },
                    borderColor = if (connectionState is BleConnectionState.Connected) MedicalTeal.copy(alpha = 0.45f) else clinicalColors().border,
                    backgroundColor = if (connectionState is BleConnectionState.Connected) MedicalTeal.copy(alpha = 0.08f) else clinicalColors().cardBg,
                    textColor = if (connectionState is BleConnectionState.Connected) MedicalTeal else clinicalColors().textPrimary,
                    onClick = {
                        if (connectionState is BleConnectionState.Connected) {
                            showDisconnectConfirmationDialog = true
                        } else {
                            onToggleConnection()
                        }
                    },
                    testTag = "topbar_btn_bluetooth",
                    modifier = Modifier.weight(1f)
                )

                // Show permissions button ONLY when something is missing
                if (!allSurvivalPermissionsGranted) {
                    TopBarPillButton(
                        icon = {
                            Box(contentAlignment = Alignment.TopEnd) {
                                Icon(
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = "Missing Permissions",
                                    tint = MedicalRed,
                                    modifier = Modifier.size(18.dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(MedicalRed)
                                )
                            }
                        },
                        label = "Permissions",
                        borderColor = MedicalRed.copy(alpha = 0.5f),
                        backgroundColor = MedicalRed.copy(alpha = 0.08f),
                        textColor = MedicalRed,
                        onClick = onOpenPermissionsGuard,
                        testTag = "topbar_btn_permissions_guard",
                        modifier = Modifier.weight(1f)
                    )
                }

                TopBarPillButton(
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Advanced Settings",
                            tint = clinicalColors().textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    label = "Advanced",
                    borderColor = clinicalColors().border,
                    backgroundColor = clinicalColors().cardBg,
                    textColor = clinicalColors().textPrimary,
                    onClick = onOpenAdvancedSettings,
                    testTag = "topbar_btn_advanced_settings"
                )
            }
        }
        HorizontalDivider(color = clinicalColors().border.copy(alpha = 0.8f), thickness = 1.dp)
    }
}

@Composable
private fun TopBarPillButton(
    icon: @Composable () -> Unit,
    label: String,
    borderColor: Color,
    backgroundColor: Color,
    textColor: Color,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(backgroundColor)
            .border(BorderStroke(1.dp, borderColor), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(testTag),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon()
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            fontSize = 12.sp,
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}
