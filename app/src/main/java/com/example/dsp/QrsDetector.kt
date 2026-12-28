package com.example.dsp

import kotlin.math.abs

object QrsDetector {

    /**
     * Adaptive R-peak detector with artifact-spike threshold clamping.
     * Recomputes dynamic detection threshold in 8-second sliding blocks while capping
     * block ceilings so a motion artifact burst never blinds subsequent normal QRS beats.
     */
    fun detectRPeaks(signal: FloatArray, fs: Float): IntArray {
        val n = signal.size
        if (n < (fs * 1.0f).toInt() || fs <= 0f) return IntArray(0)

        val energy = EcgFilter.computeQrsEnergy(signal, fs)
        // Use 2-second blocks so a brief strap-slip artifact spike never dominates medianBlockMax
        val blockLen = (2.0f * fs).toInt().coerceAtLeast(1)
        val numBlocks = ((n + blockLen - 1) / blockLen).coerceAtLeast(1)
        val blockMax = FloatArray(numBlocks)

        for (b in 0 until numBlocks) {
            val s = b * blockLen
            val e = (s + blockLen).coerceAtMost(n)
            var mx = 0f
            for (i in s until e) {
                if (energy[i] > mx) mx = energy[i]
            }
            blockMax[b] = mx
        }

        val sortedPositiveMax = blockMax.filter { it > 1e-6f }.sorted()
        val medianBlockMax = if (sortedPositiveMax.isNotEmpty()) {
            // 40th percentile safely ignores outlier artifact spikes even in short recordings
            sortedPositiveMax[((sortedPositiveMax.size * 2) / 5).coerceIn(0, sortedPositiveMax.size - 1)]
        } else {
            0f
        }
        val ceilingBlockMax = if (medianBlockMax > 0f) 1.65f * medianBlockMax else Float.MAX_VALUE
        val floorThresh = 0.14f * medianBlockMax

        // 200ms refractory period supports SVT runs up to 300 BPM and early premature PVCs/PACs
        val refractorySamples = (0.20f * fs).toInt().coerceAtLeast(1)
        val lookBack = (0.125f * fs).toInt().coerceAtLeast(2)
        val lookFwd = (0.045f * fs).toInt().coerceAtLeast(2)
        val peaks = ArrayList<Int>()
        var lastPeak = -refractorySamples
        var prevBlockMax = medianBlockMax.coerceAtMost(ceilingBlockMax)

        for (b in 0 until numBlocks) {
            val s = b * blockLen
            val e = (s + blockLen).coerceAtMost(n)
            val maxAllowedThresh = if (medianBlockMax > 0f) 0.52f * medianBlockMax else Float.MAX_VALUE
            val localThresh = (0.28f * prevBlockMax)
                .coerceAtLeast(floorThresh)
                .coerceAtMost(maxAllowedThresh)

            val startI = s.coerceAtLeast(1)
            val endI = (e - 1).coerceAtMost(n - 2)

            for (i in startI..endI) {
                if (energy[i] > localThresh && energy[i] >= energy[i - 1] && energy[i] > energy[i + 1]) {
                    // Snap back across causal integration delay window [-125ms .. +45ms] to exact R-peak
                    val minK = (i - lookBack).coerceAtLeast(0)
                    val maxK = (i + lookFwd).coerceAtMost(n - 1)
                    var approxMid = minK
                    var maxLocalDiff = -1f
                    for (k in (minK + 1)..maxK) {
                        val df = abs(signal[k] - signal[k - 1])
                        if (df > maxLocalDiff) {
                            maxLocalDiff = df
                            approxMid = k
                        }
                    }
                    val localBase = estimateLocalPrBaseline(signal, approxMid, fs)
                    val refineLo = (approxMid - (0.045f * fs).toInt()).coerceAtLeast(0)
                    val refineHi = (approxMid + (0.045f * fs).toInt()).coerceAtMost(n - 1)
                    var best = approxMid
                    var bestAbsV = abs(signal[approxMid] - localBase)
                    for (k in refineLo..refineHi) {
                        val v = abs(signal[k] - localBase)
                        if (v > bestAbsV) {
                            bestAbsV = v
                            best = k
                        }
                    }
                    if (best - lastPeak >= refractorySamples && bestAbsV > 0.05f) {
                        peaks.add(best)
                        lastPeak = best
                    }
                }
            }
            if (blockMax[b] > 0f && blockMax[b] <= 2.2f * medianBlockMax) {
                prevBlockMax = blockMax[b].coerceAtMost(ceilingBlockMax)
            }
        }

        return peaks.toIntArray()
    }

