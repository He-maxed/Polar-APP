package com.example.dsp

import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.HourlyHolterStat
import com.example.model.HolterReportSummary
import com.example.model.HrvResult
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
import com.example.model.WaveAnalysisResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Builds a complete, 100% data-driven clinical Holter summary from real ECG beats,
 * arrhythmias (strictly separated from ST changes), signal quality telemetry,
 * wave intervals, HRV metrics, and captured ECG lead snapshots.
 */
object HolterReportBuilder {

    fun build(
        sessionTitle: String,
        startTimestampMs: Long,
        durationSeconds: Long,
        sampleRateHz: Float,
        annotations: List<BeatAnnotation>,
        events: List<RhythmEvent>,
        snapshots: List<ArrhythmiaSnapshot>,
        waveAnalysis: WaveAnalysisResult?,
        hrvResult: HrvResult?,
        hrHistory: List<Pair<Long, Int>>,
        fullSignal: FloatArray,
        stEvents: List<RhythmEvent> = events.filter { !it.type.isArrhythmia },
        stHistory: List<StSegmentPoint> = emptyList(),
        signalQuality: SignalQualityStatus? = null
    ): HolterReportSummary {
        val arrhythmiaOnly = events.filter { it.type.isArrhythmia }
        val nonArtifactBeats = annotations.filter { it.beatType != BeatType.ARTIFACT }
        val totalBeats = nonArtifactBeats.size

        val validHrBeats = nonArtifactBeats.mapNotNull { ann ->
            if (ann.rrIntervalMs in 200f..2500f) {
                Pair(ann.timestampMs, (60000f / ann.rrIntervalMs).roundToInt().coerceIn(25, 280))
            } else null
        }

        val minHrPair = validHrBeats.minByOrNull { it.second }
            ?: hrHistory.minByOrNull { it.second }
        val maxHrPair = validHrBeats.maxByOrNull { it.second }
            ?: hrHistory.maxByOrNull { it.second }
        val meanHr = when {
            hrvResult != null && hrvResult.averageHrBpm > 0f -> hrvResult.averageHrBpm.roundToInt()
            validHrBeats.isNotEmpty() -> validHrBeats.map { it.second }.average().roundToInt()
            hrHistory.isNotEmpty() -> hrHistory.map { it.second }.average().roundToInt()
            else -> 0
        }

        val pvcTotal = nonArtifactBeats.count { it.beatType == BeatType.VEB }
        val pacTotal = nonArtifactBeats.count { it.beatType == BeatType.SVEB }
        val pvcBurden = if (totalBeats > 0) (pvcTotal * 100f) / totalBeats else 0f
        val pacBurden = if (totalBeats > 0) (pacTotal * 100f) / totalBeats else 0f

        val pvcCouplets = arrhythmiaOnly.count { it.type == RhythmEventType.VEB_COUPLET }
        val pvcTriplets = arrhythmiaOnly.count { it.type == RhythmEventType.VEB_TRIPLET }
        val nsvtEpisodes = arrhythmiaOnly.count { it.type == RhythmEventType.NSVT }
        val vtRuns = arrhythmiaOnly.count { it.type == RhythmEventType.VEB_RUN }
        val bigeminy = arrhythmiaOnly.count { it.type == RhythmEventType.BIGEMINY }
        val trigeminy = arrhythmiaOnly.count { it.type == RhythmEventType.TRIGEMINY }
        val atrialRuns = arrhythmiaOnly.count { it.type == RhythmEventType.SVEB_RUN }

        val sustainedSvtEvents = arrhythmiaOnly.filter { it.type == RhythmEventType.TACHYCARDIA }
        val nsSvtEvents = arrhythmiaOnly.filter { it.type == RhythmEventType.NS_SVT }
        val allSvtEvents = sustainedSvtEvents + nsSvtEvents
        val svtSnaps = snapshots.filter {
            it.type == RhythmEventType.TACHYCARDIA || it.type == RhythmEventType.NS_SVT
        }
        val svtFastestBpm = svtSnaps.maxOfOrNull { it.heartRateBpm } ?: 0
        val svtLongestSec = allSvtEvents.maxOfOrNull { it.durationSeconds } ?: 0f

        val afibEpisodes = arrhythmiaOnly.count { it.type == RhythmEventType.AFIB_SUSPECT }
        val pauseEvents = arrhythmiaOnly.filter { it.type == RhythmEventType.PAUSE }
        val longestPauseMs = pauseEvents.maxOfOrNull { it.durationSeconds * 1000f }
            ?: nonArtifactBeats.filter { it.rrIntervalMs in 200f..5000f }.maxOfOrNull { it.rrIntervalMs }
            ?: 0f
        val bradyEpisodes = arrhythmiaOnly.count { it.type == RhythmEventType.BRADYCARDIA }

        val stElev = stEvents.count { it.type == RhythmEventType.ST_ELEVATION }
        val stDep = stEvents.count { it.type == RhythmEventType.ST_DEPRESSION }

        val totalEctopy = pvcTotal + pacTotal
        val extrap24h = if (durationSeconds >= 60L && totalBeats > 0) {
            ((totalEctopy.toDouble() / durationSeconds.toDouble()) * 86400.0).roundToInt()
        } else 0

        val effectiveStart = when {
            startTimestampMs > 0L -> startTimestampMs
            nonArtifactBeats.isNotEmpty() -> nonArtifactBeats.first().timestampMs
            else -> 0L
        }
        val effectiveEnd = if (effectiveStart > 0L) {
            effectiveStart + (durationSeconds * 1000L).coerceAtLeast(1000L)
        } else 0L

        val effectiveStHistory = if (stHistory.isNotEmpty()) {
            stHistory
        } else {
            nonArtifactBeats.filter { it.beatType == BeatType.NORMAL }.map {
                StSegmentPoint(it.timestampMs, it.stElevationMv * 1000f, it.stElevationMv * 1000f)
            }
        }

        val resolvedQuality = signalQuality ?: if (fullSignal.isNotEmpty() && sampleRateHz > 0f) {
            SignalQualityAnalyzer.analyzeSignal(fullSignal, sampleRateHz, effectiveStart).status
        } else {
            SignalQualityStatus()
        }

        val hourlyStats = buildIntervalBreakdown(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            durationSeconds = durationSeconds,
            annotations = nonArtifactBeats,
            events = arrhythmiaOnly
        )

        val prioritized = snapshots
            .filter { it.type.isArrhythmia }
            .sortedWith(
                compareBy<ArrhythmiaSnapshot> { priorityRank(it.type) }
                    .thenBy { it.eventTimestampMs }
            ).take(12)

        // 100% Real Clinical Findings
        val findings = ArrayList<String>()
        if (totalBeats == 0) {
            findings.add("No ECG beats analyzed yet. Connect Polar H10 or load a recorded Holter session to generate real clinical findings.")
        } else {
            val durStr = formatDuration(durationSeconds)
            val hrSummaryStr = if (meanHr > 0) {
                "Mean HR: $meanHr bpm, Range: ${minHrPair?.second ?: "-"}-${maxHrPair?.second ?: "-"} bpm"
            } else {
                "Mean HR: N/A, Range: N/A"
            }
            findings.add("Analyzed $totalBeats clean cardiac cycles over $durStr at ${sampleRateHz.toInt()} Hz ($hrSummaryStr).")
            if (resolvedQuality.state == com.example.model.SignalQualityState.UNKNOWN) {
                findings.add("Signal & Skin Contact Quality: Data unavailable.")
            } else {
                findings.add(
                    String.format(
                        Locale.US,
                        "Signal & Skin Contact Quality: %.1f%% clean trace (%d strap contact-loss event(s), %d motion/EMG artifact burst(s) excluded).",
                        resolvedQuality.cleanSignalPercent,
                        resolvedQuality.leadOffEpisodes,
                        resolvedQuality.artifactEpisodes
                    )
                )
            }

            if (pvcTotal == 0 && pacTotal == 0 && allSvtEvents.isEmpty() && nsvtEpisodes == 0 && vtRuns == 0 && afibEpisodes == 0) {
                findings.add("Predominant normal sinus rhythm with zero ventricular (PVC/NSVT/VT) or supraventricular (PAC/SVT) ectopy detected.")
            } else {
                if (pvcTotal > 0 || nsvtEpisodes > 0 || vtRuns > 0) {
                    findings.add(
                        String.format(
                            Locale.US,
                            "Ventricular Ectopy (PVC): %d beats (%.2f%% burden), %d couplet(s), %d triplet(s), %d NSVT (<30s), %d sustained VT (>=30s), %d bigeminy, %d trigeminy.",
                            pvcTotal, pvcBurden, pvcCouplets, pvcTriplets, nsvtEpisodes, vtRuns, bigeminy, trigeminy
                        )
                    )
                }
                if (pacTotal > 0 || allSvtEvents.isNotEmpty() || atrialRuns > 0) {
                    findings.add(
                        String.format(
                            Locale.US,
                            "Supraventricular (PAC & SVT): %d PACs (%.2f%% burden), %d atrial run(s), %d NS-SVT (<30s), %d sustained SVT (>=30s) (longest %.1fs).",
                            pacTotal, pacBurden, atrialRuns, nsSvtEvents.size, sustainedSvtEvents.size, svtLongestSec
                        )
                    )
                }
            }
            if (pauseEvents.isNotEmpty()) {
                findings.add(String.format(Locale.US, "Sinus Pauses: %d pause(s) >= 2.5s detected with verified skin contact (longest %.2f s).", pauseEvents.size, longestPauseMs / 1000f))
            }
            if (afibEpisodes > 0) {
                findings.add("Irregular RR intervals suggestive of Atrial Fibrillation observed in $afibEpisodes episode(s).")
            }
            if (stElev > 0 || stDep > 0) {
                findings.add("ST-Segment Deviations (separate from arrhythmias): $stElev ST-elevation and $stDep ST-depression episode(s) >= +-100 uV.")
            } else if (waveAnalysis != null && waveAnalysis.qrsDurationMs > 0f) {
                findings.add(
                    String.format(
                        Locale.US,
                        "ST Segment within normal isoelectric limits (Mean ST60: %+.0f uV, ST80: %+.0f uV).",
                        waveAnalysis.stLevelMicrovolts,
                        waveAnalysis.st80Microvolts
                    )
                )
            }
            if (waveAnalysis != null && waveAnalysis.qrsDurationMs > 0f) {
                findings.add(
                    String.format(
                        Locale.US,
                        "Intervals: QRS %.0f ms, PR %.0f ms, QT %.0f ms, QTc (Bazett) %.0f ms.",
                        waveAnalysis.qrsDurationMs, waveAnalysis.prIntervalMs, waveAnalysis.qtIntervalMs, waveAnalysis.qtcBazettMs
                    )
                )
            }
            if (hrvResult != null && hrvResult.sdnnMs > 0f) {
                val respStr = if (hrvResult.averageRespiratoryRateBpm > 0f) {
                    String.format(Locale.US, "%.1f brpm", hrvResult.averageRespiratoryRateBpm)
                } else "N/A"
                findings.add(
                    String.format(
                        Locale.US,
                        "HRV Time-Domain: SDNN %.1f ms, RMSSD %.1f ms, pNN50 %.1f%%, Resp Rate %s.",
                        hrvResult.sdnnMs, hrvResult.rmssdMs, hrvResult.pnn50Percent, respStr
                    )
                )
            }
            if (durationSeconds in 60L..3599L) {
                findings.add("Note: Recording duration is under 24 hours; 24-hour extrapolated burden ($extrap24h ectopies/day) may vary with circadian activity.")
            } else if (durationSeconds < 60L) {
                findings.add("Note: Recording duration is under 60 seconds; 24-hour ectopy extrapolation is unavailable.")
            }
        }

        return HolterReportSummary(
            sessionTitle = sessionTitle,
            startTimestampMs = effectiveStart,
            endTimestampMs = effectiveEnd,
            durationSeconds = durationSeconds,
            sampleRateHz = sampleRateHz,
            totalBeats = totalBeats,
            minHrBpm = minHrPair?.second ?: 0,
            minHrTimeMs = minHrPair?.first ?: effectiveStart,
            meanHrBpm = meanHr,
            maxHrBpm = maxHrPair?.second ?: 0,
            maxHrTimeMs = maxHrPair?.first ?: effectiveStart,
            pvcTotal = pvcTotal,
            pvcBurdenPercent = pvcBurden,
            pvcCouplets = pvcCouplets,
            pvcTriplets = pvcTriplets,
            vtRuns = vtRuns,
            nsvtEpisodes = nsvtEpisodes,
            bigeminyEpisodes = bigeminy,
            trigeminyEpisodes = trigeminy,
            pacTotal = pacTotal,
            pacBurdenPercent = pacBurden,
            atrialRuns = atrialRuns,
            svtEpisodes = sustainedSvtEvents.size,
            nsSvtEpisodes = nsSvtEvents.size,
            svtFastestBpm = svtFastestBpm,
            svtLongestSec = svtLongestSec,
            afibEpisodes = afibEpisodes,
            pauseCount = pauseEvents.size,
            longestPauseMs = longestPauseMs,
            bradycardiaEpisodes = bradyEpisodes,
            stElevationEpisodes = stElev,
            stDepressionEpisodes = stDep,
            extrapolationPer24h = extrap24h,
            waveAnalysis = waveAnalysis,
            hrvResult = hrvResult,
            hourlyStats = hourlyStats,
            hrHistory = hrHistory,
            stHistory = effectiveStHistory,
            stEvents = stEvents,
            cleanSignalPercent = resolvedQuality.cleanSignalPercent,
            leadOffEpisodes = resolvedQuality.leadOffEpisodes,
            artifactEpisodes = resolvedQuality.artifactEpisodes,
            keySnapshots = prioritized,
            clinicalFindings = findings
        )
    }

