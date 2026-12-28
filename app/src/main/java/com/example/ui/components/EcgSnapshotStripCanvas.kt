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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatType
import com.example.model.RhythmEventType
import com.example.ui.theme.ClinicalBorder
import com.example.ui.theme.ClinicalCardBg
import com.example.ui.theme.ClinicalSurface
import com.example.ui.theme.ClinicalTextPrimary
import com.example.ui.theme.ClinicalTextSecondary
import com.example.ui.theme.MedicalGreen
import com.example.ui.theme.MedicalNavy
import com.example.ui.theme.MedicalOrange
import com.example.ui.theme.MedicalRed
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.PaperEcgBg
import com.example.ui.theme.PaperGridMajor
import com.example.ui.theme.PaperGridMinor
import com.example.ui.theme.PaperTrace
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun badgeColorForType(type: RhythmEventType): Color = when (type) {
    RhythmEventType.PVC_ISOLATED,
    RhythmEventType.VEB_COUPLET,
    RhythmEventType.VEB_TRIPLET,
    RhythmEventType.NSVT,
    RhythmEventType.VEB_RUN -> MedicalRed
    RhythmEventType.NS_SVT,
    RhythmEventType.TACHYCARDIA -> MedicalOrange
    RhythmEventType.PAC_ISOLATED,
    RhythmEventType.SVEB_RUN -> Color(0xFFD97706)
    RhythmEventType.AFIB_SUSPECT -> Color(0xFFC2185B)
    RhythmEventType.AIVR,
    RhythmEventType.BIGEMINY,
    RhythmEventType.TRIGEMINY -> MedicalOrange
    else -> MedicalTeal
}

/**
 * Calibrated clinical ECG strip preview canvas for captured PVC / PAC / SVT snapshots.
 * Draws millimeter paper grid, 1 mV calibration step pulse, trace waveform, and beat tags (N, VEB, SVEB).
 */
@Composable
fun EcgSnapshotStripCanvas(
    snapshot: ArrhythmiaSnapshot,
    modifier: Modifier = Modifier,
    heightDp: Int = 135
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(PaperEcgBg)
            .border(1.dp, ClinicalBorder, RoundedCornerShape(8.dp))
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val pxPerMm = 3.8f
            val majorStep = pxPerMm * 5f

            var gx = 0f
            var col = 0
            while (gx <= w) {
                drawLine(
                    color = if (col % 5 == 0) PaperGridMajor.copy(alpha = 0.55f) else PaperGridMinor.copy(alpha = 0.65f),
                    start = Offset(gx, 0f),
                    end = Offset(gx, h),
                    strokeWidth = if (col % 5 == 0) 0.9f else 0.45f
                )
                gx += pxPerMm
                col++
            }
            var gy = 0f
            var row = 0
            while (gy <= h) {
                drawLine(
                    color = if (row % 5 == 0) PaperGridMajor.copy(alpha = 0.55f) else PaperGridMinor.copy(alpha = 0.65f),
                    start = Offset(0f, gy),
                    end = Offset(w, gy),
                    strokeWidth = if (row % 5 == 0) 0.9f else 0.45f
                )
                gy += pxPerMm
                row++
            }

            val midY = h * 0.58f
            val scaleY = h * 0.28f

            // 1 mV calibration pulse on left edge
            val calX = 8f
            val calW = 14f
            val calPath = Path().apply {
                moveTo(calX, midY)
                lineTo(calX + 3f, midY)
                lineTo(calX + 3f, midY - scaleY)
                lineTo(calX + calW - 3f, midY - scaleY)
                lineTo(calX + calW - 3f, midY)
                lineTo(calX + calW, midY)
            }
            drawPath(path = calPath, color = PaperTrace, style = Stroke(width = 1.6f))

            val samples = snapshot.leadSamplesMv
            val plotLeft = calX + calW + 6f
            val plotRight = w - 6f
            val plotW = (plotRight - plotLeft).coerceAtLeast(1f)

            if (samples.isNotEmpty()) {
                val tracePath = Path()
                var started = false
                val n = samples.size
                for (i in 0 until n) {
                    val frac = i.toFloat() / (n - 1).coerceAtLeast(1).toFloat()
                    val x = plotLeft + frac * plotW
                    val mv = if (samples[i].isFinite()) samples[i] else 0f
                    val y = (midY - mv * scaleY).coerceIn(6f, h - 14f)
                    if (!started) {
                        tracePath.moveTo(x, y)
                        started = true
                    } else {
                        tracePath.lineTo(x, y)
                    }
                }
                drawPath(path = tracePath, color = PaperTrace, style = Stroke(width = 2.0f))
            }

            // Plot beat classification dots and labels
            val fs = snapshot.sampleRateHz.coerceAtLeast(1f)
            val winStart = snapshot.windowStartMs
            val winSpan = ((samples.size / fs) * 1000f).toLong().coerceAtLeast(1000L)
            val labelPaint = Paint().apply {
                textSize = 20f
                isFakeBoldText = true
                isAntiAlias = true
            }

            snapshot.beatMarkersInSnippet.forEach { ann ->
                val frac = (ann.timestampMs - winStart).toFloat() / winSpan.toFloat()
                if (frac in 0.01f..0.98f) {
                    val mx = plotLeft + frac * plotW
                    val dotColor = when (ann.beatType) {
                        BeatType.VEB -> MedicalRed
                        BeatType.SVEB -> Color(0xFFE65100)
                        BeatType.NORMAL -> MedicalGreen
                        else -> MedicalTeal
                    }
                    labelPaint.color = when (ann.beatType) {
                        BeatType.VEB -> android.graphics.Color.rgb(211, 47, 47)
                        BeatType.SVEB -> android.graphics.Color.rgb(230, 81, 0)
                        BeatType.NORMAL -> android.graphics.Color.rgb(46, 125, 50)
                        else -> android.graphics.Color.rgb(0, 122, 135)
                    }
                    drawCircle(color = dotColor, radius = 4.5f, center = Offset(mx, 18f))
                    drawContext.canvas.nativeCanvas.drawText(
                        ann.beatType.code,
                        (mx - 8f).coerceIn(plotLeft, plotRight - 24f),
                        12f,
                        labelPaint
                    )
                }
            }

            // Bottom calibration caption
            val footerPaint = Paint().apply {
                color = android.graphics.Color.DKGRAY
                textSize = 18f
                isAntiAlias = true
            }
            val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            drawContext.canvas.nativeCanvas.drawText(
                "${tf.format(Date(winStart))} • 25 mm/s • 10 mm/mV",
                plotLeft,
                h - 4f,
                footerPaint
            )
        }
    }
}

