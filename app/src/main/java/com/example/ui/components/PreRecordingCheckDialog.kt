package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dsp.PreCheckVerdict
import com.example.dsp.PreRecordingCheckResult
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.clinicalColors

@Composable
fun PreRecordingCheckDialog(
    result: PreRecordingCheckResult,
    liveSamplesMv: FloatArray,
    onStartRecording: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = clinicalColors()
    val (accentColor, statusIcon) = when (result.verdict) {
        PreCheckVerdict.READY -> MedicalGreen to Icons.Default.CheckCircle
        PreCheckVerdict.CAUTION -> MedicalOrange to Icons.Default.WarningAmber
        PreCheckVerdict.POOR -> MedicalRed to Icons.Default.ErrorOutline
        PreCheckVerdict.NO_SIGNAL -> MedicalTeal to Icons.Default.Sensors
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = RoundedCornerShape(24.dp),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = statusIcon,
                    contentDescription = result.verdict.label,
                    tint = accentColor,
                    modifier = Modifier.size(26.dp)
                )
                Column {
                    Text(
                        text = "Pre-Recording Check",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.textSecondary
                    )
                    Text(
                        text = result.headline,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Live mini waveform preview
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(78.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.paperBg)
                        .border(BorderStroke(1.dp, accentColor.copy(alpha = 0.4f)), RoundedCornerShape(16.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val w = size.width
                        val h = size.height
                        drawLine(
                            color = palette.paperGridMinor,
                            start = Offset(0f, h / 2f),
                            end = Offset(w, h / 2f),
                            strokeWidth = 1f
                        )
                        val takeCount = 520.coerceAtMost(liveSamplesMv.size)
                        if (takeCount >= 10) {
                            val startIdx = liveSamplesMv.size - takeCount
                            val path = Path()
                            val scaleY = h * 0.28f
                            val midY = h * 0.55f
                            for (i in 0 until takeCount) {
                                val x = (i.toFloat() / (takeCount - 1).toFloat()) * w
                                val v = liveSamplesMv[startIdx + i].takeIf { it.isFinite() } ?: 0f
                                val y = (midY - v * scaleY).coerceIn(4f, h - 4f)
                                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                            }
                            drawPath(
                                path = path,
                                color = accentColor,
                                style = Stroke(width = 2.4f, cap = StrokeCap.Round)
                            )
                        }
                    }
                }

                // Signal quality bar
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Signal quality",
                            fontSize = 11.sp,
                            color = palette.textSecondary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${result.cleanPercent.toInt()}% clean · Noise ${result.noisePercent}%",
                            fontSize = 11.sp,
                            color = accentColor,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    LinearProgressIndicator(
                        progress = { (result.cleanPercent / 100f).coerceIn(0f, 1f) },
                        color = accentColor,
                        trackColor = palette.subtleBg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                }

                // Contact & HR status pills
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val contactText = when {
                        !result.isConnected -> "Disconnected"
                        result.bleContactDetected == true -> "Skin contact OK"
                        result.bleContactDetected == false -> "No contact"
                        else -> "Checking..."
                    }
                    CheckPill(
                        label = "Strap",
                        value = contactText,
                        modifier = Modifier.weight(1f)
                    )
                    CheckPill(
                        label = "Live HR",
                        value = if (result.heartRateBpm > 0) "${result.heartRateBpm} bpm" else "--",
                        modifier = Modifier.weight(1f)
                    )
                }

                Text(
                    text = result.guidance,
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    lineHeight = 17.sp
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onStartRecording,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (result.canStartCleanly) MedicalTeal else MedicalOrange
                ),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_precheck_start_recording")
            ) {
                Text(
                    text = if (result.canStartCleanly) "Start Recording" else "Start Anyway",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("btn_precheck_cancel")
            ) {
                Text("Cancel", fontSize = 13.sp)
            }
        }
    )
}

@Composable
private fun CheckPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardBg)
            .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(text = label, fontSize = 10.sp, color = palette.textSecondary)
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = value, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
    }
}