    private fun buildIntervalBreakdown(
        startMs: Long,
        endMs: Long,
        durationSeconds: Long,
        annotations: List<BeatAnnotation>,
        events: List<RhythmEvent>
    ): List<HourlyHolterStat> {
        if (annotations.isEmpty() || startMs <= 0L || endMs <= startMs) return emptyList()
        val spanMs = (endMs - startMs).coerceAtLeast(1000L)
        val bucketMs = when {
            durationSeconds >= 7200L -> 3600_000L
            durationSeconds >= 1200L -> 600_000L
            durationSeconds >= 120L -> 60_000L
            else -> spanMs
        }

        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val stats = ArrayList<HourlyHolterStat>()
        var cursor = startMs
        while (cursor < endMs) {
            val next = (cursor + bucketMs).coerceAtMost(endMs)
            val bucketBeats = annotations.filter { it.timestampMs in cursor..next }
            val bucketEvents = events.filter { it.startTimestampMs in cursor..next }
            val hrs = bucketBeats.mapNotNull {
                if (it.rrIntervalMs in 200f..2500f) (60000f / it.rrIntervalMs).roundToInt().coerceIn(25, 280) else null
            }
            stats.add(
                HourlyHolterStat(
                    intervalLabel = "${timeFmt.format(Date(cursor))}-${timeFmt.format(Date(next))}",
                    startMs = cursor,
                    endMs = next,
                    totalBeats = bucketBeats.size,
                    minHr = hrs.minOrNull() ?: 0,
                    meanHr = if (hrs.isNotEmpty()) hrs.average().roundToInt() else 0,
                    maxHr = hrs.maxOrNull() ?: 0,
                    pvcCount = bucketBeats.count { it.beatType == BeatType.VEB },
                    pacCount = bucketBeats.count { it.beatType == BeatType.SVEB },
                    svtCount = bucketEvents.count {
                        it.type == RhythmEventType.TACHYCARDIA || it.type == RhythmEventType.NS_SVT
                    },
                    pauseCount = bucketEvents.count { it.type == RhythmEventType.PAUSE }
                )
            )
            if (next <= cursor) break
            cursor = next
        }
        return stats
    }

    private fun priorityRank(type: RhythmEventType): Int = when (type) {
        RhythmEventType.VEB_RUN -> 0
        RhythmEventType.TACHYCARDIA -> 1
        RhythmEventType.NSVT -> 2
        RhythmEventType.NS_SVT -> 3
        RhythmEventType.VEB_TRIPLET -> 4
        RhythmEventType.VEB_COUPLET -> 5
        RhythmEventType.AIVR -> 6
        RhythmEventType.AFIB_SUSPECT -> 7
        RhythmEventType.PAUSE -> 8
        RhythmEventType.BIGEMINY -> 9
        RhythmEventType.TRIGEMINY -> 10
        RhythmEventType.SVEB_RUN -> 11
        RhythmEventType.PVC_ISOLATED -> 12
        RhythmEventType.PAC_ISOLATED -> 13
        RhythmEventType.BRADYCARDIA -> 14
        RhythmEventType.ST_ELEVATION -> 15
        RhythmEventType.ST_DEPRESSION -> 16
    }

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return String.format(Locale.US, "%02dh %02dm %02ds", h, m, s)
    }
}
