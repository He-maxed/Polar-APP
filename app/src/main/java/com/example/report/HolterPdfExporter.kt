package com.example.report

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.example.data.EcgRepository
import com.example.data.HolterChunkCodec
import com.example.data.RecordingSessionEntity
import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.HolterReportSummary
import com.example.model.HourlyHolterStat
import com.example.model.RhythmEventType
import com.example.model.StSegmentPoint
import com.example.model.SymptomEntry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Generates clinical-grade vector PDF 1.4 documents for:
 * 1) Individual PVC / PAC / SVT / NSVT Lead Snapshots on calibrated 25 mm/s ECG paper
 * 2) Full Multi-Page Holter ECG Reports (Summary, HR Trend, Separate ST Trend, Hourly Table, Lead Strips)
 */
object HolterPdfExporter {

    private const val TAG = "HolterPdfExporter"
    private const val PAGE_WIDTH = 595f  // A4 Portrait @ 72 dpi
    private const val PAGE_HEIGHT = 842f
    private const val MARGIN = 32f

    private val TEAL = Color.rgb(0, 128, 128)
    private val NAVY = Color.rgb(18, 42, 66)
    private val RED = Color.rgb(211, 47, 47)
    private val AMBER = Color.rgb(230, 126, 0)
    private val BLUE = Color.rgb(37, 99, 235)
    private val GREEN = Color.rgb(34, 139, 75)
    private val TEXT_DARK = Color.rgb(30, 41, 59)
    private val TEXT_MUTED = Color.rgb(100, 116, 139)
    private val CARD_BG = Color.rgb(248, 250, 252)
    private val HEADER_BAR_BG = Color.rgb(226, 232, 240)
    private val BORDER_GRAY = Color.rgb(203, 213, 225)
    private val ECG_BG = Color.rgb(255, 250, 250)
    private val ECG_GRID_MINOR = Color.rgb(255, 226, 228)
    private val ECG_GRID_MAJOR = Color.rgb(244, 180, 184)
    private val TRACE_DARK = Color.rgb(15, 23, 42)
    private val GRID_LIGHT = Color.rgb(232, 236, 240)

    fun exportSnapshotPdf(context: Context, snapshot: ArrhythmiaSnapshot): File {
        val doc = VectorPdfDocument(PAGE_WIDTH, PAGE_HEIGHT)
        val page = doc.startPage()

        drawReportHeader(
            page = page,
            title = "CLINICAL ECG LEAD SNAPSHOT",
            subtitle = "${snapshot.title} | ${snapshot.leadLabel}",
            rightBadge = "25 mm/s | 10 mm/mV"
        )

        var y = 96f
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val eventTimeStr = dateFmt.format(Date(snapshot.eventTimestampMs))

        y = drawSectionBox(page, y, 108f, "Captured Rhythm Event Parameters") { boxTop ->
            val col1 = MARGIN + 12f
            val col2 = MARGIN + 275f
            drawKeyValue(page, col1, boxTop + 26f, "Classification:", snapshot.title, RED)
            drawKeyValue(page, col2, boxTop + 26f, "Timestamp:", if (snapshot.eventTimestampMs > 0L) eventTimeStr else "N/A", TEXT_DARK)
            drawKeyValue(page, col1, boxTop + 44f, "Instantaneous HR:", if (snapshot.heartRateBpm > 0) "${snapshot.heartRateBpm} bpm" else "-", TEXT_DARK)
            drawKeyValue(page, col2, boxTop + 44f, "QRS Width:", if (snapshot.qrsWidthMs > 0f) String.format(Locale.US, "%.0f ms", snapshot.qrsWidthMs) else "-", TEXT_DARK)
            drawKeyValue(page, col1, boxTop + 62f, "Coupling Interval:", if (snapshot.rrIntervalMs > 0f) String.format(Locale.US, "%.0f ms (%d%%)", snapshot.rrIntervalMs, snapshot.couplingRatioPercent) else "-", TEXT_DARK)
            drawKeyValue(page, col2, boxTop + 62f, "Post-Beat RR / Pause:", if (snapshot.compensatoryPauseMs > 0f) String.format(Locale.US, "%.0f ms", snapshot.compensatoryPauseMs) else "-", TEXT_DARK)
            drawWrappedText(page, "Details: ${snapshot.details}", col1, boxTop + 82f, PAGE_WIDTH - 2 * MARGIN - 24f, 9.5f, TEXT_MUTED)
        }

        y += 18f

        val totalSec = snapshot.leadSamplesMv.size / snapshot.sampleRateHz.coerceAtLeast(1f)
        page.drawText(
            "CALIBRATED ECG LEAD STRIP (${String.format(Locale.US, "%.1fs", totalSec)} @ ${snapshot.sampleRateHz.toInt()} Hz)",
            MARGIN, y, 10f, bold = true, color = NAVY
        )
        y += 8f

        val stripHeight = 220f
        drawCalibratedEcgStrip(
            page = page,
            rect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + stripHeight),
            snapshot = snapshot,
            startSample = 0,
            endSample = snapshot.leadSamplesMv.size
        )
        y += stripHeight + 20f

