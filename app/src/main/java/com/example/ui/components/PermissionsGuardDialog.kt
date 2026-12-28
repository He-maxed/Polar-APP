package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ble.RootKeepAliveState
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal

/**
 * Survival & Clinical Reliability Permissions Guard Dialog.
 * Ensures 24/7 background ECG streaming & permanent notification survival using standard
 * Android Foreground Service + WakeLock + Battery Optimization Exemption, with an optional
 * Root / KernelSU / Magisk background keep-alive guard for rooted devices.
 */
@Composable
fun PermissionsGuardDialog(
    hasBluetoothPermission: Boolean,
    hasNotificationPermission: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    rootKeepAliveState: RootKeepAliveState = RootKeepAliveState(),
    onRequestBluetooth: () -> Unit,
    onRequestNotification: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onEnableRootKeepAlive: () -> Unit = {},
    onDisableRootKeepAlive: () -> Unit = {},
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = "24/7 Clinical Guardian",
                    tint = MedicalTeal,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "24/7 Holter Survival & Permissions",
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = ClinicalTextPrimary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "To ensure Live ECG never drops and every PVC, PAC, and SVT is captured cleanly—even when the screen locks—grant Android's standard background survival permissions:",
                    fontSize = 12.sp,
                    color = ClinicalTextSecondary,
                    lineHeight = 17.sp
                )

                PermissionStatusRow(
                    icon = Icons.Default.Bluetooth,
                    title = "Polar BLE Scan & Connect",
                    subtitle = "Required for 130 Hz real-time ECG & ACC stream + auto-reconnect",
                    granted = hasBluetoothPermission,
                    buttonText = "Grant",
                    testTag = "btn_perm_bluetooth",
                    onAction = onRequestBluetooth
                )

                PermissionStatusRow(
                    icon = Icons.Default.NotificationsActive,
                    title = "Permanent Holter Notification",
                    subtitle = "Keeps Foreground Guardian Service pinned in Android OS",
                    granted = hasNotificationPermission,
                    buttonText = "Enable",
                    testTag = "btn_perm_notification",
                    onAction = onRequestNotification
                )

                PermissionStatusRow(
                    icon = Icons.Default.BatteryChargingFull,
                    title = "Unrestricted Battery Usage",
                    subtitle = "Prevents Doze Mode from pausing live ECG & PVC capture",
                    granted = isIgnoringBatteryOptimizations,
                    buttonText = "Allow",
                    testTag = "btn_perm_battery",
                    onAction = onRequestBatteryOptimization
                )

                // Optional Root / KernelSU / Magisk Keep-Alive
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ClinicalCardBg)
                        .border(
                            BorderStroke(
                                1.dp,
                                when {
                                    rootKeepAliveState.isEnabled -> MedicalGreen.copy(alpha = 0.4f)
                                    rootKeepAliveState.rootAvailable -> MedicalOrange.copy(alpha = 0.45f)
                                    else -> ClinicalBorder
                                }
                            ),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (rootKeepAliveState.isEnabled) Icons.Default.CheckCircle else Icons.Default.Security,
                            contentDescription = "Optional Root Keep-Alive",
                            tint = when {
                                rootKeepAliveState.isEnabled -> MedicalGreen
                                rootKeepAliveState.rootAvailable -> MedicalOrange
                                else -> ClinicalTextSecondary
                            },
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Root / KSU / Magisk Guard (Optional)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = ClinicalTextPrimary
                            )
                            Text(
                                text = rootKeepAliveState.statusMessage,
                                fontSize = 11.sp,
                                color = ClinicalTextSecondary,
                                lineHeight = 14.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))
                    if (rootKeepAliveState.isEnabled) {
                        OutlinedButton(
                            onClick = onDisableRootKeepAlive,
                            enabled = !rootKeepAliveState.isBusy,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_perm_root_disable")
                        ) {
                            Text("Disable", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = onEnableRootKeepAlive,
                            enabled = !rootKeepAliveState.isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (rootKeepAliveState.rootAvailable) MedicalOrange else MedicalTeal
                            ),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_perm_root_enable")
                        ) {
                            Text(
                                text = if (rootKeepAliveState.isBusy) "..." else "Enable",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Text(
                    text = "Standard non-root mode uses Android Foreground Connected-Device Service + Partial WakeLock. Root / KernelSU / Magisk is completely optional and only applies Doze, AppOps, and OOM protection if you enable it.",
                    fontSize = 11.sp,
                    color = ClinicalTextSecondary,
                    lineHeight = 15.sp
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_perm_done")
            ) {
                Text("Done", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onOpenAppSettings,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_perm_app_settings")
            ) {
                Text("App Settings")
            }
        }
    )
}

@Composable
private fun PermissionStatusRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    buttonText: String,
    testTag: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(ClinicalCardBg)
            .border(
                BorderStroke(1.dp, if (granted) MedicalGreen.copy(alpha = 0.35f) else ClinicalBorder),
                RoundedCornerShape(10.dp)
            )
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else icon,
                contentDescription = title,
                tint = if (granted) MedicalGreen else MedicalRed,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = title,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = ClinicalTextPrimary
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = ClinicalTextSecondary,
                    lineHeight = 14.sp
                )
            }
        }

        if (!granted) {
            Spacer(modifier = Modifier.width(6.dp))
            Button(
                onClick = onAction,
                colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag(testTag)
            ) {
                Text(buttonText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            Spacer(modifier = Modifier.width(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Active",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MedicalGreen
                )
            }
        }
    }
}
