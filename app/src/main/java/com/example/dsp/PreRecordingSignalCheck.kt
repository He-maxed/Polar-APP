package com.example.dsp

import com.example.model.SignalQualityState

enum class PreCheckVerdict(val label: String) {
    READY("Strap is good"),
    CAUTION("Adjust strap slightly"),
    POOR("Moisten the electrodes"),
    NO_SIGNAL("Waiting for Polar H10")
}

data class PreRecordingCheckResult(
    val verdict: PreCheckVerdict,
    val headline: String,
    val guidance: String,
    val cleanPercent: Float,
    val noisePercent: Int,
    val heartRateBpm: Int,
    val bleContactDetected: Boolean?,
    val isConnected: Boolean,
    val canStartCleanly: Boolean
)

/**
 * Evaluates a short live ECG window before starting a Holter recording so users can fix
 * dry electrodes, loose straps, or motion artifact before committing hours to a recording.
 */
object PreRecordingSignalCheck {

    fun evaluate(
        recentSamplesMv: FloatArray,
        sampleRateHz: Float,
        isConnected: Boolean,
        bleContactDetected: Boolean?,
        heartRateBpm: Int
    ): PreRecordingCheckResult {
        if (!isConnected) {
            return PreRecordingCheckResult(
                verdict = PreCheckVerdict.NO_SIGNAL,
                headline = "Polar H10 not connected",
                guidance = "Connect your chest strap first to verify electrode contact, or start anyway if you plan to connect shortly.",
                cleanPercent = 0f,
                noisePercent = 100,
                heartRateBpm = 0,
                bleContactDetected = bleContactDetected,
                isConnected = false,
                canStartCleanly = false
            )
        }

        if (bleContactDetected == false) {
            return PreRecordingCheckResult(
                verdict = PreCheckVerdict.POOR,
                headline = "Moisten the electrodes",
                guidance = "The H10 reports poor skin contact. Wet both rubber electrodes with water, tighten the strap snugly below your chest, and wait 5 seconds.",
                cleanPercent = 0f,
                noisePercent = 100,
                heartRateBpm = heartRateBpm,
                bleContactDetected = false,
                isConnected = true,
                canStartCleanly = false
            )
        }

        val status = SignalQualityAnalyzer.assessLiveWindow(
            recentSamplesMv = recentSamplesMv,
            fs = sampleRateHz,
            bleContactDetected = bleContactDetected,
            isConnected = true
        )

        if (recentSamplesMv.size < (sampleRateHz * 1.0f).toInt().coerceAtLeast(65)) {
            return PreRecordingCheckResult(
                verdict = PreCheckVerdict.CAUTION,
                headline = "Checking ECG trace...",
                guidance = "Hold still for a few seconds while we sample the waveform and check baseline stability.",
                cleanPercent = status.cleanSignalPercent,
                noisePercent = status.noiseLevelPercent,
                heartRateBpm = heartRateBpm,
                bleContactDetected = bleContactDetected,
                isConnected = true,
                canStartCleanly = false
            )
        }

        val minVal = recentSamplesMv.minOrNull() ?: 0f
        val maxVal = recentSamplesMv.maxOrNull() ?: 0f
        val peakToPeak = maxVal - minVal
        val isFlatline = peakToPeak < 0.06f

        return when {
            isFlatline || status.state == SignalQualityState.POOR_SKIN_CONTACT -> PreRecordingCheckResult(
                verdict = PreCheckVerdict.POOR,
                headline = "Moisten the electrodes",
                guidance = if (isFlatline) {
                    "Signal is nearly flat. Moisten the electrodes, press the pod flat against your sternum, and verify the strap isn't twisted."
                } else {
                    "High electrode impedance or static detected. Wet the contact pads and adjust strap tension."
                },
                cleanPercent = status.cleanSignalPercent,
                noisePercent = status.noiseLevelPercent,
                heartRateBpm = heartRateBpm,
                bleContactDetected = bleContactDetected,
                isConnected = true,
                canStartCleanly = false
            )

            status.state == SignalQualityState.MOTION_ARTIFACT || status.noiseLevelPercent >= 50 -> PreRecordingCheckResult(
                verdict = PreCheckVerdict.CAUTION,
                headline = "Noisy signal — hold still",
                guidance = "Motion or muscle noise detected. Stand or sit quietly for 5 seconds; if noise persists, slightly tighten the strap.",
                cleanPercent = status.cleanSignalPercent,
                noisePercent = status.noiseLevelPercent,
                heartRateBpm = heartRateBpm,
                bleContactDetected = bleContactDetected,
                isConnected = true,
                canStartCleanly = false
            )

            status.cleanSignalPercent >= 75f -> PreRecordingCheckResult(
                verdict = PreCheckVerdict.READY,
                headline = "Strap is good — ready to record",
                guidance = "Clean P-QRS-T baseline and solid electrode contact detected. You're good to start your recording.",
                cleanPercent = status.cleanSignalPercent,
                noisePercent = status.noiseLevelPercent,
                heartRateBpm = heartRateBpm,
                bleContactDetected = bleContactDetected,
                isConnected = true,
                canStartCleanly = true
            )

            else -> PreRecordingCheckResult(
                verdict = PreCheckVerdict.CAUTION,
                headline = "Adjust strap slightly",
                guidance = "Signal is usable but could be cleaner. Re-center the H10 sensor and lightly moisten the pads for best results.",
                cleanPercent = status.cleanSignalPercent,
                noisePercent = status.noiseLevelPercent,
                heartRateBpm = heartRateBpm,
                bleContactDetected = bleContactDetected,
                isConnected = true,
                canStartCleanly = true
            )
        }
    }
}
