package com.example.ui.components

import android.graphics.Paint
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
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.RhythmEvent
import com.example.model.StSegmentPoint
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalBlue
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalRed
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Dedicated ST-Segment Deviation Chart (in µV / mm at J+60ms & J+80ms).
 * Completely separated from arrhythmia / ectopy tracking.
 */
@Composable
fun StSegmentChart(
    stPoints: List<StSegmentPoint>,
    stEvents: List<RhythmEvent> = emptyList(),
    modifier: Modifier = Modifier
) {
    val meanStUv = if (stPoints.isNotEmpty()) stPoints.map { it.stLevelUv }.average().toFloat() else 0f
    val meanSt80Uv = if (stPoints.isNotEmpty()) stPoints.map { it.st80LevelUv }.average().toFloat() else 0f

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_st_segment_chart"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = ClinicalSurface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Timeline,
                        contentDescription = null,
                        tint = MedicalBlue,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "ST-Segment Trend (trend only)",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = ClinicalTextPrimary
                    )
                }

                val isAbnormal = stPoints.isNotEmpty() && (abs(meanStUv) >= 100f || stEvents.isNotEmpty())
                Text(
                    text = if (stPoints.isNotEmpty()) {
                        String.format(Locale.US, "Mean: %+.0f µV", meanStUv)
                    } else "N/A",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isAbnormal) MedicalRed else MedicalGreen
                )
            }

            Text(
                text = "Single-lead trend only — not diagnostic for ischemia. Confirm ST changes on a 12-lead ECG.",
                fontSize = 11.sp,
                color = ClinicalTextSecondary,
                modifier = Modifier.testTag("label_st_trend_only")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (stPoints.isNotEmpty()) {
                        String.format(Locale.US, "ST60: %+.0f µV • ST80: %+.0f µV", meanStUv, meanSt80Uv)
                    } else {
                        "ST60: - • ST80: -"
                    },
                    fontSize = 11.sp,
                    color = ClinicalTextSecondary
                )
                Text(
                    text = if (stEvents.isEmpty()) "0 ST shifts (>= ±100 µV)" else "${stEvents.size} ST shift episode(s)",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (stEvents.isNotEmpty()) MedicalRed else ClinicalTextSecondary
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(125.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White)
                    .border(BorderStroke(1.dp, ClinicalBorder), RoundedCornerShape(8.dp))
                    .padding(6.dp)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val leftM = 46f
                    val rightM = 8f
                    val topM = 8f
                    val botM = 18f
                    val plotW = (w - leftM - rightM).coerceAtLeast(1f)
                    val plotH = (h - topM - botM).coerceAtLeast(1f)

                    val minUv = -250f
                    val maxUv = 250f
                    val range = maxUv - minUv

                    fun yForUv(uv: Float): Float {
                        val norm = ((uv.coerceIn(minUv, maxUv) - minUv) / range)
                        return (topM + plotH) - norm * plotH
                    }

                    val labelPaint = Paint().apply {
                        color = android.graphics.Color.rgb(100, 116, 139)
                        textSize = 9.sp.toPx()
                        isAntiAlias = true
                    }

                    // Reference grid: +200, +100 (clinical thresh), 0 (isoelectric), -100 (clinical thresh), -200
                    listOf(200, 100, 0, -100, -200).forEach { uv ->
                        val y = yForUv(uv.toFloat())
                        val isThresh = abs(uv) == 100
                        val isZero = uv == 0
                        drawLine(
                            color = when {
                                isThresh -> MedicalRed.copy(alpha = 0.45f)
                                isZero -> Color(0xFFCBD5E1)
                                else -> Color(0xFFF1F5F9)
                            },
                            start = Offset(leftM, y),
                            end = Offset(w - rightM, y),
                            strokeWidth = if (isZero) 1.4f else 1f,
                            pathEffect = if (isThresh) PathEffect.dashPathEffect(floatArrayOf(6f, 4f)) else null
                        )
                        drawContext.canvas.nativeCanvas.drawText("${uv}µV", 2f, y + 3f, labelPaint)
                    }

                    if (stPoints.isEmpty()) {
                        drawContext.canvas.nativeCanvas.drawText(
                            "N/A — Clean sinus beats required for ST level",
                            leftM + 10f,
                            topM + plotH * 0.52f,
                            labelPaint
                        )
                    } else if (stPoints.size == 1) {
                        val cx = leftM + plotW * 0.5f
                        val cy = yForUv(stPoints.first().stLevelUv)
                        drawCircle(color = MedicalBlue, radius = 5f, center = Offset(cx, cy))
                    } else {
                        val startMs = stPoints.first().timestampMs
                        val endMs = stPoints.last().timestampMs
                        val spanMs = (endMs - startMs).coerceAtLeast(1000L).toFloat()

                        val st60Path = Path()
                        val st80Path = Path()
                        stPoints.forEachIndexed { i, pt ->
                            val frac = (pt.timestampMs - startMs).toFloat() / spanMs
                            val x = leftM + (frac * plotW).coerceIn(0f, plotW)
                            val y60 = yForUv(pt.stLevelUv)
                            val y80 = yForUv(pt.st80LevelUv)
                            if (i == 0) {
                                st60Path.moveTo(x, y60)
                                st80Path.moveTo(x, y80)
                            } else {
                                st60Path.lineTo(x, y60)
                                st80Path.lineTo(x, y80)
                            }
                        }
                        drawPath(path = st80Path, color = Color(0xFF7C3AED).copy(alpha = 0.55f), style = Stroke(width = 1.6f))
                        drawPath(path = st60Path, color = MedicalBlue, style = Stroke(width = 2.2f))

                        val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
                        drawContext.canvas.nativeCanvas.drawText(tf.format(Date(startMs)), leftM, h - 2f, labelPaint)
                        drawContext.canvas.nativeCanvas.drawText(tf.format(Date(endMs)), leftM + plotW - 26f, h - 2f, labelPaint)
                    }
                }
            }

            if (stEvents.isNotEmpty()) {
                val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                stEvents.take(5).forEach { ev ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(ClinicalCardBg)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${ev.type.title}: ${ev.details}",
                            fontSize = 11.sp,
                            color = ClinicalTextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = tf.format(Date(ev.startTimestampMs)),
                            fontSize = 11.sp,
                            color = ClinicalTextSecondary
                        )
                    }
                }
            }
        }
    }
}
