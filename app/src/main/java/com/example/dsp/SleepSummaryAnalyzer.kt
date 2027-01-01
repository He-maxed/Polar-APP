package com.example.dsp

import com.example.model.AccSample
import com.example.model.HolterReportSummary
import kotlin.math.abs

enum class BodyPosition(val label: String) {
    SUPINE("Supine (Back)"),
    PRONE("Prone (Stomach)"),
    LEFT_SIDE("Left Side"),
    RIGHT_SIDE("Right Side"),
    UPRIGHT("Upright"),
    UNKNOWN("Moving / Other")
}

data class PositionBreakdownItem(
    val position: BodyPosition,
    val percent: Float,
    val sampleCount: Int
)

data class SleepSummary(
    val durationHours: Float,
    val lowestHrBpm: Int,
    val lowestHrTimeMs: Long,
    val meanHrBpm: Int,
    val hrvSdnnMs: Float,
    val hrvRmssdMs: Float,
    val pauseCount: Int,
    val longestPauseMs: Float,
    val hasPositionData: Boolean,
    val positionSamplesAnalyzed: Int,
    val dominantPosition: BodyPosition?,
    val positionBreakdown: List<PositionBreakdownItem>,
    val isLikelyOvernight: Boolean
)

/**
 * Summarizes an overnight/sleep Holter recording in a single card: lowest HR, mean HR,
 * HRV, pauses, and estimated body position derived from real Polar H10 accelerometer vectors.
 *
 * Body position heuristic (standard Polar H10 chest pod worn upright facing forward):
 *   - Dominant |X| >= 700 mg -> Upright (standing/sitting)
 *   - Dominant Z > 0 mg      -> Supine (chest facing up)
 *   - Dominant Z < 0 mg      -> Prone (chest facing down)
 *   - Dominant Y > 0 mg      -> Left Side
 *   - Dominant Y < 0 mg      -> Right Side
 *   Samples with magnitude far from 1g (> 0.25g deviation) are excluded as active movement.
 *
 * All metrics are automated estimates only — not clinician-reviewed.
 */
object SleepSummaryAnalyzer {

    fun classifySample(sample: AccSample): BodyPosition {
        val mag = sample.magnitudeG
        if (!mag.isFinite() || abs(mag - 1.0f) > 0.25f) {
            return BodyPosition.UNKNOWN
        }
        val ax = abs(sample.xMg)
        val ay = abs(sample.yMg)
        val az = abs(sample.zMg)

        return when {
            ax >= ay && ax >= az && ax >= 550 -> BodyPosition.UPRIGHT
            az >= ax && az >= ay && az >= 500 -> if (sample.zMg >= 0) BodyPosition.SUPINE else BodyPosition.PRONE
            ay >= ax && ay >= az && ay >= 500 -> if (sample.yMg >= 0) BodyPosition.LEFT_SIDE else BodyPosition.RIGHT_SIDE
            else -> BodyPosition.UNKNOWN
        }
    }

    /**
     * Streaming accumulator so 8-10 hour overnight ACC logs never load into heap at once.
     */
    class PositionAccumulator {
        private val counts = IntArray(BodyPosition.entries.size)
        private var totalCalm = 0

        fun add(samples: List<AccSample>) {
            for (s in samples) {
                val pos = classifySample(s)
                if (pos != BodyPosition.UNKNOWN) {
                    counts[pos.ordinal]++
                    totalCalm++
                }
            }
        }

        fun buildBreakdown(): Pair<Boolean, List<PositionBreakdownItem>> {
            if (totalCalm == 0) return false to emptyList()
            val items = BodyPosition.entries
                .filter { it != BodyPosition.UNKNOWN && counts[it.ordinal] > 0 }
                .map { pos ->
                    val c = counts[pos.ordinal]
                    PositionBreakdownItem(
                        position = pos,
                        percent = (c * 100f) / totalCalm.toFloat(),
                        sampleCount = c
                    )
                }
                .sortedByDescending { it.percent }
            return true to items
        }

        fun totalCalmSamples(): Int = totalCalm
    }

    fun build(
        report: HolterReportSummary,
        positionAccumulator: PositionAccumulator? = null
    ): SleepSummary {
        val durHours = report.durationSeconds / 3600f
        val hasPos = positionAccumulator?.let { it.totalCalmSamples() > 0 } == true
        val breakdown = positionAccumulator?.buildBreakdown()?.second ?: emptyList()
        val dominant = breakdown.firstOrNull()?.position
        val likelyOvernight = durHours >= 3.0f || isNighttimeSpan(report.startTimestampMs, report.endTimestampMs)

        return SleepSummary(
            durationHours = durHours,
            lowestHrBpm = report.minHrBpm,
            lowestHrTimeMs = report.minHrTimeMs,
            meanHrBpm = report.meanHrBpm,
            hrvSdnnMs = report.hrvResult?.sdnnMs ?: 0f,
            hrvRmssdMs = report.hrvResult?.rmssdMs ?: 0f,
            pauseCount = report.pauseCount,
            longestPauseMs = report.longestPauseMs,
            hasPositionData = hasPos,
            positionSamplesAnalyzed = positionAccumulator?.totalCalmSamples() ?: 0,
            dominantPosition = dominant,
            positionBreakdown = breakdown,
            isLikelyOvernight = likelyOvernight
        )
    }

    private fun isNighttimeSpan(startMs: Long, endMs: Long): Boolean {
        if (startMs <= 0L || endMs <= startMs) return false
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = startMs
        val startHour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        cal.timeInMillis = endMs
        val endHour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        return startHour >= 21 || startHour <= 5 || endHour in 4..10
    }
}
