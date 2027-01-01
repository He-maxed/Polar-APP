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
import androidx.compose.material.icons.filled.SelfImprovement
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dsp.BreathPhase
import com.example.dsp.BreathingPreset
import com.example.dsp.GuidedBreathingEngine
import com.example.dsp.LiveBreathingHrvStats
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.clinicalColors
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun GuidedBreathingCard(
    liveHeartRateBpm: Int,
    liveHrvStats: LiveBreathingHrvStats,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    var isRunning by remember { mutableStateOf(false) }
    var selectedPreset by remember { mutableStateOf(BreathingPreset.COHERENCE) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(isRunning, selectedPreset) {
        if (!isRunning) return@LaunchedEffect
        val startNanos = System.nanoTime()
        while (isRunning) {
            elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000f
            delay(33L) // ~30 fps smooth pacer
        }
    }

    val frame = remember(selectedPreset, elapsedSec) {
        GuidedBreathingEngine.frameAt(selectedPreset, elapsedSec)
    }

    val phaseColor = when {
        !isRunning -> MedicalTeal
        frame.phase == BreathPhase.INHALE -> MedicalTeal
        frame.phase == BreathPhase.EXHALE -> MedicalGreen
        else -> palette.textSecondary
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_guided_breathing"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.border)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.SelfImprovement,
                    contentDescription = null,
                    tint = MedicalTeal,
                    modifier = Modifier.size(22.dp)
                )
                Column {
                    Text(
                        text = "Guided Breathing & Live HRV",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = selectedPreset.subtitle,
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                }
            }

            // Preset chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BreathingPreset.entries.forEach { preset ->
                    val active = selectedPreset == preset
                    FilterChip(
                        selected = active,
                        onClick = {
                            selectedPreset = preset
                            elapsedSec = 0f
                        },
                        label = {
                            Text(
                                text = preset.title,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MedicalTeal,
                            selectedLabelColor = Color.White,
                            containerColor = palette.cardBg,
                            labelColor = palette.textSecondary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("chip_breath_${preset.name.lowercase(Locale.US)}")
                    )
                }
            }

            // Animated breathing orb
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(palette.cardBg)
                    .border(1.dp, palette.border, RoundedCornerShape(20.dp)),
                contentAlignment = Alignment.Center
            ) {
                val ringBg = palette.border
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val maxRadius = (minOf(size.width, size.height) * 0.42f)
                    val outerRadius = maxRadius * (if (isRunning) frame.expansion else 0.62f)
                    val glowRadius = (outerRadius * 1.18f).coerceAtMost(maxRadius * 1.15f)

                    drawCircle(
                        color = ringBg,
                        radius = maxRadius,
                        center = center,
                        style = Stroke(width = 2.5f)
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                phaseColor.copy(alpha = 0.42f),
                                phaseColor.copy(alpha = 0.08f),
                                Color.Transparent
                            ),
                            center = center,
                            radius = glowRadius
                        ),
                        radius = glowRadius,
                        center = center
                    )
                    drawCircle(
                        color = phaseColor.copy(alpha = 0.22f),
                        radius = outerRadius,
                        center = center
                    )
                    drawCircle(
                        color = phaseColor,
                        radius = outerRadius,
                        center = center,
                        style = Stroke(width = 4f)
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (isRunning) frame.phase.label else "Ready",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (isRunning) {
                            String.format(Locale.US, "%.1f s · Cycle %d", frame.phaseRemainingSec, frame.completedCycles + 1)
                        } else {
                            "Tap Start to pace breaths"
                        },
                        fontSize = 12.sp,
                        color = palette.textSecondary
                    )
                }
            }

            // Live HR & HRV readout tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BreathStatTile(
                    label = "Live HR",
                    value = if (liveHeartRateBpm > 0) "$liveHeartRateBpm bpm" else "--",
                    modifier = Modifier.weight(1f)
                )
                BreathStatTile(
                    label = "RMSSD",
                    value = if (liveHrvStats.rollingRmssdMs > 0f) {
                        String.format(Locale.US, "%.0f ms", liveHrvStats.rollingRmssdMs)
                    } else "--",
                    modifier = Modifier.weight(1f)
                )
                BreathStatTile(
                    label = "HR Swing",
                    value = if (liveHrvStats.hrAmplitudeBpm > 0) "${liveHrvStats.hrAmplitudeBpm} bpm" else "--",
                    modifier = Modifier.weight(1f)
                )
            }

            Button(
                onClick = {
                    if (isRunning) {
                        isRunning = false
                    } else {
                        elapsedSec = 0f
                        isRunning = true
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRunning) MedicalRed else MedicalTeal
                ),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_breathing_toggle")
            ) {
                Text(
                    text = if (isRunning) "Stop Pacer" else "Start Guided Breathing",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }

            Text(
                text = "Live HR & RMSSD are automated estimates from recent Polar H10 beats · Relaxation aid only.",
                fontSize = 10.sp,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun BreathStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.subtleBg)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, fontSize = 10.sp, color = palette.textSecondary, fontWeight = FontWeight.Medium)
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = value, fontSize = 13.sp, color = palette.textPrimary, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}
