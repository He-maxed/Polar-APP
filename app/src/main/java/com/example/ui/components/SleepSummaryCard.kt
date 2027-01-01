package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dsp.BodyPosition
import com.example.dsp.SleepSummary
import com.example.ui.theme.MedicalBlue
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.clinicalColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SleepSummaryCard(
    summary: SleepSummary,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_sleep_summary"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.border)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Bedtime,
                        contentDescription = null,
                        tint = MedicalBlue,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = if (summary.isLikelyOvernight) "Overnight Sleep Summary" else "Rest & Sleep Summary",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = String.format(Locale.US, "Duration: %.1f h", summary.durationHours),
                            fontSize = 11.sp,
                            color = palette.textSecondary
                        )
                    }
                }
            }

            // Key overnight vitals
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SleepStatTile(
                    label = "Lowest HR",
                    value = if (summary.lowestHrBpm > 0) "${summary.lowestHrBpm} bpm" else "-",
                    sub = if (summary.lowestHrBpm > 0 && summary.lowestHrTimeMs > 0L) timeFmt.format(Date(summary.lowestHrTimeMs)) else "N/A",
                    accent = MedicalBlue,
                    modifier = Modifier.weight(1f)
                )
                SleepStatTile(
                    label = "Overnight HRV",
                    value = if (summary.hrvRmssdMs > 0f) {
                        String.format(Locale.US, "%.0f ms", summary.hrvRmssdMs)
                    } else if (summary.hrvSdnnMs > 0f) {
                        String.format(Locale.US, "%.0f ms", summary.hrvSdnnMs)
                    } else "-",
                    sub = if (summary.hrvRmssdMs > 0f) "RMSSD" else "SDNN",
                    accent = MedicalGreen,
                    modifier = Modifier.weight(1f)
                )
                SleepStatTile(
                    label = "Pauses",
                    value = "${summary.pauseCount}",
                    sub = if (summary.longestPauseMs > 0f) {
                        String.format(Locale.US, "Max %.1fs", summary.longestPauseMs / 1000f)
                    } else "None",
                    accent = if (summary.pauseCount > 0) MedicalRed else MedicalTeal,
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(color = palette.border)

            Text(
                text = "Estimated Body Position",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )

            if (!summary.hasPositionData || summary.positionBreakdown.isEmpty()) {
                Text(
                    text = "No accelerometer data recorded for this session. Keep H10 accelerometer streaming enabled overnight to estimate sleeping positions.",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    lineHeight = 16.sp
                )
            } else {
                // Stacked horizontal bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(16.dp)
                        .clip(RoundedCornerShape(8.dp))
                ) {
                    summary.positionBreakdown.forEach { item ->
                        Box(
                            modifier = Modifier
                                .weight(item.percent.coerceAtLeast(1f))
                                .height(16.dp)
                                .background(positionColor(item.position))
                        )
                    }
                }

                // Legend rows
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    summary.positionBreakdown.forEach { item ->
                        val c = positionColor(item.position)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(c)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = item.position.label,
                                    fontSize = 12.sp,
                                    color = palette.textPrimary
                                )
                            }
                            Text(
                                text = String.format(Locale.US, "%.0f%%", item.percent),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = palette.textPrimary
                            )
                        }
                    }
                }
            }

            Text(
                text = "Position estimated from Polar H10 accelerometer orientation · Automated summary, not clinician-reviewed.",
                fontSize = 10.sp,
                color = palette.textSecondary,
                lineHeight = 14.sp
            )
        }
    }
}

@Composable
private fun SleepStatTile(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.08f))
            .border(1.dp, accent.copy(alpha = 0.24f), RoundedCornerShape(14.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, fontSize = 10.sp, color = accent, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(text = value, fontSize = 14.sp, color = palette.textPrimary, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(text = sub, fontSize = 10.sp, color = palette.textSecondary, maxLines = 1)
    }
}

private fun positionColor(position: BodyPosition): Color = when (position) {
    BodyPosition.SUPINE -> MedicalBlue
    BodyPosition.LEFT_SIDE -> MedicalTeal
    BodyPosition.RIGHT_SIDE -> MedicalGreen
    BodyPosition.PRONE -> MedicalOrange
    BodyPosition.UPRIGHT -> MedicalRed
    BodyPosition.UNKNOWN -> MedicalBlue.copy(alpha = 0.4f)
}