        if (snapshot.leadSamplesMv.size >= (snapshot.sampleRateHz * 3).toInt()) {
            val halfFocus = (1.5f * snapshot.sampleRateHz).toInt()
            val mid = snapshot.leadSamplesMv.size / 2
            val fStart = (mid - halfFocus).coerceAtLeast(0)
            val fEnd = (mid + halfFocus).coerceAtMost(snapshot.leadSamplesMv.size)
            page.drawText("MAGNIFIED EVENT FOCUS (+/-1.5s AROUND EVENT)", MARGIN, y, 10f, bold = true, color = NAVY)
            y += 8f
            drawCalibratedEcgStrip(
                page = page,
                rect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + 180f),
                snapshot = snapshot,
                startSample = fStart,
                endSample = fEnd
            )
        }

        drawFooter(page, 1, 1)

        val file = createReportFile(context, "ECG_Snapshot_${snapshot.type.name}_${snapshot.eventTimestampMs}.pdf")
        FileOutputStream(file).use { out -> doc.writeTo(out) }
        return file
    }

    suspend fun exportHolterReportPdfPaged(
        context: Context,
        repository: EcgRepository,
        session: RecordingSessionEntity,
        summary: HolterReportSummary
    ): File {
        val resolvedSnapshots = if (summary.keySnapshots.isNotEmpty()) {
            summary.keySnapshots
        } else {
            val priorityTypes = listOf(
                RhythmEventType.VEB_RUN.name,
                RhythmEventType.TACHYCARDIA.name,
                RhythmEventType.NSVT.name,
                RhythmEventType.NS_SVT.name,
                RhythmEventType.VEB_TRIPLET.name,
                RhythmEventType.VEB_COUPLET.name,
                RhythmEventType.AIVR.name,
                RhythmEventType.AFIB_SUSPECT.name,
                RhythmEventType.PAUSE.name,
                RhythmEventType.BIGEMINY.name,
                RhythmEventType.TRIGEMINY.name,
                RhythmEventType.SVEB_RUN.name,
                RhythmEventType.PVC_ISOLATED.name,
                RhythmEventType.PAC_ISOLATED.name
            )
            val topLogs = repository.getTopLogsByTypes(session.sessionId, priorityTypes, 12)
            val built = ArrayList<ArrhythmiaSnapshot>(topLogs.size)
            for (log in topLogs) {
                val winStart = log.timestampMs - 3000L
                val winEnd = log.timestampMs + 3000L
                val samples = repository.getEcgSamplesInRange(session.sessionId, winStart, winEnd)
                if (samples.isEmpty()) continue
                val beatEntities = repository.getBeatsInRange(session.sessionId, winStart, winEnd)
                val anns = beatEntities.mapNotNull { b ->
                    val bType = BeatType.entries.firstOrNull { it.name == b.beatType } ?: return@mapNotNull null
                    BeatAnnotation(
                        sampleIndex = 0,
                        timestampMs = b.timestampMs,
                        beatType = bType,
                        rrIntervalMs = b.rrIntervalMs,
                        qrsWidthMs = b.qrsWidthMs,
                        stElevationMv = b.stElevationMv,
                        rAmplitudeMv = b.rAmplitudeMv,
                        isCouplet = b.isCouplet,
                        isTriplet = b.isTriplet,
                        isBigeminy = b.isBigeminy,
                        isTrigeminy = b.isTrigeminy
                    )
                }
                val rType = RhythmEventType.entries.firstOrNull { it.name == log.eventType } ?: RhythmEventType.PVC_ISOLATED
                built.add(
                    ArrhythmiaSnapshot(
                        id = "pdf_log_${log.id}",
                        type = rType,
                        title = rType.title,
                        details = log.description,
                        eventTimestampMs = log.timestampMs,
                        endTimestampMs = log.timestampMs,
                        durationSeconds = 6f,
                        windowStartMs = samples.first().timestampMs,
                        sampleRateHz = session.sampleRateHz.coerceAtLeast(1f),
                        leadSamplesMv = FloatArray(samples.size) { samples[it].filteredMv },
                        beatMarkersInSnippet = anns,
                        heartRateBpm = log.hrBpm,
                        qrsWidthMs = anns.firstOrNull { abs(it.timestampMs - log.timestampMs) < 300L }?.qrsWidthMs ?: 0f,
                        rrIntervalMs = log.rrIntervalMs,
                        couplingRatioPercent = 0,
                        compensatoryPauseMs = 0f
                    )
                )
            }
            built
        }
        val resolvedSymptoms = if (summary.symptoms.isNotEmpty()) {
            summary.symptoms
        } else {
            val loaded = ArrayList<SymptomEntry>()
            repository.forEachSymptomPage(session.sessionId, pageSize = 50) { page ->
                for (entity in page) {
                    var samples = if (entity.ecgSnippetPayload.isNotEmpty()) {
                        HolterChunkCodec.decodeEcg(entity.ecgSnippetPayload)
                    } else emptyList()
                    var winStart = entity.windowStartMs
                    if (samples.isEmpty()) {
                        samples = repository.getEcgSamplesInRange(
                            session.sessionId,
                            entity.timestampMs - 3000L,
                            entity.timestampMs + 3000L
                        )
                        if (samples.isNotEmpty()) winStart = samples.first().timestampMs
                    }
                    loaded.add(
                        SymptomEntry(
                            id = entity.id,
                            sessionId = entity.sessionId,
                            timestampMs = entity.timestampMs,
                            markedAtMs = entity.markedAtMs,
                            tag = entity.tag,
                            notes = entity.notes,
                            severity = entity.severity,
                            heartRateBpm = entity.heartRateBpm,
                            windowStartMs = winStart,
                            sampleRateHz = entity.sampleRateHz.coerceAtLeast(1f),
                            leadSamplesMv = FloatArray(samples.size) { samples[it].filteredMv }
                        )
                    )
                }
            }
            loaded
        }

        val pagedSummary = if (resolvedSnapshots === summary.keySnapshots && resolvedSymptoms === summary.symptoms) {
            summary
        } else {
            summary.copy(keySnapshots = resolvedSnapshots, symptoms = resolvedSymptoms)
        }
        return exportHolterReportPdf(context, pagedSummary)
    }

    fun exportHolterReportPdf(context: Context, summary: HolterReportSummary): File {
        val doc = VectorPdfDocument(PAGE_WIDTH, PAGE_HEIGHT)
        val extraTableRows = (summary.hourlyStats.size - 16).coerceAtLeast(0)
        val extraTablePages = if (extraTableRows > 0) ((extraTableRows + 29) / 30) else 0
        val symptomTablePages = if (summary.symptoms.isEmpty()) 0 else ((summary.symptoms.size + 23) / 24)
        val symptomStripPages = if (summary.symptoms.isEmpty()) 0 else ((summary.symptoms.size + 2) / 3)
        val totalStripPages = if (summary.keySnapshots.isEmpty()) 0 else ((summary.keySnapshots.size + 2) / 3)
        val totalPages = 2 + extraTablePages + symptomTablePages + symptomStripPages + totalStripPages

        // PAGE 1: Executive Summary
        val p1 = doc.startPage()
        drawHolterSummaryPage(p1, summary, 1, totalPages)

        // PAGE 2: Heart Rate Trend, Separate ST Segment Trend & Interval Table (first 16 rows)
        val p2 = doc.startPage()
        drawHolterTrendAndTablePage(p2, summary, 2, totalPages)

        var nextPageNum = 3

        // Optional overflow table pages for 24-48 h hourly breakdowns
        if (extraTableRows > 0) {
            val remaining = summary.hourlyStats.drop(16)
            remaining.chunked(30).forEach { chunk ->
                val pMore = doc.startPage()
                drawHourlyOverflowPage(pMore, summary.sessionTitle, chunk, nextPageNum++, totalPages)
            }
        }

        // Patient Symptom Diary Table pages (separate from PAC/PVC counts)
        if (summary.symptoms.isNotEmpty()) {
            summary.symptoms.chunked(24).forEach { chunk ->
                val pSymTable = doc.startPage()
                drawSymptomTablePage(pSymTable, summary.sessionTitle, chunk, nextPageNum++, totalPages)
            }
            // Symptom-correlated calibrated ECG strip pages (up to 3 per page)
            summary.symptoms.chunked(3).forEach { chunk ->
                val pSymStrips = doc.startPage()
                drawSymptomStripsPage(pSymStrips, chunk, nextPageNum++, totalPages)
            }
        }

        // Representative Arrhythmia Lead Strip Snapshots (up to 3 per page)
        if (summary.keySnapshots.isNotEmpty()) {
            summary.keySnapshots.chunked(3).forEach { chunk ->
                val pStrip = doc.startPage()
                drawHolterStripsPage(pStrip, chunk, nextPageNum++, totalPages)
            }
        }

        val tsDate = if (summary.startTimestampMs > 0L) Date(summary.startTimestampMs) else Date()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(tsDate)
        val file = createReportFile(context, "Holter_Report_$ts.pdf")
        FileOutputStream(file).use { out -> doc.writeTo(out) }
        return file
    }

    private fun drawHolterSummaryPage(page: PdfPageBuilder, summary: HolterReportSummary, pageNum: Int, totalPages: Int) {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        drawReportHeader(
            page = page,
            title = "AMBULATORY HOLTER ECG REPORT",
            subtitle = "${summary.sessionTitle} | Polar H10 Single Chest Lead (${summary.sampleRateHz.toInt()} Hz)",
            rightBadge = "NOT CLINICIAN-REVIEWED"
        )

        var y = 90f
        fun fmtHms(sec: Long): String {
            val s = sec.coerceAtLeast(0L)
            return String.format(Locale.US, "%02dh %02dm %02ds", s / 3600, (s % 3600) / 60, s % 60)
        }
        val recSec = summary.recordedDurationSeconds.coerceAtLeast(summary.durationSeconds)
        val anaSec = summary.analyzableDurationSeconds.coerceAtLeast(0L)
        val gapStr = if (summary.gapCount > 0 || summary.totalGapDurationMs > 0L) {
            "${summary.gapCount} (${fmtHms(summary.totalGapDurationMs / 1000L)})"
        } else {
            "0 (00h 00m 00s)"
        }

        y = drawSectionBox(page, y, 102f, "Recording, Acquisition & Signal Quality") { top ->
            val col1 = MARGIN + 12f
            val col2 = MARGIN + 275f
            drawKeyValue(page, col1, top + 24f, "Start Time:", if (summary.startTimestampMs > 0L) dateFmt.format(Date(summary.startTimestampMs)) else "N/A", TEXT_DARK)
            drawKeyValue(page, col2, top + 24f, "End Time:", if (summary.endTimestampMs > 0L) dateFmt.format(Date(summary.endTimestampMs)) else "N/A", TEXT_DARK)
            drawKeyValue(page, col1, top + 40f, "Recorded Duration:", if (recSec > 0L) fmtHms(recSec) else "-", TEXT_DARK)
            drawKeyValue(page, col2, top + 40f, "Analyzable Duration:", if (anaSec > 0L) fmtHms(anaSec) else "-", TEAL)
            drawKeyValue(page, col1, top + 56f, "Signal Gaps:", gapStr, if (summary.gapCount > 0) AMBER else TEXT_DARK)
            drawKeyValue(page, col2, top + 56f, "Total Clean Beats:", "${summary.totalBeats}", TEXT_DARK)
            drawKeyValue(
                page, col1, top + 72f, "Review Status:",
                "Not clinician-reviewed",
                AMBER
            )
            drawKeyValue(page, col2, top + 72f, "Bandpass Filter:", "0.5 - 40 Hz (${summary.sampleRateHz.toInt()} Hz)", TEXT_MUTED)
            val hasQualityData = summary.totalBeats > 0 || summary.cleanSignalPercent > 0f || summary.leadOffEpisodes > 0 || summary.artifactEpisodes > 0
            drawKeyValue(
                page, col1, top + 88f, "Skin Contact Quality:",
                if (hasQualityData) String.format(Locale.US, "%.1f%% clean", summary.cleanSignalPercent) else "Data unavailable",
                when {
                    !hasQualityData -> TEXT_MUTED
                    summary.cleanSignalPercent >= 90f -> GREEN
                    else -> AMBER
                }
            )
            drawKeyValue(
                page, col2, top + 88f, "Lead-Off / Artifacts:",
                if (hasQualityData) "${summary.leadOffEpisodes} contact-loss / ${summary.artifactEpisodes} artifact" else "Data unavailable",
                if (summary.leadOffEpisodes > 0) RED else TEXT_DARK
            )
        }

        y += 10f

        val halfW = (PAGE_WIDTH - 2 * MARGIN - 10f) / 2f
        val leftRect = RectF(MARGIN, y, MARGIN + halfW, y + 134f)
        val rightRect = RectF(MARGIN + halfW + 10f, y, PAGE_WIDTH - MARGIN, y + 134f)

        drawCardRect(page, leftRect, "Heart Rate Summary") { top ->
            val x = leftRect.left + 10f
            val minHrText = if (summary.minHrBpm > 0 && summary.minHrTimeMs > 0L) "${summary.minHrBpm} bpm (${timeFmt.format(Date(summary.minHrTimeMs))})" else "-"
            val maxHrText = if (summary.maxHrBpm > 0 && summary.maxHrTimeMs > 0L) "${summary.maxHrBpm} bpm (${timeFmt.format(Date(summary.maxHrTimeMs))})" else "-"
            drawKeyValue(page, x, top + 26f, "Minimum HR:", minHrText, TEXT_DARK)
            drawKeyValue(page, x, top + 44f, "Mean HR:", if (summary.meanHrBpm > 0) "${summary.meanHrBpm} bpm" else "-", TEAL)
            drawKeyValue(page, x, top + 62f, "Maximum HR:", maxHrText, TEXT_DARK)
            drawKeyValue(page, x, top + 80f, "Sinus Pauses (>=2.5s):", "${summary.pauseCount}", if (summary.pauseCount > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 98f, "Longest Pause / RR:", if (summary.longestPauseMs > 0f) String.format(Locale.US, "%.2f s", summary.longestPauseMs / 1000f) else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 116f, "Bradycardia (<=40 bpm):", "${summary.bradycardiaEpisodes} ep.", TEXT_DARK)
        }

        drawCardRect(page, rightRect, "Ventricular Ectopy (PVC / NSVT / VT)") { top ->
            val x = rightRect.left + 10f
            drawKeyValue(page, x, top + 26f, "Total PVCs (VEB):", String.format(Locale.US, "%d (%.2f%%)", summary.pvcTotal, summary.pvcBurdenPercent), if (summary.pvcTotal > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 44f, "Couplets / Triplets:", "${summary.pvcCouplets} / ${summary.pvcTriplets}", if (summary.pvcCouplets + summary.pvcTriplets > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 62f, "NSVT (<30s):", "${summary.nsvtEpisodes} ep.", if (summary.nsvtEpisodes > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 80f, "Sustained VT (>=30s):", "${summary.vtRuns} ep.", if (summary.vtRuns > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 98f, "Bigeminy Episodes:", "${summary.bigeminyEpisodes}", TEXT_DARK)
            drawKeyValue(page, x, top + 116f, "Trigeminy Episodes:", "${summary.trigeminyEpisodes}", TEXT_DARK)
        }

        y += 144f

        val leftRect2 = RectF(MARGIN, y, MARGIN + halfW, y + 134f)
        val rightRect2 = RectF(MARGIN + halfW + 10f, y, PAGE_WIDTH - MARGIN, y + 134f)

        drawCardRect(page, leftRect2, "Supraventricular (PAC / SVT / AFib)") { top ->
            val x = leftRect2.left + 10f
            drawKeyValue(page, x, top + 26f, "Total PACs (SVEB):", String.format(Locale.US, "%d (%.2f%%)", summary.pacTotal, summary.pacBurdenPercent), if (summary.pacTotal > 0) AMBER else TEXT_DARK)
            drawKeyValue(page, x, top + 44f, "Atrial Runs:", "${summary.atrialRuns}", TEXT_DARK)
            drawKeyValue(page, x, top + 62f, "NS-SVT (<30s) / SVT:", "${summary.nsSvtEpisodes} / ${summary.svtEpisodes}", if (summary.nsSvtEpisodes + summary.svtEpisodes > 0) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 80f, "Fastest SVT Rate:", if (summary.svtFastestBpm > 0) "${summary.svtFastestBpm} bpm" else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 98f, "Longest SVT:", if (summary.svtLongestSec > 0f) String.format(Locale.US, "%.1f s", summary.svtLongestSec) else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 116f, "AFib Suspect:", "${summary.afibEpisodes} ep.", if (summary.afibEpisodes > 0) RED else TEXT_DARK)
        }

        val wRes = summary.waveAnalysis
        val hrv = summary.hrvResult
        drawCardRect(page, rightRect2, "Interval Estimates, ST Trend & HRV") { top ->
            val x = rightRect2.left + 10f
            drawKeyValue(page, x, top + 26f, "QRS / PR (est.):", if (wRes != null && wRes.qrsDurationMs > 0) String.format(Locale.US, "~%.0f ms / ~%.0f ms", wRes.qrsDurationMs, wRes.prIntervalMs) else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 44f, "QT / QTc (est.):", if (wRes != null && wRes.qtIntervalMs > 0) String.format(Locale.US, "~%.0f ms / %s", wRes.qtIntervalMs, if (wRes.qtcBazettMs > 0f) String.format(Locale.US, "~%.0f ms", wRes.qtcBazettMs) else "N/A") else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 62f, "ST60 / ST80 (trend):", if (wRes != null && wRes.qrsDurationMs > 0) String.format(Locale.US, "%+.0f uV / %+.0f uV", wRes.stLevelMicrovolts, wRes.st80Microvolts) else "-", if (wRes != null && abs(wRes.stLevelMicrovolts) >= 100f) RED else TEXT_DARK)
            drawKeyValue(page, x, top + 80f, "SDNN / RMSSD:", if (hrv != null && hrv.sdnnMs > 0) String.format(Locale.US, "%.1f ms / %.1f ms", hrv.sdnnMs, hrv.rmssdMs) else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 98f, "pNN50 / LnRMSSD:", if (hrv != null && hrv.sdnnMs > 0) String.format(Locale.US, "%.1f%% / %.2f", hrv.pnn50Percent, hrv.lnRmssd) else "-", TEXT_DARK)
            drawKeyValue(page, x, top + 116f, "Mean Resp. Rate:", if (hrv != null && hrv.averageRespiratoryRateBpm > 0) String.format(Locale.US, "%.1f brpm", hrv.averageRespiratoryRateBpm) else "N/A", TEXT_DARK)
        }

        y += 144f

        val findingsHeight = (PAGE_HEIGHT - 44f - y).coerceAtLeast(130f)
        drawSectionBox(page, y, findingsHeight, "Clinical Electrophysiology Findings") { top ->
            var fy = top + 28f
            val maxW = PAGE_WIDTH - 2 * MARGIN - 24f
            for (finding in summary.clinicalFindings) {
                if (fy > top + findingsHeight - 16f) break
                val linesUsed = drawWrappedText(page, "- $finding", MARGIN + 12f, fy, maxW, 9.2f, TEXT_DARK)
                fy += linesUsed * 12.5f + 4.5f
            }
        }

        drawFooter(page, pageNum, totalPages)
    }

    private fun drawHolterTrendAndTablePage(page: PdfPageBuilder, summary: HolterReportSummary, pageNum: Int, totalPages: Int) {
        drawReportHeader(
            page = page,
            title = "HEART RATE & ST TREND | INTERVAL TABULATION",
            subtitle = summary.sessionTitle,
            rightBadge = "HOLTER PAGE $pageNum/$totalPages"
        )

        var y = 94f
        page.drawText("HEART RATE TREND PROFILE (40 - 180 BPM)", MARGIN, y, 10f, bold = true, color = NAVY)
        y += 7f

        val chartRect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + 135f)
        drawHrTrendChartPdf(page, chartRect, summary.hrHistory, summary.startTimestampMs, summary.endTimestampMs)
        y += 148f

        page.drawText("ST-SEGMENT TREND (TREND ONLY - NOT DIAGNOSTIC | +-250 uV)", MARGIN, y, 10f, bold = true, color = BLUE)
        y += 7f

        val stRect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + 115f)
        drawStTrendChartPdf(page, stRect, summary.stHistory, summary.startTimestampMs, summary.endTimestampMs)
        y += 130f

        page.drawText("HOURLY / INTERVAL RHYTHM & ECTOPY BREAKDOWN", MARGIN, y, 10f, bold = true, color = NAVY)
        y += 8f

        page.fillRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + 22f, NAVY)

        val headers = listOf("Interval", "Beats", "Min", "Mean", "Max", "PVC", "PAC", "SVT", "Pause")
        val colOffsets = floatArrayOf(6f, 110f, 165f, 215f, 265f, 320f, 370f, 420f, 470f)
        headers.forEachIndexed { idx, h ->
            page.drawText(h, MARGIN + colOffsets[idx], y + 15f, 9f, bold = true, color = Color.WHITE)
        }
        y += 22f

        if (summary.hourlyStats.isEmpty()) {
            page.drawText("No interval beats available for tabulation.", MARGIN + 10f, y + 20f, 9f, bold = false, color = TEXT_DARK)
        } else {
            drawHourlyRows(page, summary.hourlyStats.take(16), y, colOffsets)
        }

        drawFooter(page, pageNum, totalPages)
    }

    private fun drawHourlyOverflowPage(
        page: PdfPageBuilder,
        sessionTitle: String,
        rows: List<HourlyHolterStat>,
        pageNum: Int,
        totalPages: Int
    ) {
        drawReportHeader(
            page = page,
            title = "HOURLY RHYTHM & ECTOPY BREAKDOWN (CONT.)",
            subtitle = sessionTitle,
            rightBadge = "HOLTER PAGE $pageNum/$totalPages"
        )
        var y = 96f
        page.fillRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + 22f, NAVY)
        val headers = listOf("Interval", "Beats", "Min", "Mean", "Max", "PVC", "PAC", "SVT", "Pause")
        val colOffsets = floatArrayOf(6f, 110f, 165f, 215f, 265f, 320f, 370f, 420f, 470f)
        headers.forEachIndexed { idx, h ->
            page.drawText(h, MARGIN + colOffsets[idx], y + 15f, 9f, bold = true, color = Color.WHITE)
        }
        drawHourlyRows(page, rows, y + 22f, colOffsets)
        drawFooter(page, pageNum, totalPages)
    }

    private fun drawHourlyRows(
        page: PdfPageBuilder,
        rows: List<HourlyHolterStat>,
        startY: Float,
        colOffsets: FloatArray
    ) {
        var y = startY
        rows.forEachIndexed { rIdx, st ->
            if (y > PAGE_HEIGHT - 55f) return@forEachIndexed
            if (rIdx % 2 == 1) {
                page.fillRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + 20f, CARD_BG)
            }
            page.drawLine(MARGIN, y + 20f, PAGE_WIDTH - MARGIN, y + 20f, BORDER_GRAY, 0.7f)
            val cols = listOf(
                st.intervalLabel,
                "${st.totalBeats}",
                if (st.minHr > 0) "${st.minHr}" else "-",
                if (st.meanHr > 0) "${st.meanHr}" else "-",
                if (st.maxHr > 0) "${st.maxHr}" else "-",
                "${st.pvcCount}",
                "${st.pacCount}",
                "${st.svtCount}",
                "${st.pauseCount}"
            )
            cols.forEachIndexed { cIdx, text ->
                val cellColor = when {
                    cIdx == 5 && st.pvcCount > 0 -> RED
                    cIdx == 6 && st.pacCount > 0 -> AMBER
                    cIdx == 7 && st.svtCount > 0 -> RED
                    else -> TEXT_DARK
                }
                page.drawText(text, MARGIN + colOffsets[cIdx], y + 14f, 9f, bold = false, color = cellColor)
            }
            y += 20f
        }
    }

    private fun drawHolterStripsPage(
        page: PdfPageBuilder,
        snapshots: List<ArrhythmiaSnapshot>,
        pageNum: Int,
        totalPages: Int
    ) {
        drawReportHeader(
            page = page,
            title = "ECG LEAD STRIP SNAPSHOTS",
            subtitle = "Calibrated Lead II / Polar H10 Chest Strips | 25 mm/s | 10 mm/mV",
            rightBadge = "HOLTER PAGE $pageNum/$totalPages"
        )

        var y = 94f
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        snapshots.forEach { snap ->
            val headerStr = "${snap.title} | ${if (snap.eventTimestampMs > 0L) timeFmt.format(Date(snap.eventTimestampMs)) else "N/A"} | HR: ${if (snap.heartRateBpm > 0) "${snap.heartRateBpm} bpm" else "-"} | QRS: ${if (snap.qrsWidthMs > 0f) "${snap.qrsWidthMs.toInt()} ms" else "-"}"
            page.drawText(headerStr, MARGIN, y, 9.5f, bold = true, color = NAVY)
            y += 11f
            page.drawText(snap.details, MARGIN, y, 8.5f, bold = false, color = TEXT_MUTED)
            y += 6f

            val stripRect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + 185f)
            drawCalibratedEcgStrip(
                page = page,
                rect = stripRect,
                snapshot = snap,
                startSample = 0,
                endSample = snap.leadSamplesMv.size
            )
            y += 205f
        }

        drawFooter(page, pageNum, totalPages)
    }

    private fun drawSymptomTablePage(
        page: PdfPageBuilder,
        sessionTitle: String,
        rows: List<SymptomEntry>,
        pageNum: Int,
        totalPages: Int
    ) {
        drawReportHeader(
            page = page,
            title = "PATIENT SYMPTOM DIARY",
            subtitle = "$sessionTitle | Recorded separately from PAC/PVC/SVT counts",
            rightBadge = "HOLTER PAGE $pageNum/$totalPages"
        )
        val dateTimeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        var y = 96f
        page.fillRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + 22f, NAVY)
        val headers = listOf("Time", "Symptom", "HR", "Severity", "Notes")
        val colOffsets = floatArrayOf(6f, 112f, 232f, 278f, 336f)
        headers.forEachIndexed { idx, h ->
            page.drawText(h, MARGIN + colOffsets[idx], y + 15f, 9f, bold = true, color = Color.WHITE)
        }
        y += 22f
        rows.forEachIndexed { idx, s ->
            if (y > PAGE_HEIGHT - 60f) return@forEachIndexed
            if (idx % 2 == 1) {
                page.fillRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + 24f, CARD_BG)
            }
            page.drawLine(MARGIN, y + 24f, PAGE_WIDTH - MARGIN, y + 24f, BORDER_GRAY, 0.7f)
            val timeStr = dateTimeFmt.format(Date(s.timestampMs)) + if (s.isBackDated) " *" else ""
            val hrStr = if (s.heartRateBpm > 0) "${s.heartRateBpm}" else "-"
            val sevStr = s.severity.ifBlank { "-" }
            val noteStr = s.notes.ifBlank { "-" }.take(38)
            val tagStr = s.tag.ifBlank { "Marked Symptom" }.take(22)

            page.drawText(timeStr, MARGIN + colOffsets[0], y + 15f, 8.2f, bold = false, color = TEXT_DARK)
            page.drawText(tagStr, MARGIN + colOffsets[1], y + 15f, 8.5f, bold = true, color = TEXT_DARK)
            page.drawText(hrStr, MARGIN + colOffsets[2], y + 15f, 8.5f, bold = false, color = TEAL)
            val sevColor = when (s.severity) {
                "Severe" -> RED
                "Moderate" -> AMBER
                else -> TEXT_DARK
            }
            page.drawText(sevStr, MARGIN + colOffsets[3], y + 15f, 8.2f, bold = s.severity == "Severe", color = sevColor)
            page.drawText(noteStr, MARGIN + colOffsets[4], y + 15f, 8.0f, bold = false, color = TEXT_MUTED)
            y += 24f
        }
        if (rows.any { it.isBackDated }) {
            page.drawText("* Back-dated entry (logged after the symptom occurred).", MARGIN, y + 16f, 8f, bold = false, color = AMBER)
        }
        drawFooter(page, pageNum, totalPages)
    }

    private fun drawSymptomStripsPage(
        page: PdfPageBuilder,
        entries: List<SymptomEntry>,
        pageNum: Int,
        totalPages: Int
    ) {
        drawReportHeader(
            page = page,
            title = "PATIENT SYMPTOM ECG STRIPS",
            subtitle = "Correlated Lead II / Polar H10 Strips | 25 mm/s | 10 mm/mV",
            rightBadge = "HOLTER PAGE $pageNum/$totalPages"
        )
        var y = 94f
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        entries.forEach { entry ->
            val bdMarker = if (entry.isBackDated) " (Back-dated)" else ""
            val sevPart = if (entry.severity.isNotBlank()) " | ${entry.severity}" else ""
            val headerStr = "${entry.tag.ifBlank { "Patient Symptom" }}$bdMarker | ${timeFmt.format(Date(entry.timestampMs))} | HR: ${if (entry.heartRateBpm > 0) "${entry.heartRateBpm} bpm" else "-"}$sevPart"
            page.drawText(headerStr, MARGIN, y, 9.2f, bold = true, color = NAVY)
            y += 11f
            val subText = if (entry.notes.isNotBlank()) entry.notes else "Patient-marked symptom (excluded from PAC/PVC/SVT counts)"
            page.drawText(subText, MARGIN, y, 8.2f, bold = false, color = TEXT_MUTED)
            y += 6f

            val stripRect = RectF(MARGIN, y, PAGE_WIDTH - MARGIN, y + 185f)
            if (entry.leadSamplesMv.isNotEmpty()) {
                val snap = ArrhythmiaSnapshot(
                    id = "pdf_sym_${entry.id}",
                    type = RhythmEventType.SYMPTOM_EVENT,
                    title = entry.tag.ifBlank { "Patient Symptom" },
                    details = entry.notes,
                    eventTimestampMs = entry.timestampMs,
                    endTimestampMs = entry.timestampMs,
                    durationSeconds = entry.leadSamplesMv.size / entry.sampleRateHz.coerceAtLeast(1f),
                    windowStartMs = if (entry.windowStartMs > 0L) entry.windowStartMs else entry.timestampMs - 3000L,
                    sampleRateHz = entry.sampleRateHz.coerceAtLeast(1f),
                    leadSamplesMv = entry.leadSamplesMv,
                    beatMarkersInSnippet = entry.beatMarkersInSnippet,
                    heartRateBpm = entry.heartRateBpm,
                    qrsWidthMs = 0f,
                    rrIntervalMs = if (entry.heartRateBpm > 0) 60000f / entry.heartRateBpm else 0f,
                    couplingRatioPercent = 0,
                    compensatoryPauseMs = 0f
                )
                drawCalibratedEcgStrip(page, stripRect, snap, 0, snap.leadSamplesMv.size)
            } else {
                page.fillRect(stripRect.left, stripRect.top, stripRect.right, stripRect.bottom, CARD_BG)
                page.strokeRect(stripRect.left, stripRect.top, stripRect.right, stripRect.bottom, BORDER_GRAY, 0.9f)
                page.drawText(
                    "No ECG data recorded at this timestamp",
                    stripRect.left + 16f,
                    stripRect.top + stripRect.height() / 2f,
                    9.5f,
                    bold = false,
                    color = TEXT_MUTED
                )
            }
            y += 205f
        }
        drawFooter(page, pageNum, totalPages)
    }

    private fun drawCalibratedEcgStrip(
        page: PdfPageBuilder,
        rect: RectF,
        snapshot: ArrhythmiaSnapshot,
        startSample: Int,
        endSample: Int
    ) {
        page.fillRect(rect.left, rect.top, rect.right, rect.bottom, ECG_BG)

        val minorStep = 3.2f
        var gx = rect.left
        var stepIdx = 0
        while (gx <= rect.right) {
            val isMaj = stepIdx % 5 == 0
            page.drawLine(gx, rect.top, gx, rect.bottom, if (isMaj) ECG_GRID_MAJOR else ECG_GRID_MINOR, if (isMaj) 0.75f else 0.35f)
            gx += minorStep
            stepIdx++
        }
        var gy = rect.top
        stepIdx = 0
        while (gy <= rect.bottom) {
            val isMaj = stepIdx % 5 == 0
            page.drawLine(rect.left, gy, rect.right, gy, if (isMaj) ECG_GRID_MAJOR else ECG_GRID_MINOR, if (isMaj) 0.75f else 0.35f)
            gy += minorStep
            stepIdx++
        }

        page.strokeRect(rect.left, rect.top, rect.right, rect.bottom, BORDER_GRAY, 1.0f)

        val midY = rect.top + rect.height() * 0.56f
        val scalePxPerMv = rect.height() * 0.28f

        val calX = rect.left + 8f
        val calW = 12f
        page.drawPolyline(
            xs = floatArrayOf(calX, calX + 2f, calX + 2f, calX + calW - 2f, calX + calW - 2f, calX + calW),
            ys = floatArrayOf(midY, midY, midY - scalePxPerMv, midY - scalePxPerMv, midY, midY),
            color = TEXT_DARK,
            strokeWidth = 1.2f
        )

        val plotLeft = calX + calW + 6f
        val plotRight = rect.right - 6f
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val count = (endSample - startSample).coerceAtLeast(1)

        if (snapshot.leadSamplesMv.isNotEmpty() && startSample < endSample) {
            val xs = FloatArray(endSample - startSample)
            val ys = FloatArray(endSample - startSample)
            for (i in startSample until endSample) {
                val localIdx = i - startSample
                val frac = localIdx.toFloat() / (count - 1).coerceAtLeast(1).toFloat()
                val mv = snapshot.leadSamplesMv[i].let { if (it.isFinite()) it else 0f }
                xs[localIdx] = plotLeft + frac * plotW
                ys[localIdx] = (midY - mv * scalePxPerMv).coerceIn(rect.top + 4f, rect.bottom - 14f)
            }
            page.drawPolyline(xs, ys, TRACE_DARK, 1.25f)
        }

        val fs = snapshot.sampleRateHz.coerceAtLeast(1f)
        val sliceStartMs = snapshot.windowStartMs + ((startSample / fs) * 1000f).toLong()
        val sliceEndMs = snapshot.windowStartMs + ((endSample / fs) * 1000f).toLong()
        val sliceSpanMs = (sliceEndMs - sliceStartMs).coerceAtLeast(1L)

        snapshot.beatMarkersInSnippet.forEach { ann ->
            if (ann.timestampMs in sliceStartMs..sliceEndMs) {
                val frac = (ann.timestampMs - sliceStartMs).toFloat() / sliceSpanMs.toFloat()
                val x = plotLeft + frac * plotW
                val markerColor = when (ann.beatType) {
                    BeatType.VEB -> RED
                    BeatType.SVEB -> AMBER
                    BeatType.NORMAL -> GREEN
                    else -> TEAL
                }
                page.fillCircle(x, rect.top + 14f, 2.5f, markerColor)
                page.drawText(ann.beatType.code, x - 3f, rect.top + 10f, 8f, bold = true, color = markerColor)
            }
        }

        val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        page.drawText(tf.format(Date(sliceStartMs)), plotLeft, rect.bottom - 3f, 7.5f, bold = false, color = TEXT_MUTED)
        page.drawText(tf.format(Date(sliceEndMs)), plotRight - 36f, rect.bottom - 3f, 7.5f, bold = false, color = TEXT_MUTED)
    }

    private fun drawHrTrendChartPdf(
        page: PdfPageBuilder,
        rect: RectF,
        hrPoints: List<Pair<Long, Int>>,
        startMs: Long,
        endMs: Long
    ) {
        page.fillRect(rect.left, rect.top, rect.right, rect.bottom, Color.WHITE)
        page.strokeRect(rect.left, rect.top, rect.right, rect.bottom, BORDER_GRAY, 1.0f)

        val leftM = rect.left + 32f
        val rightM = rect.right - 10f
        val topM = rect.top + 10f
        val botM = rect.bottom - 18f
        val plotW = (rightM - leftM).coerceAtLeast(1f)
        val plotH = (botM - topM).coerceAtLeast(1f)

        listOf(40, 60, 100, 140, 180).forEach { bpm ->
            val norm = (bpm - 40f) / 140f
            val y = botM - norm * plotH
            page.drawLine(leftM, y, rightM, y, GRID_LIGHT, 0.8f)
            page.drawText("$bpm", rect.left + 4f, y + 3f, 8f, bold = false, color = TEXT_MUTED)
        }

        if (hrPoints.isNotEmpty() && endMs > startMs) {
            val span = (endMs - startMs).coerceAtLeast(1000L).toFloat()
            val xs = FloatArray(hrPoints.size)
            val ys = FloatArray(hrPoints.size)
            hrPoints.forEachIndexed { i, (t, bpm) ->
                xs[i] = leftM + (((t - startMs).toFloat() / span).coerceIn(0f, 1f)) * plotW
                val normY = ((bpm.toFloat() - 40f) / 140f).coerceIn(0f, 1f)
                ys[i] = botM - normY * plotH
            }
            page.drawPolyline(xs, ys, TEAL, 1.6f)
            val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
            page.drawText(tf.format(Date(startMs)), leftM, rect.bottom - 4f, 8f, bold = false, color = TEXT_MUTED)
            page.drawText(tf.format(Date(endMs)), rightM - 24f, rect.bottom - 4f, 8f, bold = false, color = TEXT_MUTED)
        } else {
            page.drawText("N/A - No HR trend samples recorded from Polar H10.", leftM + 10f, topM + plotH / 2f, 8f, bold = false, color = TEXT_MUTED)
        }
    }

    private fun drawStTrendChartPdf(
        page: PdfPageBuilder,
        rect: RectF,
        stPoints: List<StSegmentPoint>,
        startMs: Long,
        endMs: Long
    ) {
        page.fillRect(rect.left, rect.top, rect.right, rect.bottom, Color.WHITE)
        page.strokeRect(rect.left, rect.top, rect.right, rect.bottom, BORDER_GRAY, 1.0f)

        val leftM = rect.left + 38f
        val rightM = rect.right - 10f
        val topM = rect.top + 8f
        val botM = rect.bottom - 16f
        val plotW = (rightM - leftM).coerceAtLeast(1f)
        val plotH = (botM - topM).coerceAtLeast(1f)

        listOf(200, 100, 0, -100, -200).forEach { uv ->
            val norm = (uv + 250f) / 500f
            val y = botM - norm * plotH
            val col = when {
                abs(uv) == 100 -> RED
                uv == 0 -> BORDER_GRAY
                else -> GRID_LIGHT
            }
            page.drawLine(leftM, y, rightM, y, col, if (abs(uv) == 100) 0.5f else 0.8f)
            page.drawText("${uv}uV", rect.left + 3f, y + 3f, 7f, bold = false, color = TEXT_MUTED)
        }

        if (stPoints.size >= 2 && endMs > startMs) {
            val span = (endMs - startMs).coerceAtLeast(1000L).toFloat()
            val xs = FloatArray(stPoints.size)
            val ys = FloatArray(stPoints.size)
            stPoints.forEachIndexed { i, pt ->
                xs[i] = leftM + (((pt.timestampMs - startMs).toFloat() / span).coerceIn(0f, 1f)) * plotW
                val normY = ((pt.stLevelUv.coerceIn(-250f, 250f) + 250f) / 500f)
                ys[i] = botM - normY * plotH
            }
            page.drawPolyline(xs, ys, BLUE, 1.4f)
            val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
            page.drawText(tf.format(Date(startMs)), leftM, rect.bottom - 4f, 7.5f, bold = false, color = TEXT_MUTED)
            page.drawText(tf.format(Date(endMs)), rightM - 24f, rect.bottom - 4f, 7.5f, bold = false, color = TEXT_MUTED)
        } else {
            page.drawText("N/A - Clean sinus beats required for ST trend.", leftM + 10f, topM + plotH / 2f, 8f, bold = false, color = TEXT_MUTED)
        }
    }

    private fun drawReportHeader(page: PdfPageBuilder, title: String, subtitle: String, rightBadge: String) {
        page.fillRect(0f, 0f, PAGE_WIDTH, 76f, NAVY)
        page.fillRect(0f, 72f, PAGE_WIDTH, 76f, TEAL)
        page.drawText(title, MARGIN, 32f, 15f, bold = true, color = Color.WHITE)
        page.drawText(subtitle, MARGIN, 52f, 9.5f, bold = false, color = BORDER_GRAY)
        page.drawRightAlignedText(rightBadge, PAGE_WIDTH - MARGIN, 32f, 9f, bold = true, color = TEAL)
    }

    private fun drawSectionBox(
        page: PdfPageBuilder,
        top: Float,
        height: Float,
        title: String,
        content: (Float) -> Unit
    ): Float {
        val rect = RectF(MARGIN, top, PAGE_WIDTH - MARGIN, top + height)
        drawCardRect(page, rect, title, content)
        return top + height
    }

    private fun drawCardRect(page: PdfPageBuilder, rect: RectF, title: String, content: (Float) -> Unit) {
        page.fillRect(rect.left, rect.top, rect.right, rect.bottom, CARD_BG)
        page.fillRect(rect.left, rect.top, rect.right, rect.top + 18f, HEADER_BAR_BG)
        page.strokeRect(rect.left, rect.top, rect.right, rect.bottom, BORDER_GRAY, 0.9f)
        page.drawText(title, rect.left + 10f, rect.top + 12.5f, 9.5f, bold = true, color = NAVY)
        content(rect.top + 6f)
    }

    // Generous key width calculation + spacing prevents Helvetica label/value collisions
    private fun drawKeyValue(page: PdfPageBuilder, x: Float, y: Float, key: String, value: String, valueColor: Int) {
        page.drawText(key, x, y, 8.8f, bold = false, color = TEXT_MUTED)
        val kw = estimateTextWidth(key, 8.8f, bold = false)
        page.drawText(value, x + kw + 10f, y, 9.2f, bold = true, color = valueColor)
    }

    private fun drawWrappedText(
        page: PdfPageBuilder,
        text: String,
        x: Float,
        startY: Float,
        maxWidth: Float,
        textSize: Float,
        color: Int
    ): Int {
        val words = text.split(" ")
        var line = StringBuilder()
        var y = startY
        var lines = 0
        for (w in words) {
            val test = if (line.isEmpty()) w else "$line $w"
            if (estimateTextWidth(test, textSize, bold = false) > maxWidth && line.isNotEmpty()) {
                page.drawText(line.toString(), x, y, textSize, bold = false, color = color)
                y += textSize + 3.5f
                lines++
                line = StringBuilder(w)
            } else {
                line = StringBuilder(test)
            }
        }
        if (line.isNotEmpty()) {
            page.drawText(line.toString(), x, y, textSize, bold = false, color = color)
            lines++
        }
        return lines
    }

    private fun drawFooter(page: PdfPageBuilder, pageNum: Int, totalPages: Int) {
        val generatedStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        page.drawText(
            "Polar ECG Holter | Generated $generatedStr | Not clinician-reviewed (estimates & trends only)",
            MARGIN, PAGE_HEIGHT - 16f, 7.6f, bold = false, color = TEXT_MUTED
        )
        page.drawRightAlignedText("Page $pageNum of $totalPages", PAGE_WIDTH - MARGIN, PAGE_HEIGHT - 16f, 8f, bold = false, color = TEXT_MUTED)
    }

    private fun estimateTextWidth(text: String, size: Float, bold: Boolean): Float {
        val factor = if (bold) 0.58f else 0.54f
        return text.length * size * factor
    }

    private fun createReportFile(context: Context, fileName: String): File {
        val dir = File(context.filesDir, "reports")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, fileName)
    }

    fun getShareUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    fun sharePdf(context: Context, file: File, subject: String) {
        try {
            val uri = getShareUri(context, file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subject)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "Share / Export Clinical PDF")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share PDF safely: ${e.message}", e)
        }
    }

    fun openPdf(context: Context, file: File) {
        try {
            val uri = getShareUri(context, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "No PDF viewer installed, falling back to share sheet: ${e.message}")
            sharePdf(context, file, file.nameWithoutExtension)
        }
    }
}