    /**
     * Estimates local flat PR isoelectric baseline prior to the QRS complex.
     * Avoids the P-wave crest (~100-180ms before R) by sampling the flat PQ/PR valley [R-72ms .. R-38ms].
     */
    fun estimateLocalPrBaseline(signal: FloatArray, peakIdx: Int, fs: Float): Float {
        val n = signal.size
        if (n == 0 || peakIdx !in 0 until n) return 0f

        val startIdx = (peakIdx - (0.072f * fs).toInt()).coerceAtLeast(0)
        val endIdx = (peakIdx - (0.038f * fs).toInt()).coerceAtLeast(startIdx)
        if (endIdx <= startIdx) return 0f

        // Find quietest 3-sample window (minimum local derivative) inside PR segment to avoid P-wave slope
        var bestIdx = (startIdx + endIdx) / 2
        var minSlope = Float.MAX_VALUE
        for (k in (startIdx + 1) until endIdx) {
            val slope = abs(signal[k + 1] - signal[k - 1])
            if (slope < minSlope) {
                minSlope = slope
                bestIdx = k
            }
        }
        val lo = (bestIdx - 1).coerceAtLeast(0)
        val hi = (bestIdx + 1).coerceAtMost(n - 1)
        var sum = 0f
        var cnt = 0
        for (k in lo..hi) {
            val v = signal[k]
            if (v.isFinite()) {
                sum += v
                cnt++
            }
        }
        return if (cnt > 0) sum / cnt else 0f
    }

    /**
     * Estimates true QRS duration (ms) from Q-onset to J-point relative to the beat's local PR baseline.
     * Prevents mild baseline wander or respiration offsets from falsely inflating narrow 75ms sinus QRS into >120ms.
     */
    fun estimateQrsWidthMs(signal: FloatArray, peakIdx: Int, fs: Float): Float {
        val n = signal.size
        if (peakIdx !in 0 until n || fs <= 0f) return 0f

        val isoBase = estimateLocalPrBaseline(signal, peakIdx, fs)
        val peakRel = signal[peakIdx] - isoBase
        val peakAmp = abs(peakRel)
        if (peakAmp < 0.06f) return 0f

        // Max half-search bounded to 95ms each side (total max 190ms)
        val leftMax = (0.085f * fs).toInt().coerceAtLeast(2)
        val rightMax = (0.095f * fs).toInt().coerceAtLeast(2)
        val lo = (peakIdx - leftMax).coerceAtLeast(0)
        val hi = (peakIdx + rightMax).coerceAtMost(n - 1)

        // Compute maximum QRS slope around the peak so J-point inflection is detected accurately
        var maxQrsSlope = 0f
        val slopeStart = (peakIdx - (0.045f * fs).toInt()).coerceAtLeast(1)
        val slopeEnd = (peakIdx + (0.060f * fs).toInt()).coerceAtMost(n - 1)
        for (k in slopeStart..slopeEnd) {
            val d = abs(signal[k] - signal[k - 1])
            if (d > maxQrsSlope) maxQrsSlope = d
        }

        val ampThresh = maxOf(peakAmp * 0.14f, 0.05f)
        val flatSlopeThresh = maxOf(maxQrsSlope * 0.14f, 0.015f)

        // Walk left from R-peak to Q-onset (crossing baseline after main R/Q deflection)
        var left = (peakIdx - 1).coerceAtLeast(lo)
        var seenOppositeQ = false
        while (left > lo) {
            val rel = abs(signal[left] - isoBase)
            val sameSign = (signal[left] - isoBase) * peakRel >= 0f
            if (!sameSign && rel > peakAmp * 0.10f) {
                seenOppositeQ = true
            }
            val localSlope = abs(signal[left] - signal[(left - 1).coerceAtLeast(0)])
            if (rel <= ampThresh && (left <= peakIdx - (0.018f * fs).toInt()) &&
                (seenOppositeQ || localSlope <= flatSlopeThresh || sameSign)
            ) {
                break
            }
            left--
        }

        // Locate J-point (right of R-peak, past any S-nadir where signal settles back to baseline/flat ST slope)
        val minRight = (peakIdx + (0.020f * fs).toInt()).coerceAtMost(hi)
        var sNadirIdx = peakIdx
        var sNadirAmp = 0f
        val sWindowEnd = (peakIdx + (0.068f * fs).toInt()).coerceAtMost(hi)
        for (k in (peakIdx + 1)..sWindowEnd) {
            val rel = signal[k] - isoBase
            if (rel * peakRel < 0f && abs(rel) > sNadirAmp) {
                sNadirAmp = abs(rel)
                sNadirIdx = k
            }
        }

        var right = maxOf(minRight, sNadirIdx)
        while (right < hi) {
            val rel = abs(signal[right] - isoBase)
            val s1 = if (right + 1 < n) abs(signal[right + 1] - signal[right]) else 0f
            val s2 = if (right + 2 < n) abs(signal[right + 2] - signal[right + 1]) else s1
            // Settled back close to baseline OR flat J-point plateau (handles real ST shifts too)
            if (rel <= ampThresh && s1 <= flatSlopeThresh * 1.4f) {
                break
            }
            if (right >= sNadirIdx + (0.015f * fs).toInt() && s1 <= flatSlopeThresh && s2 <= flatSlopeThresh) {
                break
            }
            right++
        }

        return (((right - left).coerceAtLeast(1)) / fs) * 1000f
    }

