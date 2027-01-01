package com.example.dsp

enum class HrrStage(val label: String) {
    IDLE("Ready"),
    EXERCISING("Exercising"),
    RECOVERING("Cooling Down"),
    COMPLETE("Complete")
}

data class HrrSample(
    val timestampMs: Long,
    val hrBpm: Int
)

data class HrrState(
    val stage: HrrStage = HrrStage.IDLE,
    val peakHrBpm: Int = 0,
    val currentHrBpm: Int = 0,
    val exerciseStartMs: Long = 0L,
    val recoveryStartMs: Long = 0L,
    val elapsedExerciseSec: Long = 0L,
    val elapsedRecoverySec: Long = 0L,
    val hrAt1Min: Int? = null,
    val hrAt2Min: Int? = null,
    val hrr1Bpm: Int? = null, // peak - hr@60s
    val hrr2Bpm: Int? = null, // peak - hr@120s
    val samples: List<HrrSample> = emptyList()
)

/**
 * Pure-Kotlin state machine for Heart Rate Recovery (HRR) after exercise.
 * Tracks Peak HR during exercise, then captures HR drops at 1 minute (HRR1)
 * and 2 minutes (HRR2) after stopping using real live HR samples.
 *
 * Results are automated estimates only — not clinician-reviewed.
 */
object HeartRateRecoveryTracker {

    const val ONE_MIN_SEC = 60L
    const val TWO_MIN_SEC = 120L
    private const val CAPTURE_TOLERANCE_MS = 5_000L

    fun startExercise(nowMs: Long, currentHrBpm: Int): HrrState {
        val validHr = currentHrBpm.takeIf { it in 25..250 } ?: 0
        return HrrState(
            stage = HrrStage.EXERCISING,
            peakHrBpm = validHr,
            currentHrBpm = validHr,
            exerciseStartMs = nowMs,
            samples = if (validHr > 0) listOf(HrrSample(nowMs, validHr)) else emptyList()
        )
    }

    fun startRecovery(state: HrrState, nowMs: Long, currentHrBpm: Int): HrrState {
        val validHr = currentHrBpm.takeIf { it in 25..250 } ?: state.currentHrBpm
        val peak = maxOf(state.peakHrBpm, validHr)
        val updatedSamples = if (validHr > 0) {
            state.samples + HrrSample(nowMs, validHr)
        } else {
            state.samples
        }
        return state.copy(
            stage = HrrStage.RECOVERING,
            peakHrBpm = peak,
            currentHrBpm = validHr,
            recoveryStartMs = nowMs,
            elapsedRecoverySec = 0L,
            hrAt1Min = null,
            hrAt2Min = null,
            hrr1Bpm = null,
            hrr2Bpm = null,
            samples = updatedSamples
        )
    }

    fun onHeartRateTick(state: HrrState, nowMs: Long, hrBpm: Int): HrrState {
        val validHr = hrBpm.takeIf { it in 25..250 } ?: 0
        val effectiveHr = if (validHr > 0) validHr else state.currentHrBpm
        val updatedSamples = if (validHr > 0 && state.stage != HrrStage.IDLE && state.stage != HrrStage.COMPLETE) {
            // Keep sample history bounded to last ~10 minutes at 1 Hz
            val next = state.samples + HrrSample(nowMs, validHr)
            if (next.size > 600) next.takeLast(600) else next
        } else {
            state.samples
        }

        return when (state.stage) {
            HrrStage.IDLE, HrrStage.COMPLETE -> state.copy(currentHrBpm = effectiveHr)

            HrrStage.EXERCISING -> {
                val elapsedSec = ((nowMs - state.exerciseStartMs) / 1000L).coerceAtLeast(0L)
                state.copy(
                    currentHrBpm = effectiveHr,
                    peakHrBpm = maxOf(state.peakHrBpm, validHr),
                    elapsedExerciseSec = elapsedSec,
                    samples = updatedSamples
                )
            }

            HrrStage.RECOVERING -> {
                val elapsedMs = (nowMs - state.recoveryStartMs).coerceAtLeast(0L)
                val elapsedSec = elapsedMs / 1000L

                var hr1 = state.hrAt1Min
                var hrr1 = state.hrr1Bpm
                if (hr1 == null && elapsedSec >= ONE_MIN_SEC) {
                    val target = state.recoveryStartMs + ONE_MIN_SEC * 1000L
                    val nearest = findNearestSample(updatedSamples, target)
                    val chosen = nearest?.hrBpm ?: validHr.takeIf { it > 0 }
                    if (chosen != null && state.peakHrBpm > 0) {
                        hr1 = chosen
                        hrr1 = state.peakHrBpm - chosen
                    }
                }

                var hr2 = state.hrAt2Min
                var hrr2 = state.hrr2Bpm
                var nextStage = state.stage
                if (elapsedSec >= TWO_MIN_SEC) {
                    if (hr2 == null) {
                        val target = state.recoveryStartMs + TWO_MIN_SEC * 1000L
                        val nearest = findNearestSample(updatedSamples, target)
                        val chosen = nearest?.hrBpm ?: validHr.takeIf { it > 0 }
                        if (chosen != null && state.peakHrBpm > 0) {
                            hr2 = chosen
                            hrr2 = state.peakHrBpm - chosen
                        }
                    }
                    nextStage = HrrStage.COMPLETE
                }

                state.copy(
                    stage = nextStage,
                    currentHrBpm = effectiveHr,
                    elapsedRecoverySec = elapsedSec.coerceAtMost(TWO_MIN_SEC),
                    hrAt1Min = hr1,
                    hrAt2Min = hr2,
                    hrr1Bpm = hrr1,
                    hrr2Bpm = hrr2,
                    samples = updatedSamples
                )
            }
        }
    }

    fun reset(): HrrState = HrrState()

    private fun findNearestSample(samples: List<HrrSample>, targetMs: Long): HrrSample? {
        return samples
            .filter { kotlin.math.abs(it.timestampMs - targetMs) <= CAPTURE_TOLERANCE_MS }
            .minByOrNull { kotlin.math.abs(it.timestampMs - targetMs) }
    }
}
