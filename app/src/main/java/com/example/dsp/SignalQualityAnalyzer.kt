package com.example.dsp

import com.example.model.SignalQualityEvent
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Evaluates chest strap electrode skin contact & ECG signal integrity at 130 Hz.
 * Combines Polar H10 BLE hardware Sensor Contact telemetry with DSP waveform checks:
 * - POOR_SKIN_CONTACT (Lead-Off): dead flatline, open-electrode rail clipping, or sustained 50/60 Hz pickup
 * - MOTION_ARTIFACT: strap slip transients, rapid baseline steps, or heavy EMG tremor bursts
 * - GOOD_CONTACT: clean physiological P-QRS-T morphology suitable for beat & ST analysis
 */
object SignalQualityAnalyzer {

    data class AnalysisResult(
        val status: SignalQualityStatus,
        val windowStates: Array<SignalQualityState>,
        val windowSizeSamples: Int,
        val events: List<SignalQualityEvent>
    ) {
        fun stateAtSample(sampleIdx: Int): SignalQualityState {
            if (windowStates.isEmpty() || windowSizeSamples <= 0) return SignalQualityState.GOOD_CONTACT
            val wIdx = (sampleIdx / windowSizeSamples).coerceIn(0, windowStates.size - 1)
            return windowStates[wIdx]
        }

        fun isSampleClean(sampleIdx: Int): Boolean =
            stateAtSample(sampleIdx) == SignalQualityState.GOOD_CONTACT

        fun hasLeadOffBetween(startSample: Int, endSample: Int): Boolean {
            if (windowStates.isEmpty() || windowSizeSamples <= 0) return false
            val wStart = (startSample / windowSizeSamples).coerceIn(0, windowStates.size - 1)
            val wEnd = (endSample / windowSizeSamples).coerceIn(wStart, windowStates.size - 1)
            for (w in wStart..wEnd) {
                if (windowStates[w] == SignalQualityState.POOR_SKIN_CONTACT ||
                    windowStates[w] == SignalQualityState.MOTION_ARTIFACT
                ) {
                    return true
                }
            }
            return false
        }
    }

    /**
     * Quick real-time assessment over the latest ~2 seconds of Live ECG stream.
     */
    fun assessLiveWindow(
        recentSamplesMv: FloatArray,
        fs: Float,
        bleContactDetected: Boolean?,
        isConnected: Boolean
    ): SignalQualityStatus {
        if (!isConnected && recentSamplesMv.isEmpty()) {
            return SignalQualityStatus(
                state = SignalQualityState.UNKNOWN,
                cleanSignalPercent = 0f,
                bleContactDetected = bleContactDetected
            )
        }
        if (bleContactDetected == false) {
            return SignalQualityStatus(
                state = SignalQualityState.POOR_SKIN_CONTACT,
                cleanSignalPercent = 0f,
                leadOffEpisodes = 1,
                bleContactDetected = false,
                noiseLevelPercent = 100
            )
        }
        val windowSamples = (2.0f * fs).toInt().coerceAtLeast(65)
        if (recentSamplesMv.size < (0.5f * fs).toInt()) {
            return SignalQualityStatus(
                state = if (bleContactDetected == true) SignalQualityState.GOOD_CONTACT else SignalQualityState.UNKNOWN,
                bleContactDetected = bleContactDetected
            )
        }
        val sliceStart = (recentSamplesMv.size - windowSamples).coerceAtLeast(0)
        val slice = recentSamplesMv.copyOfRange(sliceStart, recentSamplesMv.size)
        val res = analyzeSignal(slice, fs, startTimestampMs = 0L, bleContactDetected = bleContactDetected)
        return res.status
    }

