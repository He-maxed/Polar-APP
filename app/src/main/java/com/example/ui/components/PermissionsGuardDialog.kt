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
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal

/**
 * Standard Android Survival & Permissions Dialog.
 * Root / KernelSU / Magisk keep-alive guard lives in AdvancedSettingsDialog.
 */
@Composable
fun PermissionsGuardDialog(
    hasBluetoothPermission: Boolean,
    hasNotificationPermission: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    onRequestBluetooth: () -> Unit,
    onRequestNotification: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = "Holter Permissions",
                    tint = MedicalTeal,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Background Permissions",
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
                    text = "Grant these permissions so recordings continue smoothly while the screen is locked.",
                    fontSize = 12.sp,
                    color = ClinicalTextSecondary,
                    lineHeight = 17.sp
                )

                PermissionStatusRow(
                    icon = Icons.Default.Bluetooth,
                    title = "Bluetooth Scan & Connect",
                    subtitle = "Connect to Polar H10 for 130 Hz ECG and auto-reconnect",
                    granted = hasBluetoothPermission,
                    buttonText = "Grant",
                    testTag = "btn_perm_bluetooth",
                    onAction = onRequestBluetooth
                )

                PermissionStatusRow(
                    icon = Icons.Default.NotificationsActive,
                    title = "Notifications",
                    subtitle = "Keeps the foreground service active and posts disconnect/battery alerts",
                    granted = hasNotificationPermission,
                    buttonText = "Enable",
                    testTag = "btn_perm_notification",
                    onAction = onRequestNotification
                )

                PermissionStatusRow(
                    icon = Icons.Default.BatteryChargingFull,
                    title = "Unrestricted Battery",
                    subtitle = "Prevents Doze mode from interrupting long recordings",
                    granted = isIgnoringBatteryOptimizations,
                    buttonText = "Allow",
                    testTag = "btn_perm_battery",
                    onAction = onRequestBatteryOptimization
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
            Text(
                text = "Active",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = MedicalGreen
            )
        }
    }
}