private class VectorPdfDocument(
    private val pageWidth: Float,
    private val pageHeight: Float
) {
    private val pages = ArrayList<PdfPageBuilder>()

    fun startPage(): PdfPageBuilder {
        val page = PdfPageBuilder(pageWidth, pageHeight)
        pages.add(page)
        return page
    }

    fun writeTo(out: java.io.OutputStream) {
        val baos = ByteArrayOutputStream()
        fun writeAscii(s: String) {
            baos.write(s.toByteArray(StandardCharsets.US_ASCII))
        }

        val totalObjs = 4 + pages.size * 2
        val offsets = IntArray(totalObjs + 1)

        writeAscii("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")

        offsets[1] = baos.size()
        writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        val kidsList = pages.indices.joinToString(" ") { "${5 + it * 2} 0 R" }
        offsets[2] = baos.size()
        writeAscii("2 0 obj\n<< /Type /Pages /Kids [ $kidsList ] /Count ${pages.size} >>\nendobj\n")

        offsets[3] = baos.size()
        writeAscii("3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>\nendobj\n")

        offsets[4] = baos.size()
        writeAscii("4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>\nendobj\n")

        pages.forEachIndexed { idx, page ->
            val pageObjNum = 5 + idx * 2
            val contentObjNum = pageObjNum + 1
            val streamBytes = page.buildStreamBytes()

            offsets[pageObjNum] = baos.size()
            writeAscii(
                "$pageObjNum 0 obj\n" +
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${fmt(pageWidth)} ${fmt(pageHeight)}] " +
                    "/Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> " +
                    "/Contents $contentObjNum 0 R >>\nendobj\n"
            )

            offsets[contentObjNum] = baos.size()
            writeAscii("$contentObjNum 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n")
            baos.write(streamBytes)
            writeAscii("\nendstream\nendobj\n")
        }

        val xrefOffset = baos.size()
        writeAscii("xref\n0 ${totalObjs + 1}\n")
        writeAscii("0000000000 65535 f \n")
        for (i in 1..totalObjs) {
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeAscii("trailer\n<< /Size ${totalObjs + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")

        out.write(baos.toByteArray())
        out.flush()
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)
}

