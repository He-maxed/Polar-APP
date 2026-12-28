package com.example.dsp

import com.example.model.SignalQualityState
import com.example.model.WaveAnalysisItem
import com.example.model.WaveAnalysisResult
import kotlin.math.abs
import kotlin.math.sqrt

object WaveAnalyzer {

    fun analyze(
        signal: FloatArray,
        peaks: IntArray,
        fs: Float
    ): WaveAnalysisResult {
        val nBeats = peaks.size
        if (nBeats < 3 || signal.isEmpty() || fs <= 0f) {
            return WaveAnalysisResult(
                qrsDurationMs = 0f,
                prIntervalMs = 0f,
                qtIntervalMs = 0f,
                qtcBazettMs = 0f,
                stLevelMicrovolts = 0f,
                st80Microvolts = 0f,
                rAmplitudeMicrovolts = 0f,
                pWaveDurationMs = 0f,
                items = emptyList(),
                averageMorphology = FloatArray(0),
                sampleBeats = emptyList()
            )
        }

        val quality = SignalQualityAnalyzer.analyzeSignal(signal, fs)
        val qrsList = ArrayList<Float>()
        val prList = ArrayList<Float>()
        val qtList = ArrayList<Float>()
        val stList = ArrayList<Float>()
        val st80List = ArrayList<Float>()
        val rAmpList = ArrayList<Float>()
        val pWaveList = ArrayList<Float>()

        val beatSnippets = ArrayList<FloatArray>()
        val halfWin = (0.4f * fs).toInt() // 400ms before and after R-peak

        for (idx in 1 until nBeats - 1) {
            val r = peaks[idx]
            if (r - halfWin < 0 || r + halfWin >= signal.size) continue
            if (quality.stateAtSample(r) != SignalQualityState.GOOD_CONTACT) continue
            if (abs(signal[r]) > 4.5f) continue

            val isoBase = QrsDetector.estimateLocalPrBaseline(signal, r, fs)

            val snippet = FloatArray(halfWin * 2)
            for (k in 0 until halfWin * 2) {
                snippet[k] = signal[r - halfWin + k] - isoBase
            }
            if (beatSnippets.size < 30) {
                beatSnippets.add(snippet)
            }

            // QRS Duration using baseline-subtracted Q-onset to J-point
            val qrsMs = QrsDetector.estimateQrsWidthMs(signal, r, fs)
            if (qrsMs in 40f..220f) {
                qrsList.add(qrsMs)
            }

            // Q wave onset anchor
            val qRangeStart = (r - (0.060f * fs).toInt()).coerceAtLeast(0)
            var qOnsetIdx = r
            var minDistFromBase = Float.MAX_VALUE
            for (k in qRangeStart until r) {
                val dist = abs(signal[k] - isoBase)
                if (dist < minDistFromBase) {
                    minDistFromBase = dist
                    qOnsetIdx = k
                }
            }

            // P wave peak in PR window (R-240ms to R-75ms)
            val pStart = (r - (0.24f * fs).toInt()).coerceAtLeast(0)
            val pEnd = (r - (0.075f * fs).toInt()).coerceAtLeast(pStart + 1)
            var pMaxIdx = pStart
            var pMaxVal = -Float.MAX_VALUE
            for (k in pStart until pEnd) {
                val rel = signal[k] - isoBase
                if (rel > pMaxVal) {
                    pMaxVal = rel
                    pMaxIdx = k
                }
            }

            val pThresh = maxOf(pMaxVal * 0.25f, 0.025f)
            var pOnsetIdx = pMaxIdx
            var pOffsetIdx = pMaxIdx
            while (pOnsetIdx > pStart && (signal[pOnsetIdx] - isoBase) > pThresh) pOnsetIdx--
            while (pOffsetIdx < pEnd && (signal[pOffsetIdx] - isoBase) > pThresh) pOffsetIdx++

            val pDurMs = ((pOffsetIdx - pOnsetIdx).coerceAtLeast(1) / fs) * 1000f
            pWaveList.add(pDurMs.coerceIn(40f, 160f))

            val prMs = ((qOnsetIdx - pOnsetIdx).coerceAtLeast(1) / fs) * 1000f
            prList.add(prMs.coerceIn(80f, 300f))

            // T wave peak in ST-T window (R+140ms to R+400ms)
            val tStart = (r + (0.14f * fs).toInt()).coerceAtMost(signal.size - 1)
            val tEnd = (r + (0.40f * fs).toInt()).coerceAtMost(signal.size - 1)
            var tMaxIdx = tStart
            var tMaxAmp = -Float.MAX_VALUE
            for (k in tStart until tEnd) {
                val amp = abs(signal[k] - isoBase)
                if (amp > tMaxAmp) {
                    tMaxAmp = amp
                    tMaxIdx = k
                }
            }

            // Walk right from T-peak to baseline T-end
            var tEndIdx = tMaxIdx
            val tThresh = maxOf(tMaxAmp * 0.18f, 0.03f)
            val tLim = (tMaxIdx + (0.12f * fs).toInt()).coerceAtMost(signal.size - 1)
            while (tEndIdx < tLim && abs(signal[tEndIdx] - isoBase) > tThresh) tEndIdx++

            val qtMs = ((tEndIdx - qOnsetIdx) / fs) * 1000f
            qtList.add(qtMs.coerceIn(220f, 560f))

            // ST60 and ST80 deviation in microvolts relative to flat PR baseline
            val (st60Mv, st80Mv) = QrsDetector.measureSt60AndSt80Mv(signal, r, fs)
            stList.add(st60Mv * 1000f)
            st80List.add(st80Mv * 1000f)

            // R Amplitude in µV
            rAmpList.add(abs(signal[r] - isoBase) * 1000f)
        }

        if (qrsList.isEmpty()) {
            return WaveAnalysisResult(
                qrsDurationMs = 0f,
                prIntervalMs = 0f,
                qtIntervalMs = 0f,
                qtcBazettMs = 0f,
                stLevelMicrovolts = 0f,
                st80Microvolts = 0f,
                rAmplitudeMicrovolts = 0f,
                pWaveDurationMs = 0f,
                items = emptyList(),
                averageMorphology = FloatArray(0),
                sampleBeats = emptyList()
            )
        }

        val meanQrs = medianOf(qrsList)
        val meanPr = medianOf(prList)
        val meanQt = medianOf(qtList)
        val meanSt = medianOf(stList)
        val meanSt80 = medianOf(st80List)
        val meanR = medianOf(rAmpList)
        val meanP = medianOf(pWaveList)

        val avgRrSec = if (peaks.size > 1) ((peaks.last() - peaks.first()) / fs) / (peaks.size - 1) else 0f
        val qtcBazett = if (avgRrSec > 0f) meanQt / sqrt(avgRrSec.coerceAtLeast(0.35f)) else 0f

        val qrsInNormal = ((qrsList.count { it < 120f } * 100f) / qrsList.size).toInt()
        val prInNormal = ((prList.count { it in 120f..220f } * 100f) / prList.size).toInt()
        val qtInNormal = ((qtList.count { it < 450f } * 100f) / qtList.size).toInt()
        val stInNormal = ((stList.count { abs(it) <= 100f } * 100f) / stList.size).toInt()
        val st80InNormal = ((st80List.count { abs(it) <= 100f } * 100f) / st80List.size).toInt()
        val rInNormal = ((rAmpList.count { it < 2000f } * 100f) / rAmpList.size).toInt()
        val pInNormal = ((pWaveList.count { it < 120f } * 100f) / pWaveList.size).toInt()

        val items = listOf(
            WaveAnalysisItem(
                name = "QRS(ms)",
                normalRange = "<120ms",
                meanValue = "${meanQrs.toInt()}",
                percentInNormal = qrsInNormal,
                isWarning = meanQrs >= 120f || qrsInNormal < 80,
                description = "Ventricular depolarization duration. Prolonged QRS (>=120ms) reflects bundle branch block, ventricular pacing, or ventricular ectopic origin."
            ),
            WaveAnalysisItem(
                name = "PR int.(ms)",
                normalRange = "[120-220]ms",
                meanValue = "${meanPr.toInt()}",
                percentInNormal = prInNormal,
                isWarning = meanPr < 110f || meanPr > 220f,
                description = "Atrioventricular conduction time from atrial depolarization onset to ventricular depolarization onset."
            ),
            WaveAnalysisItem(
                name = "QT int.(ms)",
                normalRange = "<450ms",
                meanValue = "${meanQt.toInt()}",
                percentInNormal = qtInNormal,
                isWarning = meanQt >= 450f,
                description = "Total ventricular electrical systole (depolarization and repolarization). Prolonged QT risks Torsades de Pointes."
            ),
            WaveAnalysisItem(
                name = "ST (µV)",
                normalRange = "± 0.1mV",
                meanValue = "${meanSt.toInt()}",
                percentInNormal = stInNormal,
                isWarning = abs(meanSt) > 100f,
                description = "ST segment deviation measured at J-point + 60ms relative to PR isoelectric baseline."
            ),
            WaveAnalysisItem(
                name = "ST80 (µV)",
                normalRange = "± 0.1mV",
                meanValue = "${meanSt80.toInt()}",
                percentInNormal = st80InNormal,
                isWarning = abs(meanSt80) > 100f,
                description = "ST level measured strictly at J-point + 80ms relative to PR isoelectric baseline for ischemic evaluation."
            ),
            WaveAnalysisItem(
                name = "R ampl(µV)",
                normalRange = "<2mV",
                meanValue = "${meanR.toInt()}",
                percentInNormal = rInNormal,
                isWarning = meanR >= 2000f,
                description = "Peak voltage of the primary ventricular depolarization vector."
            ),
            WaveAnalysisItem(
                name = "P wave(ms)",
                normalRange = "<120ms",
                meanValue = "${meanP.toInt()}",
                percentInNormal = pInNormal,
                isWarning = meanP >= 120f,
                description = "Atrial depolarization duration."
            )
        )

        val winLen = halfWin * 2
        val avgMorph = FloatArray(winLen)
        if (beatSnippets.isNotEmpty()) {
            for (i in 0 until winLen) {
                var s = 0f
                for (b in beatSnippets) {
                    s += b[i]
                }
                avgMorph[i] = s / beatSnippets.size
            }
        }

        return WaveAnalysisResult(
            qrsDurationMs = meanQrs,
            prIntervalMs = meanPr,
            qtIntervalMs = meanQt,
            qtcBazettMs = qtcBazett,
            stLevelMicrovolts = meanSt,
            st80Microvolts = meanSt80,
            rAmplitudeMicrovolts = meanR,
            pWaveDurationMs = meanP,
            items = items,
            averageMorphology = avgMorph,
            sampleBeats = beatSnippets
        )
    }

    private fun medianOf(vals: List<Float>): Float {
        if (vals.isEmpty()) return 0f
        val sorted = vals.sorted()
        return sorted[sorted.size / 2]
    }
}