    /**
     * Segments full ECG recording into 1.0-second windows and labels each window as
     * GOOD_CONTACT, MOTION_ARTIFACT, or POOR_SKIN_CONTACT.
     */
    fun analyzeSignal(
        signal: FloatArray,
        fs: Float,
        startTimestampMs: Long = 0L,
        bleContactDetected: Boolean? = null,
        sampleTimestampsMs: LongArray? = null
    ): AnalysisResult {
        val n = signal.size
        val winLen = fs.toInt().coerceAtLeast(32) // 1.0s windows
        if (n < winLen / 2 || fs <= 0f) {
            return AnalysisResult(
                status = SignalQualityStatus(
                    state = if (bleContactDetected == false) SignalQualityState.POOR_SKIN_CONTACT else SignalQualityState.UNKNOWN,
                    bleContactDetected = bleContactDetected
                ),
                windowStates = emptyArray(),
                windowSizeSamples = winLen,
                events = emptyList()
            )
        }

        val numWindows = ((n + winLen - 1) / winLen).coerceAtLeast(1)
        val p2pPerWin = FloatArray(numWindows)
        val maxAbsPerWin = FloatArray(numWindows)
        val noiseRmsPerWin = FloatArray(numWindows)
        val maxStepPerWin = FloatArray(numWindows)

        for (w in 0 until numWindows) {
            val s = w * winLen
            val e = (s + winLen).coerceAtMost(n)
            var mn = Float.MAX_VALUE
            var mx = -Float.MAX_VALUE
            var maxAbs = 0f
            var maxStep = 0f
            val firstDiffs = ArrayList<Float>((e - s).coerceAtLeast(1))
            for (i in s until e) {
                val v = if (signal[i].isFinite()) signal[i] else 0f
                if (v < mn) mn = v
                if (v > mx) mx = v
                val av = abs(v)
                if (av > maxAbs) maxAbs = av
                if (i > s) {
                    val d = abs(v - (if (signal[i - 1].isFinite()) signal[i - 1] else 0f))
                    firstDiffs.add(d)
                    if (d > maxStep) maxStep = d
                }
            }
            p2pPerWin[w] = (mx - mn).coerceAtLeast(0f)
            maxAbsPerWin[w] = maxAbs
            maxStepPerWin[w] = maxStep

            // Quiet-segment high-frequency noise: bottom 70% of sample-to-sample steps (excludes QRS slope)
            if (firstDiffs.isNotEmpty()) {
                firstDiffs.sort()
                val quietCount = ((firstDiffs.size * 7) / 10).coerceAtLeast(1)
                var sq = 0f
                for (k in 0 until quietCount) {
                    sq += firstDiffs[k] * firstDiffs[k]
                }
                noiseRmsPerWin[w] = sqrt(sq / quietCount.toFloat())
            }
        }

        // Typical QRS peak-to-peak across non-dead windows for adaptive strap-slip spike gating
        val nonZeroP2p = p2pPerWin.filter { it >= 0.12f && it <= 5.5f }.sorted()
        val medianP2p = if (nonZeroP2p.isNotEmpty()) nonZeroP2p[nonZeroP2p.size / 2] else 1.2f

        val windowStates = Array(numWindows) { SignalQualityState.GOOD_CONTACT }
        for (w in 0 until numWindows) {
            val p2p = p2pPerWin[w]
            val maxAbs = maxAbsPerWin[w]
            val quietNoise = noiseRmsPerWin[w]
            val maxStep = maxStepPerWin[w]

            // 1. Lead-off / poor skin contact:
            //    - Saturated rail / open lead (> 5.0 mV)
            //    - Severe continuous 50/60 Hz or triboelectric static (quietNoise > 0.14 mV/sample)
            //    - Dead flatline only if sustained >= 2 consecutive 1s windows (avoids mislabeling normal TP pause)
            val isSaturated = maxAbs > 5.0f || p2p > 7.0f
            val isOpenPickup = quietNoise > 0.14f
            val isDeadFlat = p2p < 0.045f

            // 2. Motion / strap-slip artifact:
            //    - Sudden amplitude excursion (> 2.4x typical QRS peak-to-peak AND > 2.2 mV)
            //    - Moderate-high EMG baseline tremor outside QRS (quietNoise > 0.055 mV/sample)
            //    - Unphysiological strap-pop vertical jump (maxStep > 1.6 mV in a single 7.7ms sample)
            val isStrapSlipSpike = (p2p > maxOf(2.4f * medianP2p, 2.8f) && maxAbs > 2.2f) || maxStep > 1.6f
            val isEmgTremor = quietNoise > 0.055f

            windowStates[w] = when {
                isSaturated || isOpenPickup -> SignalQualityState.POOR_SKIN_CONTACT
                isDeadFlat -> SignalQualityState.POOR_SKIN_CONTACT // refined below for brief TP pause vs sustained lead-off
                isStrapSlipSpike || isEmgTremor -> SignalQualityState.MOTION_ARTIFACT
                else -> SignalQualityState.GOOD_CONTACT
            }
        }

        // Refine isolated 1-second or 2-second flat windows:
        // Only classify flatline as POOR_SKIN_CONTACT when >= 3 consecutive windows are flat OR adjacent to artifact/BLE contact loss.
        // A clean 2.5-3.5s flatline bounded by calm clean QRS can be a real Sinus Pause rather than lead-off.
        if (bleContactDetected != false) {
            var w = 0
            while (w < numWindows) {
                if (p2pPerWin[w] < 0.045f && maxAbsPerWin[w] <= 5.0f && noiseRmsPerWin[w] <= 0.14f) {
                    var endW = w
                    while (endW + 1 < numWindows && p2pPerWin[endW + 1] < 0.045f && maxAbsPerWin[endW + 1] <= 5.0f) {
                        endW++
                    }
                    val runLen = endW - w + 1
                    val boundedByArtifact = (w > 0 && windowStates[w - 1] != SignalQualityState.GOOD_CONTACT) ||
                        (endW + 1 < numWindows && windowStates[endW + 1] != SignalQualityState.GOOD_CONTACT)
                    if (runLen <= 3 && !boundedByArtifact && nonZeroP2p.isNotEmpty()) {
                        for (k in w..endW) {
                            windowStates[k] = SignalQualityState.GOOD_CONTACT
                        }
                    }
                    w = endW + 1
                } else {
                    w++
                }
            }
        }

        // Group contiguous non-clean episodes for reporting
        val events = ArrayList<SignalQualityEvent>()
        var leadOffEpisodes = 0
        var artifactEpisodes = 0
        var idx = 0
        while (idx < numWindows) {
            val st = windowStates[idx]
            if (st != SignalQualityState.GOOD_CONTACT) {
                var endIdx = idx
                while (endIdx + 1 < numWindows && windowStates[endIdx + 1] == st) {
                    endIdx++
                }
                val durSec = (endIdx - idx + 1).toFloat()
                if (st == SignalQualityState.POOR_SKIN_CONTACT) leadOffEpisodes++ else artifactEpisodes++
                val sSample = (idx * winLen).coerceIn(0, (n - 1).coerceAtLeast(0))
                val eSample = (((endIdx + 1) * winLen) - 1).coerceIn(sSample, (n - 1).coerceAtLeast(0))
                val hasTs = sampleTimestampsMs != null && sampleTimestampsMs.size == n
                val sMs = if (hasTs) sampleTimestampsMs!![sSample] else startTimestampMs + (idx * 1000L)
                val eMs = if (hasTs) sampleTimestampsMs!![eSample] else startTimestampMs + ((endIdx + 1) * 1000L)
                val realDurSec = if (hasTs && eMs > sMs) ((eMs - sMs) / 1000f).coerceAtLeast(1f) else durSec
                events.add(
                    SignalQualityEvent(
                        state = st,
                        startTimestampMs = sMs,
                        endTimestampMs = eMs,
                        durationSeconds = realDurSec,
                        details = if (st == SignalQualityState.POOR_SKIN_CONTACT) {
                            String.format(Locale.US, "Chest strap lost skin contact / dry electrode impedance (%.0fs)", durSec)
                        } else {
                            String.format(Locale.US, "Motion / strap-slip or EMG artifact excluded from arrhythmia counts (%.0fs)", durSec)
                        }
                    )
                )
                idx = endIdx + 1
            } else {
                idx++
            }
        }

        val cleanCount = windowStates.count { it == SignalQualityState.GOOD_CONTACT }
        val cleanPct = (cleanCount * 100f) / numWindows.toFloat()
        val latestState = when {
            bleContactDetected == false -> SignalQualityState.POOR_SKIN_CONTACT
            else -> windowStates.last()
        }
        val latestNoise = noiseRmsPerWin.lastOrNull() ?: 0f
        val noiseScore = when (latestState) {
            SignalQualityState.POOR_SKIN_CONTACT -> 100
            SignalQualityState.MOTION_ARTIFACT -> ((latestNoise / 0.14f) * 100f).toInt().coerceIn(55, 99)
            else -> ((latestNoise / 0.055f) * 45f).toInt().coerceIn(0, 45)
        }

        return AnalysisResult(
            status = SignalQualityStatus(
                state = latestState,
                cleanSignalPercent = cleanPct,
                leadOffEpisodes = leadOffEpisodes,
                artifactEpisodes = artifactEpisodes,
                bleContactDetected = bleContactDetected,
                noiseLevelPercent = noiseScore
            ),
            windowStates = windowStates,
            windowSizeSamples = winLen,
            events = events
        )
    }
}
