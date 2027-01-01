package com.example.dsp

import kotlin.math.sqrt

enum class BreathPhase(val label: String) {
    INHALE("Inhale"),
    HOLD_IN("Hold"),
    EXHALE("Exhale"),
    HOLD_OUT("Hold")
}

enum class BreathingPreset(
    val title: String,
    val subtitle: String,
    val inhaleSec: Float,
    val holdInSec: Float,
    val exhaleSec: Float,
    val holdOutSec: Float
) {
    COHERENCE("Coherence", "5.5s / 5.5s (~5.5 bpm)", 5.5f, 0f, 5.5f, 0f),
    CALM("Calm 4-2-6", "4s in · 2s hold · 6s out", 4f, 2f, 6f, 0f),
    BOX("Box 4-4-4-4", "4s in · 4s hold · 4s out · 4s", 4f, 4f, 4f, 4f);

    val cycleSeconds: Float get() = inhaleSec + holdInSec + exhaleSec + holdOutSec
}

data class BreathingFrame(
    val phase: BreathPhase,
    val phaseProgress: Float,       // 0f..1f within current phase
    val phaseRemainingSec: Float,
    val expansion: Float,           // 0.35f (contracted) .. 1.0f (expanded)
    val completedCycles: Int,
    val elapsedSec: Float
)

data class LiveBreathingHrvStats(
    val rollingRmssdMs: Float,
    val minHrBpm: Int,
    val maxHrBpm: Int,
    val hrAmplitudeBpm: Int // RSA indicator (max - min during recent breaths)
)

/**
 * Pure-Kotlin phase timing and live RR-based HRV calculator for guided resonance breathing.
 */
object GuidedBreathingEngine {

    fun frameAt(preset: BreathingPreset, elapsedSec: Float): BreathingFrame {
        val safeElapsed = elapsedSec.coerceAtLeast(0f)
        val cycleDur = preset.cycleSeconds.coerceAtLeast(1f)
        val completed = (safeElapsed / cycleDur).toInt()
        val pos = safeElapsed % cycleDur

        val inhaleEnd = preset.inhaleSec
        val holdInEnd = inhaleEnd + preset.holdInSec
        val exhaleEnd = holdInEnd + preset.exhaleSec

        return when {
            pos < inhaleEnd -> {
                val p = (pos / preset.inhaleSec.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                // Smooth sine-like ease
                val eased = 0.5f - 0.5f * kotlin.math.cos((p * Math.PI).toFloat())
                BreathingFrame(
                    phase = BreathPhase.INHALE,
                    phaseProgress = p,
                    phaseRemainingSec = (inhaleEnd - pos).coerceAtLeast(0f),
                    expansion = 0.35f + 0.65f * eased,
                    completedCycles = completed,
                    elapsedSec = safeElapsed
                )
            }
            pos < holdInEnd && preset.holdInSec > 0f -> {
                val p = ((pos - inhaleEnd) / preset.holdInSec).coerceIn(0f, 1f)
                BreathingFrame(
                    phase = BreathPhase.HOLD_IN,
                    phaseProgress = p,
                    phaseRemainingSec = (holdInEnd - pos).coerceAtLeast(0f),
                    expansion = 1.0f,
                    completedCycles = completed,
                    elapsedSec = safeElapsed
                )
            }
            pos < exhaleEnd -> {
                val p = ((pos - holdInEnd) / preset.exhaleSec.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                val eased = 0.5f - 0.5f * kotlin.math.cos((p * Math.PI).toFloat())
                BreathingFrame(
                    phase = BreathPhase.EXHALE,
                    phaseProgress = p,
                    phaseRemainingSec = (exhaleEnd - pos).coerceAtLeast(0f),
                    expansion = 1.0f - 0.65f * eased,
                    completedCycles = completed,
                    elapsedSec = safeElapsed
                )
            }
            else -> {
                val p = ((pos - exhaleEnd) / preset.holdOutSec.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                BreathingFrame(
                    phase = BreathPhase.HOLD_OUT,
                    phaseProgress = p,
                    phaseRemainingSec = (cycleDur - pos).coerceAtLeast(0f),
                    expansion = 0.35f,
                    completedCycles = completed,
                    elapsedSec = safeElapsed
                )
            }
        }
    }

    /**
     * Computes instantaneous rolling RMSSD and HR swing (respiratory sinus arrhythmia indicator)
     * from a short window of real RR intervals (ms).
     */
    fun computeLiveHrv(recentRrMs: FloatArray, recentHrSamples: List<Int>): LiveBreathingHrvStats {
        val validRr = recentRrMs.filter { it in 300f..2000f && it.isFinite() }
        val rmssd = if (validRr.size >= 4) {
            var sqSum = 0.0
            for (i in 0 until validRr.size - 1) {
                val d = validRr[i + 1] - validRr[i]
                sqSum += d * d
            }
            sqrt(sqSum / (validRr.size - 1)).toFloat()
        } else {
            0f
        }

        val validHr = recentHrSamples.filter { it in 25..240 }
        val minHr = validHr.minOrNull() ?: 0
        val maxHr = validHr.maxOrNull() ?: 0
        val amp = if (minHr > 0 && maxHr >= minHr) maxHr - minHr else 0

        return LiveBreathingHrvStats(
            rollingRmssdMs = rmssd,
            minHrBpm = minHr,
            maxHrBpm = maxHr,
            hrAmplitudeBpm = amp
        )
    }
}