@Composable
fun ArrhythmiaSnapshotInspectorDialog(
    snapshot: ArrhythmiaSnapshot,
    onDismiss: () -> Unit,
    onExportPdf: (ArrhythmiaSnapshot) -> Unit,
    onSavePdf: (ArrhythmiaSnapshot) -> Unit,
    onOpenInFullStrip: (ArrhythmiaSnapshot) -> Unit
) {
    val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    val accent = badgeColorForType(snapshot.type)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(18.dp),
            color = ClinicalSurface,
            border = BorderStroke(1.dp, ClinicalBorder),
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = snapshot.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = accent
                        )
                        Text(
                            text = "${timeFmt.format(Date(snapshot.eventTimestampMs))} • ${snapshot.leadLabel}",
                            fontSize = 12.sp,
                            color = ClinicalTextSecondary
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_close_snapshot_inspector")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Lead Snapshot Inspector",
                            tint = ClinicalTextPrimary
                        )
                    }
                }

                // Calibrated Strip Canvas
                EcgSnapshotStripCanvas(snapshot = snapshot, heightDp = 210)

                // Quantitative Telemetry Box
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ClinicalCardBg)
                        .border(1.dp, ClinicalBorder, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricItem("Rate", if (snapshot.heartRateBpm > 0) "${snapshot.heartRateBpm} bpm" else "-")
                    MetricItem("QRS", if (snapshot.qrsWidthMs > 0f) String.format(Locale.US, "%.0f ms", snapshot.qrsWidthMs) else "-")
                    MetricItem("Coupling", if (snapshot.couplingRatioPercent > 0) "${snapshot.couplingRatioPercent}%" else "-")
                    MetricItem(
                        "Post-Pause",
                        if (snapshot.compensatoryPauseMs > 0f) String.format(Locale.US, "%.0f ms", snapshot.compensatoryPauseMs) else "-"
                    )
                }

                Text(
                    text = snapshot.details,
                    fontSize = 13.sp,
                    color = ClinicalTextPrimary,
                    lineHeight = 18.sp
                )

                // Actions: Share / Export PDF, Save PDF to Device, Open Full Strip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onExportPdf(snapshot) },
                        colors = ButtonDefaults.buttonColors(containerColor = MedicalRed),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("btn_dialog_share_snapshot_pdf")
                    ) {
                        Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share PDF", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = { onSavePdf(snapshot) },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalNavy),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("btn_dialog_save_snapshot_pdf")
                    ) {
                        Icon(Icons.Default.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save PDF", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenInFullStrip(snapshot)
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MedicalTeal),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("btn_dialog_open_full_strip")
                ) {
                    Icon(Icons.Default.ShowChart, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Inspect in Full-Length Strip Reviewer", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun MetricItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, fontSize = 10.sp, color = ClinicalTextSecondary)
        Text(text = value, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = ClinicalTextPrimary)
    }
}
