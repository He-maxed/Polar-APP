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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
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
import com.example.dsp.HeartRateRecoveryTracker
import com.example.dsp.HrrStage
import com.example.dsp.HrrState
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.clinicalColors
import java.util.Locale

@Composable
fun HeartRateRecoveryCard(
    state: HrrState,
    liveHeartRateBpm: Int,
    onStartExercise: () -> Unit,
    onStartRecovery: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    val shownHr = if (liveHeartRateBpm > 0) liveHeartRateBpm else state.currentHrBpm
    val stageColor = when (state.stage) {
        HrrStage.IDLE -> MedicalTeal
        HrrStage.EXERCISING -> MedicalOrange
        HrrStage.RECOVERING -> MedicalGreen
        HrrStage.COMPLETE -> MedicalTeal
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_heart_rate_recovery"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.border)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Timer,
                        contentDescription = null,
                        tint = stageColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Heart Rate Recovery",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = "Measures 1-min & 2-min drop after exercise",
                            fontSize = 11.sp,
                            color = palette.textSecondary
                        )
                    }
                }
                Text(
                    text = state.stage.label,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = stageColor,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(stageColor.copy(alpha = 0.14f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            // Metrics grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HrrMetricTile(
                    label = "Live HR",
                    value = if (shownHr > 0) "$shownHr" else "--",
                    unit = "bpm",
                    accent = palette.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                HrrMetricTile(
                    label = "Peak HR",
                    value = if (state.peakHrBpm > 0) "${state.peakHrBpm}" else "--",
                    unit = "bpm",
                    accent = MedicalRed,
                    modifier = Modifier.weight(1f)
                )
                HrrMetricTile(
                    label = "1-Min Drop",
                    value = state.hrr1Bpm?.let { if (it >= 0) "-$it" else "+${-it}" } ?: "--",
                    unit = "HRR1",
                    accent = MedicalGreen,
                    modifier = Modifier.weight(1f)
                )
                HrrMetricTile(
                    label = "2-Min Drop",
                    value = state.hrr2Bpm?.let { if (it >= 0) "-$it" else "+${-it}" } ?: "--",
                    unit = "HRR2",
                    accent = MedicalTeal,
                    modifier = Modifier.weight(1f)
                )
            }

            // Timer progress during recovery
            if (state.stage == HrrStage.RECOVERING || state.stage == HrrStage.COMPLETE) {
                val progress = (state.elapsedRecoverySec.toFloat() / HeartRateRecoveryTracker.TWO_MIN_SEC.toFloat()).coerceIn(0f, 1f)
                val remSec = (HeartRateRecoveryTracker.TWO_MIN_SEC - state.elapsedRecoverySec).coerceAtLeast(0L)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (state.stage == HrrStage.COMPLETE) "Recovery test finished" else "Rest quietly & breathe normally",
                            fontSize = 11.sp,
                            color = palette.textSecondary
                        )
                        Text(
                            text = String.format(Locale.US, "%d:%02d left", remSec / 60, remSec % 60),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = stageColor
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        color = stageColor,
                        trackColor = palette.subtleBg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                }
            } else if (state.stage == HrrStage.EXERCISING) {
                val exMins = state.elapsedExerciseSec / 60
                val exSecs = state.elapsedExerciseSec % 60
                Text(
                    text = String.format(Locale.US, "Exercise timer: %d:%02d — tap Stop & Start Recovery right when you finish.", exMins, exSecs),
                    fontSize = 12.sp,
                    color = MedicalOrange,
                    fontWeight = FontWeight.Medium
                )
            }

            // Action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (state.stage) {
                    HrrStage.IDLE -> {
                        Button(
                            onClick = onStartExercise,
                            colors = ButtonDefaults.buttonColors(containerColor = MedicalTeal),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("btn_hrr_start_exercise")
                        ) {
                            Text("Start Exercise", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    HrrStage.EXERCISING -> {
                        Button(
                            onClick = onStartRecovery,
                            colors = ButtonDefaults.buttonColors(containerColor = MedicalGreen),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("btn_hrr_start_recovery")
                        ) {
                            Text("Stop & Measure Recovery", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = onReset,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("btn_hrr_reset")
                        ) {
                            Text("Reset", fontSize = 12.sp)
                        }
                    }
                    HrrStage.RECOVERING, HrrStage.COMPLETE -> {
                        OutlinedButton(
                            onClick = onReset,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("btn_hrr_reset")
                        ) {
                            Text("Reset Test", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                }
            }

            Text(
                text = "Automated estimate from live Polar H10 heart rate · Not clinician-reviewed.",
                fontSize = 10.sp,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun HrrMetricTile(
    label: String,
    value: String,
    unit: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardBg)
            .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, fontSize = 9.sp, color = palette.textSecondary, fontWeight = FontWeight.Medium, maxLines = 1)
        Text(text = value, fontSize = 16.sp, color = accent, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(text = unit, fontSize = 9.sp, color = palette.textSecondary, maxLines = 1)
    }
}
