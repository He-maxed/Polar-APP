package com.example.model

import com.example.data.BeatRecordEntity
import com.example.data.DetectionLogEntity
import com.example.data.FalsePositiveMarkEntity
import com.example.dsp.HolterReportBuilder
import kotlin.math.abs

/**
 * Matches displayed arrhythmia results / beat annotations against user-confirmed
 * false-positive marks. Timestamps rather than snapshot IDs are used because live
 * detection IDs are derived from sliding-window sample indices.
 */
object FalsePositiveMatcher {

    private const val ISOLATED_TOLERANCE_MS = 750L
    private const val EPISODE_TOLERANCE_MS = 1500L

    fun makeMark(
        sessionId: String,
        type: RhythmEventType,
        startTimestampMs: Long,
        endTimestampMs: Long = startTimestampMs
    ): FalsePositiveMarkEntity = FalsePositiveMarkEntity(
        sessionId = sessionId,
        eventType = type.name,
        timestampMs = startTimestampMs,
        endTimestampMs = maxOf(endTimestampMs, startTimestampMs)
    )

    fun fromSnapshot(sessionId: String, snapshot: ArrhythmiaSnapshot): FalsePositiveMarkEntity =
        makeMark(sessionId, snapshot.type, snapshot.eventTimestampMs, snapshot.endTimestampMs)

    fun isDuplicate(existing: List<FalsePositiveMarkEntity>, candidate: FalsePositiveMarkEntity): Boolean =
        existing.any { mark ->
            mark.eventType == candidate.eventType &&
                abs(mark.timestampMs - candidate.timestampMs) <= toleranceFor(candidate.eventType)
        }

    fun matchesSnapshot(snapshot: ArrhythmiaSnapshot, marks: List<FalsePositiveMarkEntity>): Boolean =
        marks.any { mark ->
            mark.eventType == snapshot.type.name &&
                rangesOverlap(
                    startA = mark.timestampMs,
                    endA = mark.endTimestampMs,
                    startB = snapshot.eventTimestampMs,
                    endB = snapshot.endTimestampMs,
                    extraToleranceMs = toleranceFor(mark.eventType)
                )
        }

    fun matchesEvent(event: RhythmEvent, marks: List<FalsePositiveMarkEntity>): Boolean =
        marks.any { mark ->
            mark.eventType == event.type.name &&
                rangesOverlap(
                    startA = mark.timestampMs,
                    endA = mark.endTimestampMs,
                    startB = event.startTimestampMs,
                    endB = event.endTimestampMs,
                    extraToleranceMs = toleranceFor(mark.eventType)
                )
        }

    /**
     * Ectopic beat annotations belonging to a marked false-positive PVC/PAC episode
     * are reclassified as NORMAL so counts, strips, and reports stay consistent.
     */
    fun matchesBeat(annotation: BeatAnnotation, marks: List<FalsePositiveMarkEntity>): Boolean {
        if (annotation.beatType != BeatType.VEB && annotation.beatType != BeatType.SVEB) return false
        return marks.any { mark ->
            beatTypeForEvent(mark.eventType) == annotation.beatType &&
                annotation.timestampMs in
                (mark.timestampMs - toleranceFor(mark.eventType))..(mark.endTimestampMs + toleranceFor(mark.eventType))
        }
    }

    fun beatTypeForEvent(eventType: String): BeatType? = when (eventType) {
        RhythmEventType.PVC_ISOLATED.name,
        RhythmEventType.VEB_COUPLET.name,
        RhythmEventType.VEB_TRIPLET.name,
        RhythmEventType.NSVT.name,
        RhythmEventType.VEB_RUN.name,
        RhythmEventType.AIVR.name,
        RhythmEventType.BIGEMINY.name,
        RhythmEventType.TRIGEMINY.name -> BeatType.VEB

        RhythmEventType.PAC_ISOLATED.name,
        RhythmEventType.SVEB_RUN.name -> BeatType.SVEB

        else -> null
    }

    fun toleranceFor(eventType: String): Long = when (eventType) {
        RhythmEventType.PVC_ISOLATED.name,
        RhythmEventType.PAC_ISOLATED.name -> ISOLATED_TOLERANCE_MS

        else -> EPISODE_TOLERANCE_MS
    }

    fun matchesBeatRecord(beatType: String, timestampMs: Long, marks: List<FalsePositiveMarkEntity>): Boolean {
        val annType = when (beatType) {
            BeatType.VEB.name -> BeatType.VEB
            BeatType.SVEB.name -> BeatType.SVEB
            else -> return false
        }
        return matchesBeat(
            BeatAnnotation(
                sampleIndex = 0,
                timestampMs = timestampMs,
                beatType = annType,
                rrIntervalMs = 0f,
                qrsWidthMs = 0f,
                stElevationMv = 0f,
                rAmplitudeMv = 0f
            ),
            marks
        )
    }

    fun matchesLog(eventType: String, timestampMs: Long, marks: List<FalsePositiveMarkEntity>): Boolean =
        marks.any { mark ->
            mark.eventType == eventType &&
                timestampMs in (mark.timestampMs - toleranceFor(mark.eventType))..
                (maxOf(mark.endTimestampMs, mark.timestampMs) + toleranceFor(mark.eventType))
        }

