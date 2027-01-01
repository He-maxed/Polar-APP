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
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dsp.LongTermTrendsSummary
import com.example.dsp.TrendBucketPoint
import com.example.dsp.TrendGrouping
import com.example.ui.theme.MedicalBlue
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.clinicalColors
import java.util.Locale

@Composable
fun LongTermTrendsCard(
    summary: LongTermTrendsSummary,
    onSelectGrouping: (TrendGrouping) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("card_long_term_trends"),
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
                        imageVector = Icons.Default.TrendingUp,
                        contentDescription = null,
                        tint = MedicalTeal,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Long-Term Trends",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = "Resting HR, HRV (SDNN) & ectopic counts",
                            fontSize = 11.sp,
                            color = palette.textSecondary
                        )
                    }
                }
            }

            // Day / Week toggle with 48.dp touch target
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrendGrouping.entries.forEach { grouping ->
                    val selected = summary.grouping == grouping
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectGrouping(grouping) },
                        label = {
                            Text(
                                text = "By ${grouping.label}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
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
                            .testTag("chip_trend_${grouping.name.lowercase(Locale.US)}")
                    )
                }
            }

            if (summary.points.isEmpty()) {
                Text(
                    text = "Save one or more Holter recordings to see day-by-day and week-by-week trends for resting heart rate, HRV, and ectopic beats.",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    lineHeight = 17.sp
                )
                return@Column
            }

            // Summary KPI pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrendKpiTile(
                    label = "Avg Rest HR",
                    value = if (summary.avgRestingHrBpm > 0) "${summary.avgRestingHrBpm} bpm" else "-",
                    accent = MedicalBlue,
                    modifier = Modifier.weight(1f)
                )
                TrendKpiTile(
                    label = "Avg SDNN",
                    value = if (summary.avgHrvSdnnMs > 0f) String.format(Locale.US, "%.0f ms", summary.avgHrvSdnnMs) else "-",
                    accent = MedicalGreen,
                    modifier = Modifier.weight(1f)
                )
                TrendKpiTile(
                    label = "Ectopic",
                    value = "${summary.totalEctopic}",
                    accent = if (summary.totalEctopic > 0) MedicalRed else MedicalTeal,
                    modifier = Modifier.weight(1f)
                )
            }

            // Resting HR sparkline
            TrendMiniChartSection(
                title = "Resting Heart Rate (bpm)",
                accent = MedicalBlue,
                points = summary.points,
                valueSelector = { it.restingHrBpm.toFloat() },
                valueFormat = { "${it.toInt()}" },
                isBar = false
            )

            // HRV (SDNN) sparkline
            TrendMiniChartSection(
                title = "HRV — SDNN (ms)",
                accent = MedicalGreen,
                points = summary.points,
                valueSelector = { it.hrvSdnnMs },
                valueFormat = { String.format(Locale.US, "%.0f", it) },
                isBar = false
            )

            // Ectopic counts (PAC + PVC) bars
            TrendMiniChartSection(
                title = "Ectopic Beats (PAC + PVC)",
                accent = MedicalRed,
                points = summary.points,
                valueSelector = { it.totalEctopic.toFloat() },
                valueFormat = { "${it.toInt()}" },
                isBar = true
            )

            Text(
                text = "Automated trend summary from saved sessions (${summary.totalSessions} recording(s)) · Not clinician-reviewed.",
                fontSize = 10.sp,
                color = palette.textSecondary,
                lineHeight = 14.sp
            )
        }
    }
}

@Composable
private fun TrendKpiTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val palette = clinicalColors()
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(accent.copy(alpha = 0.09f))
            .border(1.dp, accent.copy(alpha = 0.25f), RoundedCornerShape(18.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = accent, maxLines = 1)
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = value, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary, maxLines = 1)
    }
}

@Composable
private fun TrendMiniChartSection(
    title: String,
    accent: Color,
    points: List<TrendBucketPoint>,
    valueSelector: (TrendBucketPoint) -> Float,
    valueFormat: (Float) -> String,
    isBar: Boolean
) {
    val palette = clinicalColors()
    val values = points.map { valueSelector(it).coerceAtLeast(0f) }
    val latest = values.lastOrNull() ?: 0f
    val hasData = values.any { it > 0f }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
            Text(
                text = if (hasData || isBar) "Latest: ${valueFormat(latest)}" else "No data",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = accent
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(82.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.cardBg)
                .border(1.dp, palette.border, RoundedCornerShape(14.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            val gridColor = palette.border
            val labelColor = palette.textSecondary.toArgb()
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val bottomPad = 18f
                val topPad = 8f
                val plotH = (h - bottomPad - topPad).coerceAtLeast(1f)
                val maxV = (values.maxOrNull() ?: 0f).coerceAtLeast(1f)
                val minV = if (isBar) 0f else (values.filter { it > 0f }.minOrNull() ?: 0f) * 0.85f
                val range = (maxV - minV).coerceAtLeast(1f)

                drawLine(gridColor, Offset(0f, topPad + plotH), Offset(w, topPad + plotH), 1f)
                drawLine(gridColor.copy(alpha = 0.5f), Offset(0f, topPad + plotH / 2f), Offset(w, topPad + plotH / 2f), 1f)

                val n = points.size
                if (isBar) {
                    val slotW = w / n.coerceAtLeast(1)
                    val barW = (slotW * 0.55f).coerceIn(6f, 34f)
                    values.forEachIndexed { idx, v ->
                        val frac = (v / maxV).coerceIn(0f, 1f)
                        val barH = (frac * plotH).coerceAtLeast(if (v > 0f) 4f else 2f)
                        val x = idx * slotW + (slotW - barW) / 2f
                        val y = topPad + plotH - barH
                        drawRoundRect(
                            color = if (v > 0f) accent else gridColor,
                            topLeft = Offset(x, y),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(6f, 6f)
                        )
                    }
                } else if (hasData) {
                    val path = Path()
                    var started = false
                    val coords = mutableListOf<Offset>()
                    values.forEachIndexed { idx, v ->
                        if (v <= 0f) return@forEachIndexed
                        val x = if (n <= 1) w / 2f else (idx.toFloat() / (n - 1).toFloat()) * (w - 12f) + 6f
                        val frac = ((v - minV) / range).coerceIn(0f, 1f)
                        val y = topPad + plotH * (1f - frac)
                        coords.add(Offset(x, y))
                        if (!started) {
                            path.moveTo(x, y)
                            started = true
                        } else {
                            path.lineTo(x, y)
                        }
                    }
                    if (coords.size >= 2) {
                        drawPath(
                            path = path,
                            color = accent,
                            style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }
                    coords.forEach { pt ->
                        drawCircle(color = accent, radius = 4.5f, center = pt)
                    }
                }

                val paint = android.graphics.Paint().apply {
                    color = labelColor
                    textSize = 18f
                    isAntiAlias = true
                }
                if (points.isNotEmpty()) {
                    val firstLbl = points.first().label
                    drawContext.canvas.nativeCanvas.drawText(firstLbl, 2f, h - 2f, paint)
                    if (points.size > 1) {
                        val lastLbl = points.last().label
                        val tw = paint.measureText(lastLbl)
                        drawContext.canvas.nativeCanvas.drawText(lastLbl, (w - tw - 2f).coerceAtLeast(40f), h - 2f, paint)
                    }
                }
            }
        }
    }
}
