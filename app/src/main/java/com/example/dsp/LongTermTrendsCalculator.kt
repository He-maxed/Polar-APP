package com.example.dsp

import com.example.data.RecordingSessionEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.roundToInt

enum class TrendGrouping(val label: String) {
    DAY("Day"),
    WEEK("Week")
}

data class TrendBucketPoint(
    val key: String,
    val label: String,
    val sessionCount: Int,
    val restingHrBpm: Int,
    val meanHrBpm: Int,
    val hrvSdnnMs: Float,
    val pacCount: Int,
    val pvcCount: Int
) {
    val totalEctopic: Int get() = pacCount + pvcCount
}

data class LongTermTrendsSummary(
    val grouping: TrendGrouping,
    val points: List<TrendBucketPoint>,
    val totalSessions: Int,
    val avgRestingHrBpm: Int,
    val avgHrvSdnnMs: Float,
    val totalPac: Int,
    val totalPvc: Int
) {
    val totalEctopic: Int get() = totalPac + totalPvc
}

/**
 * Pure-Kotlin aggregator that groups saved Holter/ECG recording sessions by Day or Week
 * to track long-term trends in resting HR, HRV (SDNN), and ectopic beat counts (PAC/PVC).
 *
 * Uses only persisted session metadata — zero schema migration required.
 */
object LongTermTrendsCalculator {

    private val dayLabelFmt = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    fun compute(
        sessions: List<RecordingSessionEntity>,
        grouping: TrendGrouping,
        zoneId: ZoneId = ZoneId.systemDefault(),
        maxBuckets: Int = 14
    ): LongTermTrendsSummary {
        if (sessions.isEmpty()) {
            return LongTermTrendsSummary(
                grouping = grouping,
                points = emptyList(),
                totalSessions = 0,
                avgRestingHrBpm = 0,
                avgHrvSdnnMs = 0f,
                totalPac = 0,
                totalPvc = 0
            )
        }

        val weekFields = WeekFields.ISO
        val grouped = sessions
            .filter { it.startTimestampMs > 0L }
            .groupBy { session ->
                val date = Instant.ofEpochMilli(session.startTimestampMs).atZone(zoneId).toLocalDate()
                when (grouping) {
                    TrendGrouping.DAY -> date
                    TrendGrouping.WEEK -> {
                        val monday = date.with(weekFields.dayOfWeek(), 1)
                        monday
                    }
                }
            }
            .toSortedMap()

        val allPoints = grouped.map { (bucketDate, bucketSessions) ->
            val minHrs = bucketSessions.map { it.minHr }.filter { it > 0 }
            val meanHrs = bucketSessions.map { it.meanHr }.filter { it > 0 }
            val hrvVals = bucketSessions.map { it.sdnnMs }.filter { it > 0f && it.isFinite() }

            val restingHr = when {
                minHrs.isNotEmpty() -> minHrs.average().roundToInt()
                meanHrs.isNotEmpty() -> meanHrs.average().roundToInt()
                else -> 0
            }
            val meanHr = if (meanHrs.isNotEmpty()) meanHrs.average().roundToInt() else 0
            val avgSdnn = if (hrvVals.isNotEmpty()) hrvVals.average().toFloat() else 0f
            val pac = bucketSessions.sumOf { it.svebCount.coerceAtLeast(0) }
            val pvc = bucketSessions.sumOf { it.vebCount.coerceAtLeast(0) }

            val label = when (grouping) {
                TrendGrouping.DAY -> bucketDate.format(dayLabelFmt)
                TrendGrouping.WEEK -> "Wk ${bucketDate.format(dayLabelFmt)}"
            }
            val key = bucketDate.toString()

            TrendBucketPoint(
                key = key,
                label = label,
                sessionCount = bucketSessions.size,
                restingHrBpm = restingHr,
                meanHrBpm = meanHr,
                hrvSdnnMs = avgSdnn,
                pacCount = pac,
                pvcCount = pvc
            )
        }

        val capped = if (allPoints.size > maxBuckets) {
            allPoints.takeLast(maxBuckets)
        } else {
            allPoints
        }

        val validResting = capped.map { it.restingHrBpm }.filter { it > 0 }
        val validHrv = capped.map { it.hrvSdnnMs }.filter { it > 0f }

        return LongTermTrendsSummary(
            grouping = grouping,
            points = capped,
            totalSessions = sessions.size,
            avgRestingHrBpm = if (validResting.isNotEmpty()) validResting.average().roundToInt() else 0,
            avgHrvSdnnMs = if (validHrv.isNotEmpty()) validHrv.average().toFloat() else 0f,
            totalPac = sessions.sumOf { it.svebCount.coerceAtLeast(0) },
            totalPvc = sessions.sumOf { it.vebCount.coerceAtLeast(0) }
        )
    }

    /** Convenience helper for JVM tests constructing dates directly. */
    fun epochMsFor(date: LocalDate, hour: Int = 9, zoneId: ZoneId = ZoneOffset.UTC): Long {
        return date.atTime(hour, 0).atZone(zoneId).toInstant().toEpochMilli()
    }
}
