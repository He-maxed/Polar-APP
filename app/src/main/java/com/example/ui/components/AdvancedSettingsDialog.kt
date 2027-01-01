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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ble.BleDiagnosticsLog
import com.example.ble.RootKeepAliveState
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalTeal

/**
 * Advanced Settings Dialog containing optional Root / KernelSU / Magisk keep-alive guard
 * and direct access to system app settings.
 */
@Composable
fun AdvancedSettingsDialog(
    darkTheme: Boolean = false,
    onToggleDarkTheme: (Boolean) -> Unit = {},
    rootKeepAliveState: RootKeepAliveState,
    allSurvivalPermissionsGranted: Boolean,
    onOpenPermissionsGuard: () -> Unit,
    onEnableRootKeepAlive: () -> Unit,
    onDisableRootKeepAlive: () -> Unit,
    onResetBleAndForgetDevice: () -> Unit = {},
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val bleLogEntries by BleDiagnosticsLog.entries.collectAsState()
    val clipboardManager = LocalClipboardManager.current
    var copiedNotice by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Advanced Settings",
                    tint = MedicalTeal,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Advanced Settings",
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = clinicalColors().textPrimary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Appearance: light clinical view is the default; dark mode is opt-in and persisted
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(clinicalColors().cardBg)
                        .border(
                            BorderStroke(1.dp, if (darkTheme) MedicalTeal.copy(alpha = 0.45f) else clinicalColors().border),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (darkTheme) Icons.Default.DarkMode else Icons.Default.LightMode,
                            contentDescription = "Theme",
                            tint = if (darkTheme) MedicalTeal else clinicalColors().textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Dark Mode",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = clinicalColors().textPrimary
                            )
                            Text(
                                text = if (darkTheme) "Dark clinical view enabled" else "Light clinical high-contrast (default)",
                                fontSize = 11.sp,
                                color = clinicalColors().textSecondary,
                                lineHeight = 14.sp
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = darkTheme,
                        onCheckedChange = onToggleDarkTheme,
                        modifier = Modifier.testTag("switch_dark_mode")
                    )
                }

                // Standard background permissions status summary
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(clinicalColors().cardBg)
                        .border(
                            BorderStroke(1.dp, if (allSurvivalPermissionsGranted) MedicalGreen.copy(alpha = 0.35f) else clinicalColors().border),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Background Permissions",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = clinicalColors().textPrimary
                        )
                        Text(
                            text = if (allSurvivalPermissionsGranted) {
                                "Bluetooth, notifications, and battery exemption are active."
                            } else {
                                "Some background permissions are missing."
                            },
                            fontSize = 11.sp,
                            color = if (allSurvivalPermissionsGranted) MedicalGreen else MedicalOrange,
                            lineHeight = 14.sp
                        )
                    }
                    if (!allSurvivalPermissionsGranted) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                onDismiss()
                                onOpenPermissionsGuard()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_adv_open_perms")
                        ) {
                            Text("Review", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Optional Root / KernelSU / Magisk Keep-Alive Guard
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(clinicalColors().cardBg)
                        .border(
                            BorderStroke(
                                1.dp,
                                when {
                                    rootKeepAliveState.isEnabled -> MedicalGreen.copy(alpha = 0.4f)
                                    rootKeepAliveState.rootAvailable -> MedicalOrange.copy(alpha = 0.45f)
                                    else -> clinicalColors().border
                                }
                            ),
                            RoundedCornerShape(10.dp)
                        )
                        .padding(12.dp)
                        .testTag("section_advanced_root_guard"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (rootKeepAliveState.isEnabled) Icons.Default.CheckCircle else Icons.Default.Security,
                                contentDescription = "Optional Root Keep-Alive Guard",
                                tint = when {
                                    rootKeepAliveState.isEnabled -> MedicalGreen
                                    rootKeepAliveState.rootAvailable -> MedicalOrange
                                    else -> clinicalColors().textSecondary
                                },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = "Root / KSU / Magisk Guard",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = clinicalColors().textPrimary
                                )
                                Text(
                                    text = rootKeepAliveState.statusMessage,
                                    fontSize = 11.sp,
                                    color = clinicalColors().textSecondary,
                                    lineHeight = 14.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))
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
                        text = "Optional for rooted devices only. Standard non-root mode uses Android's foreground service and wake lock. Root guard additionally applies Doze, AppOps, and OOM protection if you enable it.",
                        fontSize = 11.sp,
                        color = clinicalColors().textSecondary,
                        lineHeight = 15.sp
                    )
                }

                // BLE Connection Reset & Copyable Diagnostics Log
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(clinicalColors().cardBg)
                        .border(BorderStroke(1.dp, clinicalColors().border), RoundedCornerShape(10.dp))
                        .padding(12.dp)
                        .testTag("section_ble_diagnostics"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "BLE Diagnostics (${bleLogEntries.size} events)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = clinicalColors().textPrimary
                    )
                    Text(
                        text = "If Polar H10 disconnects or stalls, copy this log or reset the saved sensor session.",
                        fontSize = 11.sp,
                        color = clinicalColors().textSecondary,
                        lineHeight = 14.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(BleDiagnosticsLog.exportText()))
                                copiedNotice = true
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("btn_copy_ble_log")
                        ) {
                            Text(
                                text = if (copiedNotice) "Copied" else "Copy Log",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                BleDiagnosticsLog.clear()
                                copiedNotice = false
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_clear_ble_log")
                        ) {
                            Text("Clear", fontSize = 11.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = onResetBleAndForgetDevice,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("btn_reset_ble_stack")
                    ) {
                        Text(
                            text = "Reset BLE / Forget Saved H10",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MedicalOrange
                        )
                    }
                    val logPreviewText = remember(bleLogEntries) {
                        if (bleLogEntries.isEmpty()) {
                            "No BLE events recorded yet."
                        } else {
                            bleLogEntries.takeLast(20).joinToString("\n")
                        }
                    }
                    Text(
                        text = logPreviewText,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = clinicalColors().textSecondary,
                        lineHeight = 13.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(clinicalColors().bg)
                            .padding(8.dp)
                            .testTag("text_ble_log_preview")
                    )
                }

                Text(
                    text = "Notice: This app provides automated estimates and trends only. Reports are not clinician-reviewed.",
                    fontSize = 11.sp,
                    color = clinicalColors().textSecondary,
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
                    .testTag("btn_adv_done")
            ) {
                Text("Done", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onOpenAppSettings,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_adv_app_settings")
            ) {
                Text("App Settings")
            }
        }
    )
}