private class PdfPageBuilder(
    private val pageWidth: Float,
    private val pageHeight: Float
) {
    private val sb = StringBuilder(4096)

    private fun py(yCanvas: Float): Float = pageHeight - yCanvas

    private fun rgb(color: Int): String {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        return String.format(Locale.US, "%.3f %.3f %.3f", r, g, b)
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

    fun fillRect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        val yBottomPdf = py(bottom)
        sb.append(rgb(color)).append(" rg ")
            .append(fmt(left)).append(' ').append(fmt(yBottomPdf)).append(' ')
            .append(fmt(w)).append(' ').append(fmt(h)).append(" re f\n")
    }

    fun strokeRect(left: Float, top: Float, right: Float, bottom: Float, color: Int, strokeWidth: Float) {
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        val yBottomPdf = py(bottom)
        sb.append(fmt(strokeWidth)).append(" w ")
            .append(rgb(color)).append(" RG ")
            .append(fmt(left)).append(' ').append(fmt(yBottomPdf)).append(' ')
            .append(fmt(w)).append(' ').append(fmt(h)).append(" re S\n")
    }

    fun drawLine(x1: Float, y1: Float, x2: Float, y2: Float, color: Int, strokeWidth: Float) {
        sb.append(fmt(strokeWidth)).append(" w ")
            .append(rgb(color)).append(" RG ")
            .append(fmt(x1)).append(' ').append(fmt(py(y1))).append(" m ")
            .append(fmt(x2)).append(' ').append(fmt(py(y2))).append(" l S\n")
    }

    fun drawPolyline(xs: FloatArray, ys: FloatArray, color: Int, strokeWidth: Float) {
        if (xs.isEmpty() || xs.size != ys.size) return
        sb.append(fmt(strokeWidth)).append(" w 1 j 1 J ")
            .append(rgb(color)).append(" RG ")
            .append(fmt(xs[0])).append(' ').append(fmt(py(ys[0]))).append(" m ")
        for (i in 1 until xs.size) {
            sb.append(fmt(xs[i])).append(' ').append(fmt(py(ys[i]))).append(" l ")
        }
        sb.append("S\n")
    }

    fun fillCircle(cx: Float, cy: Float, r: Float, color: Int) {
        val cyPdf = py(cy)
        val k = 0.5522848f * r
        sb.append(rgb(color)).append(" rg ")
            .append(fmt(cx + r)).append(' ').append(fmt(cyPdf)).append(" m ")
            .append(fmt(cx + r)).append(' ').append(fmt(cyPdf + k)).append(' ')
            .append(fmt(cx + k)).append(' ').append(fmt(cyPdf + r)).append(' ')
            .append(fmt(cx)).append(' ').append(fmt(cyPdf + r)).append(" c ")
            .append(fmt(cx - k)).append(' ').append(fmt(cyPdf + r)).append(' ')
            .append(fmt(cx - r)).append(' ').append(fmt(cyPdf + k)).append(' ')
            .append(fmt(cx - r)).append(' ').append(fmt(cyPdf)).append(" c ")
            .append(fmt(cx - r)).append(' ').append(fmt(cyPdf - k)).append(' ')
            .append(fmt(cx - k)).append(' ').append(fmt(cyPdf - r)).append(' ')
            .append(fmt(cx)).append(' ').append(fmt(cyPdf - r)).append(" c ")
            .append(fmt(cx + k)).append(' ').append(fmt(cyPdf - r)).append(' ')
            .append(fmt(cx + r)).append(' ').append(fmt(cyPdf - k)).append(' ')
            .append(fmt(cx + r)).append(' ').append(fmt(cyPdf)).append(" c f\n")
    }

    fun drawText(text: String, x: Float, baselineY: Float, size: Float, bold: Boolean, color: Int) {
        val fontRef = if (bold) "/F2" else "/F1"
        val safe = escapePdfText(text)
        sb.append("BT ").append(fontRef).append(' ').append(fmt(size)).append(" Tf ")
            .append(rgb(color)).append(" rg ")
            .append(fmt(x)).append(' ').append(fmt(py(baselineY))).append(" Td (")
            .append(safe).append(") Tj ET\n")
    }

    fun drawRightAlignedText(text: String, rightX: Float, baselineY: Float, size: Float, bold: Boolean, color: Int) {
        val w = text.length * size * (if (bold) 0.56f else 0.52f)
        drawText(text, (rightX - w).coerceAtLeast(8f), baselineY, size, bold, color)
    }

    private fun escapePdfText(raw: String): String {
        val clean = raw
            .replace("•", "-")
            .replace("µ", "u")
            .replace("–", "-")
            .replace("—", "-")
            .replace("·", "|")
        val out = StringBuilder(clean.length)
        for (ch in clean) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '(' -> out.append("\\(")
                ')' -> out.append("\\)")
                in '\u0020'..'\u007E' -> out.append(ch)
                else -> out.append(' ')
            }
        }
        return out.toString()
    }

    fun buildStreamBytes(): ByteArray {
        return sb.toString().toByteArray(StandardCharsets.ISO_8859_1)
    }
}