    /**
     * Locates the J-point index after R-peak where ventricular depolarization ends.
     */
    fun findJPointIndex(signal: FloatArray, peakIdx: Int, fs: Float): Int {
        val n = signal.size
        if (peakIdx !in 0 until n || fs <= 0f) return peakIdx
        val isoBase = estimateLocalPrBaseline(signal, peakIdx, fs)
        val peakRel = signal[peakIdx] - isoBase
        val peakAmp = abs(peakRel)

        val loSearch = (peakIdx + (0.022f * fs).toInt()).coerceAtMost(n - 1)
        val hiSearch = (peakIdx + (0.085f * fs).toInt()).coerceAtMost(n - 1)
        if (hiSearch <= loSearch) return hiSearch

        var sNadirIdx = peakIdx
        var sNadirAmp = 0f
        for (k in (peakIdx + 1)..(peakIdx + (0.065f * fs).toInt()).coerceAtMost(hiSearch)) {
            val rel = signal[k] - isoBase
            if (rel * peakRel < 0f && abs(rel) > sNadirAmp) {
                sNadirAmp = abs(rel)
                sNadirIdx = k
            }
        }

        var maxSlope = 0f
        for (k in (peakIdx + 1)..hiSearch) {
            val d = abs(signal[k] - signal[k - 1])
            if (d > maxSlope) maxSlope = d
        }
        val flatSlope = maxOf(maxSlope * 0.14f, 0.015f)
        val ampThresh = maxOf(peakAmp * 0.12f, 0.045f)

        var jIdx = maxOf(loSearch, sNadirIdx)
        while (jIdx < hiSearch) {
            val rel = abs(signal[jIdx] - isoBase)
            val s1 = if (jIdx + 1 < n) abs(signal[jIdx + 1] - signal[jIdx]) else 0f
            val s2 = if (jIdx + 2 < n) abs(signal[jIdx + 2] - signal[jIdx + 1]) else s1
            if (rel <= ampThresh && s1 <= flatSlope * 1.4f) return jIdx
            if (jIdx >= sNadirIdx + (0.015f * fs).toInt() && s1 <= flatSlope && s2 <= flatSlope) return jIdx
            jIdx++
        }
        return jIdx
    }

    /**
     * Measures ST segment deviation (in millivolts) at J+60ms and J+80ms relative to flat PR baseline.
     */
    fun measureSt60AndSt80Mv(signal: FloatArray, peakIdx: Int, fs: Float): Pair<Float, Float> {
        val n = signal.size
        if (peakIdx !in 0 until n || fs <= 0f) return Pair(0f, 0f)

        val baseline = estimateLocalPrBaseline(signal, peakIdx, fs)
        val jIdx = findJPointIndex(signal, peakIdx, fs)
        val st60Idx = (jIdx + (0.060f * fs).toInt()).coerceIn(0, n - 1)
        val st80Idx = (jIdx + (0.080f * fs).toInt()).coerceIn(0, n - 1)
        val halfWin = (0.012f * fs).toInt().coerceAtLeast(1)

        fun medianAround(center: Int): Float {
            val vals = ArrayList<Float>(halfWin * 2 + 1)
            for (k in (center - halfWin).coerceAtLeast(0)..(center + halfWin).coerceAtMost(n - 1)) {
                val v = signal[k]
                if (v.isFinite()) vals.add(v)
            }
            if (vals.isEmpty()) return 0f
            vals.sort()
            return vals[vals.size / 2]
        }

        val st60Mv = medianAround(st60Idx) - baseline
        val st80Mv = medianAround(st80Idx) - baseline
        return Pair(st60Mv, st80Mv)
    }

    /**
     * Measures ST segment deviation (in millivolts) at J + 60ms relative to PR isoelectric baseline.
     */
    fun measureStSegmentMv(signal: FloatArray, peakIdx: Int, fs: Float): Float {
        return measureSt60AndSt80Mv(signal, peakIdx, fs).first
    }
}