    /** Counts of persisted beats and detection logs excluded by user-marked false positives. */
    data class ExcludedCounts(
        val vebBeats: Int = 0,
        val svebBeats: Int = 0,
        val eventCounts: Map<String, Int> = emptyMap(),
        val pvcHourly: Map<Int, Int> = emptyMap(),
        val pacHourly: Map<Int, Int> = emptyMap(),
        val svtHourly: Map<Int, Int> = emptyMap(),
        val pauseHourly: Map<Int, Int> = emptyMap()
    )

    fun computeExcludedCounts(
        beats: List<BeatRecordEntity>,
        logs: List<DetectionLogEntity>,
        startMs: Long,
        bucketMs: Long
    ): ExcludedCounts {
        var veb = 0
        var sveb = 0
        for (b in beats) {
            if (b.beatType == BeatType.VEB.name) veb++
            else if (b.beatType == BeatType.SVEB.name) sveb++
        }
        val events = HashMap<String, Int>()
        val pvcH = HashMap<Int, Int>()
        val pacH = HashMap<Int, Int>()
        val svtH = HashMap<Int, Int>()
        val pauseH = HashMap<Int, Int>()
        for (l in logs) {
            events[l.eventType] = (events[l.eventType] ?: 0) + 1
            val bucket = ((l.timestampMs - startMs) / bucketMs).toInt()
            if (bucket < 0) continue
            when (l.eventType) {
                RhythmEventType.TACHYCARDIA.name,
                RhythmEventType.NS_SVT.name -> svtH[bucket] = (svtH[bucket] ?: 0) + 1
                RhythmEventType.PAUSE.name -> pauseH[bucket] = (pauseH[bucket] ?: 0) + 1
            }
        }
        for (b in beats) {
            val bucket = ((b.timestampMs - startMs) / bucketMs).toInt()
            if (bucket < 0) continue
            when (b.beatType) {
                BeatType.VEB.name -> pvcH[bucket] = (pvcH[bucket] ?: 0) + 1
                BeatType.SVEB.name -> pacH[bucket] = (pacH[bucket] ?: 0) + 1
            }
        }
        return ExcludedCounts(veb, sveb, events, pvcH, pacH, svtH, pauseH)
    }

    fun adjustHourlyStats(
        stats: List<HourlyHolterStat>,
        excluded: ExcludedCounts,
        startMs: Long,
        bucketMs: Long
    ): List<HourlyHolterStat> = stats.map { stat ->
        val bucket = ((stat.startMs - startMs) / bucketMs).toInt()
        stat.copy(
            pvcCount = (stat.pvcCount - (excluded.pvcHourly[bucket] ?: 0)).coerceAtLeast(0),
            pacCount = (stat.pacCount - (excluded.pacHourly[bucket] ?: 0)).coerceAtLeast(0),
            svtCount = (stat.svtCount - (excluded.svtHourly[bucket] ?: 0)).coerceAtLeast(0),
            pauseCount = (stat.pauseCount - (excluded.pauseHourly[bucket] ?: 0)).coerceAtLeast(0)
        )
    }

    fun adjustFullSessionMetrics(
        metrics: HolterReportBuilder.FullSessionReportMetrics,
        excluded: ExcludedCounts
    ): HolterReportBuilder.FullSessionReportMetrics {
        fun minus(field: String, amount: Int) = (amount - (excluded.eventCounts[field] ?: 0)).coerceAtLeast(0)
        return metrics.copy(
            pvcTotal = (metrics.pvcTotal - excluded.vebBeats).coerceAtLeast(0),
            pacTotal = (metrics.pacTotal - excluded.svebBeats).coerceAtLeast(0),
            pvcCouplets = minus(RhythmEventType.VEB_COUPLET.name, metrics.pvcCouplets),
            pvcTriplets = minus(RhythmEventType.VEB_TRIPLET.name, metrics.pvcTriplets),
            nsvtEpisodes = minus(RhythmEventType.NSVT.name, metrics.nsvtEpisodes),
            vtRuns = minus(RhythmEventType.VEB_RUN.name, metrics.vtRuns),
            bigeminyEpisodes = minus(RhythmEventType.BIGEMINY.name, metrics.bigeminyEpisodes),
            trigeminyEpisodes = minus(RhythmEventType.TRIGEMINY.name, metrics.trigeminyEpisodes),
            atrialRuns = minus(RhythmEventType.SVEB_RUN.name, metrics.atrialRuns),
            nsSvtEpisodes = minus(RhythmEventType.NS_SVT.name, metrics.nsSvtEpisodes),
            svtEpisodes = minus(RhythmEventType.TACHYCARDIA.name, metrics.svtEpisodes),
            afibEpisodes = minus(RhythmEventType.AFIB_SUSPECT.name, metrics.afibEpisodes),
            pauseCount = minus(RhythmEventType.PAUSE.name, metrics.pauseCount),
            bradycardiaEpisodes = minus(RhythmEventType.BRADYCARDIA.name, metrics.bradycardiaEpisodes),
            stElevationEpisodes = minus(RhythmEventType.ST_ELEVATION.name, metrics.stElevationEpisodes),
            stDepressionEpisodes = minus(RhythmEventType.ST_DEPRESSION.name, metrics.stDepressionEpisodes)
        )
    }

    private fun rangesOverlap(
        startA: Long,
        endA: Long,
        startB: Long,
        endB: Long,
        extraToleranceMs: Long
    ): Boolean {
        val loA = startA - extraToleranceMs
        val hiA = maxOf(endA, startA) + extraToleranceMs
        val loB = startB
        val hiB = maxOf(endB, startB)
        return loA <= hiB && loB <= hiA
    }
}
