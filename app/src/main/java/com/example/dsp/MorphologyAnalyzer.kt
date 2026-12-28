package com.example.dsp

import com.example.model.BeatType
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Single-lead ELR / Holter morphological clustering and fiducial feature extractor.
 *
 * Implements multi-beat dominant morphology clustering (supporting chronic baseline bundle-branch
 * blocks without mislabeling regular conducted beats as PVCs), lag-compensated QRS correlation +
 * normalized L2 residual energy (NRMSE), signed QRS area analysis, secondary ST-T discordance,
 * atrial P-wave correlation, and preceding T-wave P-on-T distortion detection.
 */
object MorphologyAnalyzer {

    data class DominantTemplateBank(
        val qrsTemplate: FloatArray,
        val qrsHalfWin: Int,
        val qrsNorm: Float,
        val qrsPeakSigned: Float,
        val qrsSignedArea: Float,
        val dominantQrsWidthMs: Float,
        val dominantClusterSize: Int,
        val dominantFraction: Float,
        val pTemplate: FloatArray?,
        val pStartOffset: Int,
        val pPeakAmp: Float,
        val sinusHasClearPWave: Boolean,
        val tTemplate: FloatArray?,
        val tStartOffset: Int,
        val tSignedArea: Float,
        val sinusStTConcordant: Boolean
    )

    data class BeatMorphFeatures(
        val qrsCorr: Float,
        val qrsNrmse: Float,
        val qrsAreaRatio: Float,
        val samePolarity: Boolean,
        val stTDiscordant: Boolean,
        val pWavePresent: Boolean,
        val pWaveMissing: Boolean,
        val pWaveAltered: Boolean,
        val prevTDistorted: Boolean,
        val matchesDominantCluster: Boolean
    )

    private class MorphCluster(
        val prototype: FloatArray,
        val norm: Float,
        val memberIndices: MutableList<Int> = ArrayList()
    )

    fun buildDominantTemplateBank(
        peaks: IntArray,
        signal: FloatArray,
        rr: FloatArray,
        qrsWidth: FloatArray,
        rAmp: FloatArray,
        labels: Array<BeatType>,
        medianRr: Float,
        medianRAmp: Float,
        fs: Float
    ): DominantTemplateBank? {
        val n = peaks.size
        if (n < 2 || signal.isEmpty() || fs <= 0f) return null

        val qrsHalf = (0.070f * fs).toInt().coerceAtLeast(4)
        val qrsLen = qrsHalf * 2 + 1

        // Gather clean candidate beats whose full QRS window fits in signal bounds
        val candidates = ArrayList<Int>(n)
        for (i in 0 until n) {
            if (labels[i] == BeatType.ARTIFACT) continue
            val p = peaks[i]
            if (p - qrsHalf < 0 || p + qrsHalf >= signal.size) continue
            if (rAmp[i] < 0.05f) continue
            candidates.add(i)
        }
        if (candidates.size < 2) return null

        // Prefer steady-rate beats first for seeding clusters so runs of ectopics don't seed Cluster 0
        val orderedCandidates = candidates.sortedBy { idx ->
            val rrErr = if (idx > 0 && rr[idx] in 350f..1800f) abs(rr[idx] - medianRr) / medianRr.coerceAtLeast(1f) else 0.35f
            val ampErr = abs(rAmp[idx] - medianRAmp) / medianRAmp.coerceAtLeast(0.1f)
            rrErr + 0.5f * ampErr
        }

        // Greedy leader clustering (max 6 morphology families) with ±2 sample lag alignment
        val clusters = ArrayList<MorphCluster>(6)
        val maxShift = (0.015f * fs).toInt().coerceIn(1, 2)

        for (idx in orderedCandidates) {
            val p = peaks[idx]
            val beatVec = extractBaselineSubtractedWindow(signal, p, -qrsHalf, qrsHalf, fs)
            val beatNorm = l2Norm(beatVec)
            if (beatNorm < 1e-4f) continue

            var bestCluster: MorphCluster? = null
            var bestCorr = -1f
            for (cluster in clusters) {
                val (corr, shift) = bestLagCorrelation(signal, p, cluster.prototype, qrsHalf, maxShift, fs)
                val nrmse = computeNrmseAtShift(signal, p, cluster.prototype, cluster.norm, qrsHalf, shift, fs)
                if (corr >= 0.86f && nrmse <= 0.45f && corr > bestCorr) {
                    bestCorr = corr
                    bestCluster = cluster
                }
            }
            if (bestCluster != null) {
                bestCluster.memberIndices.add(idx)
                // Running prototype refinement for first 25 members to absorb minor noise
                val m = bestCluster.memberIndices.size
                if (m <= 25) {
                    val alpha = 1f / m
                    for (k in 0 until qrsLen) {
                        bestCluster.prototype[k] = bestCluster.prototype[k] * (1f - alpha) + beatVec[k] * alpha
                    }
                }
            } else if (clusters.size < 6) {
                clusters.add(MorphCluster(beatVec, beatNorm, mutableListOf(idx)))
            }
        }

        if (clusters.isEmpty()) return null

        // Select dominant conducted sinus family: largest cluster with bonus for regular RR near medianRr
        val dominant = clusters.maxByOrNull { cluster ->
            val steadyCount = cluster.memberIndices.count { idx ->
                idx == 0 || rr[idx] in (medianRr * 0.78f)..(medianRr * 1.28f)
            }
            cluster.memberIndices.size * 1.0f + steadyCount * 0.5f
        } ?: return null

        // Recompute exact mean QRS prototype over up to 30 cleanest beats in dominant family
        val domMembers = dominant.memberIndices.take(30)
        val qrsTemplate = FloatArray(qrsLen)
        for (idx in domMembers) {
            val w = extractBaselineSubtractedWindow(signal, peaks[idx], -qrsHalf, qrsHalf, fs)
            for (k in 0 until qrsLen) qrsTemplate[k] += w[k]
        }
        for (k in 0 until qrsLen) qrsTemplate[k] /= domMembers.size.toFloat()

        val qrsNorm = l2Norm(qrsTemplate)
        val qrsPeakSigned = qrsTemplate[qrsHalf]
        val qrsSignedArea = qrsTemplate.sum()

        val domWidths = domMembers.map { qrsWidth[it] }.filter { it > 20f }.sorted()
        val dominantQrsWidthMs = if (domWidths.isNotEmpty()) domWidths[domWidths.size / 2] else 80f
        val dominantFraction = dominant.memberIndices.size.toFloat() / candidates.size.toFloat()

        // Build dominant sinus P-wave template [R - 220ms .. R - 70ms]
        val pStartOff = -(0.220f * fs).toInt().coerceAtLeast(10)
        val pEndOff = -(0.070f * fs).toInt().coerceAtLeast(4)
        val pLen = (pEndOff - pStartOff + 1).coerceAtLeast(3)
        val pAccum = FloatArray(pLen)
        var pCount = 0
        for (idx in domMembers) {
            val p = peaks[idx]
            val prevGapOk = idx == 0 || rr[idx] >= 0.48f * 1000f
            if (prevGapOk && p + pStartOff >= 0 && p + pEndOff < signal.size) {
                val w = extractBaselineSubtractedWindow(signal, p, pStartOff, pEndOff, fs)
                for (k in 0 until pLen) pAccum[k] += w[k]
                pCount++
            }
        }
        val pTemplate = if (pCount >= 2) {
            for (k in 0 until pLen) pAccum[k] /= pCount.toFloat()
            pAccum
        } else {
            null
        }
        val pPeakAmp = pTemplate?.maxOfOrNull { abs(it) } ?: 0f
        val sinusHasClearPWave = pTemplate != null && pPeakAmp >= 0.03f

        // Build dominant sinus T-wave template [R + 140ms .. R + 360ms]
        val tStartOff = (0.140f * fs).toInt().coerceAtLeast(6)
        val tEndOff = (0.360f * fs).toInt().coerceAtLeast(tStartOff + 4)
        val tLen = tEndOff - tStartOff + 1
        val tAccum = FloatArray(tLen)
        var tCount = 0
        for (idx in domMembers) {
            val p = peaks[idx]
            val nextGapOk = idx + 1 >= n || rr[idx + 1] >= 0.55f * 1000f
            if (nextGapOk && p + tEndOff < signal.size && p - (0.075f * fs).toInt() >= 0) {
                val w = extractBaselineSubtractedWindow(signal, p, tStartOff, tEndOff, fs)
                for (k in 0 until tLen) tAccum[k] += w[k]
                tCount++
            }
        }
        val tTemplate = if (tCount >= 2) {
            for (k in 0 until tLen) tAccum[k] /= tCount.toFloat()
            tAccum
        } else {
            null
        }
        val tSignedArea = tTemplate?.sum() ?: 0f
        val sinusStTConcordant = (qrsSignedArea * tSignedArea) >= -0.02f

        return DominantTemplateBank(
            qrsTemplate = qrsTemplate,
            qrsHalfWin = qrsHalf,
            qrsNorm = qrsNorm,
            qrsPeakSigned = qrsPeakSigned,
            qrsSignedArea = qrsSignedArea,
            dominantQrsWidthMs = dominantQrsWidthMs,
            dominantClusterSize = dominant.memberIndices.size,
            dominantFraction = dominantFraction,
            pTemplate = pTemplate,
            pStartOffset = pStartOff,
            pPeakAmp = pPeakAmp,
            sinusHasClearPWave = sinusHasClearPWave,
            tTemplate = tTemplate,
            tStartOffset = tStartOff,
            tSignedArea = tSignedArea,
            sinusStTConcordant = sinusStTConcordant
        )
    }

    fun extractBeatFeatures(
        beatIdx: Int,
        peaks: IntArray,
        signal: FloatArray,
        rr: FloatArray,
        qrsWidth: FloatArray,
        rSignedRel: FloatArray,
        bank: DominantTemplateBank?,
        fs: Float
    ): BeatMorphFeatures {
        if (bank == null) {
            return BeatMorphFeatures(
                qrsCorr = 1f,
                qrsNrmse = 0f,
                qrsAreaRatio = 1f,
                samePolarity = true,
                stTDiscordant = false,
                pWavePresent = false,
                pWaveMissing = false,
                pWaveAltered = false,
                prevTDistorted = false,
                matchesDominantCluster = true
            )
        }

        val p = peaks[beatIdx]
        val half = bank.qrsHalfWin
        val maxShift = (0.015f * fs).toInt().coerceIn(1, 2)
        val (corr, bestShift) = bestLagCorrelation(signal, p, bank.qrsTemplate, half, maxShift, fs)
        val nrmse = computeNrmseAtShift(signal, p, bank.qrsTemplate, bank.qrsNorm, half, bestShift, fs)

        val isoBase = QrsDetector.estimateLocalPrBaseline(signal, p, fs)
        val lo = (p - half).coerceAtLeast(0)
        val hi = (p + half).coerceAtMost(signal.size - 1)
        var beatSignedArea = 0f
        for (k in lo..hi) beatSignedArea += (signal[k] - isoBase)

        val areaRatio = if (abs(bank.qrsSignedArea) > 0.05f) {
            beatSignedArea / bank.qrsSignedArea
        } else {
            1f
        }
        val samePolarity = (rSignedRel[beatIdx] * bank.qrsPeakSigned) > 0f

        // ST-T vector concordance check on [J+30ms .. min(J+220ms, nextR-60ms)]
        val jIdx = QrsDetector.findJPointIndex(signal, p, fs)
        val stStart = (jIdx + (0.030f * fs).toInt()).coerceAtMost(signal.size - 1)
        val nextGuard = if (beatIdx + 1 < peaks.size) (peaks[beatIdx + 1] - (0.060f * fs).toInt()) else signal.size - 1
        val stEnd = minOf((jIdx + (0.220f * fs).toInt()), nextGuard).coerceIn(stStart, signal.size - 1)
        var stTNet = 0f
        for (k in stStart..stEnd) stTNet += (signal[k] - isoBase)

        val tCorr = if (bank.tTemplate != null && p + bank.tStartOffset + bank.tTemplate.size - 1 < signal.size) {
            val beatT = extractBaselineSubtractedWindow(signal, p, bank.tStartOffset, bank.tStartOffset + bank.tTemplate.size - 1, fs)
            pearson(beatT, bank.tTemplate)
        } else {
            1f
        }
        // Discordant repolarization: QRS net vector and ST-T net vector strongly oppose each other
        // (and deviate from dominant sinus repolarization)
        val meaningfulStT = abs(stTNet) >= maxOf(0.15f, 0.06f * abs(beatSignedArea))
        val oppositeQrsVsStT = (beatSignedArea * stTNet) < -0.05f
        val stTDiscordant = oppositeQrsVsStT && meaningfulStT && (bank.sinusStTConcordant || tCorr < 0.45f)

        // Atrial P-wave inspection [R - 220ms .. R - 70ms]
        var pPresent = false
        var pMissing = false
        var pAltered = false
        if (bank.pTemplate != null && bank.sinusHasClearPWave &&
            (beatIdx == 0 || rr[beatIdx] >= 480f) &&
            p + bank.pStartOffset >= 0 &&
            p + bank.pStartOffset + bank.pTemplate.size - 1 < signal.size
        ) {
            val beatP = extractBaselineSubtractedWindow(
                signal,
                p,
                bank.pStartOffset,
                bank.pStartOffset + bank.pTemplate.size - 1,
                fs
            )
            val pPeak = beatP.maxOfOrNull { abs(it) } ?: 0f
            val pAmpRatio = if (bank.pPeakAmp > 1e-4f) pPeak / bank.pPeakAmp else 1f
            val pCorr = pearson(beatP, bank.pTemplate)
            if (pAmpRatio < 0.35f || pCorr < 0.15f) {
                pMissing = true
            } else if (pCorr >= 0.62f && pAmpRatio in 0.45f..2.2f) {
                pPresent = true
            } else {
                pAltered = true
            }
        }

        // Hidden P-on-T distortion on preceding beat's T-wave (classic early PAC hallmark)
        var prevTDistorted = false
        if (beatIdx > 0 && bank.tTemplate != null && rr[beatIdx] in 260f..680f) {
            val prevP = peaks[beatIdx - 1]
            val tEnd = prevP + bank.tStartOffset + bank.tTemplate.size - 1
            if (prevP + bank.tStartOffset >= 0 && tEnd < p - (0.045f * fs).toInt() && tEnd < signal.size) {
                val prevT = extractBaselineSubtractedWindow(
                    signal,
                    prevP,
                    bank.tStartOffset,
                    tEnd - prevP,
                    fs
                )
                val prevTCorr = pearson(prevT, bank.tTemplate)
                val prevTAmp = prevT.maxOfOrNull { abs(it) } ?: 0f
                val tmplTAmp = bank.tTemplate.maxOfOrNull { abs(it) } ?: 0f
                if (prevTCorr < 0.68f || (tmplTAmp > 0.03f && prevTAmp > tmplTAmp * 1.45f)) {
                    prevTDistorted = true
                }
            }
        }

        val widthCloseToDominant = qrsWidth[beatIdx] <= maxOf(115f, bank.dominantQrsWidthMs * 1.26f)
        val matchesDominant = corr >= 0.87f && nrmse <= 0.40f && samePolarity && widthCloseToDominant

        return BeatMorphFeatures(
            qrsCorr = corr,
            qrsNrmse = nrmse,
            qrsAreaRatio = areaRatio,
            samePolarity = samePolarity,
            stTDiscordant = stTDiscordant,
            pWavePresent = pPresent,
            pWaveMissing = pMissing,
            pWaveAltered = pAltered,
            prevTDistorted = prevTDistorted,
            matchesDominantCluster = matchesDominant
        )
    }

    private fun extractBaselineSubtractedWindow(
        signal: FloatArray,
        peakIdx: Int,
        startOffset: Int,
        endOffset: Int,
        fs: Float
    ): FloatArray {
        val len = endOffset - startOffset + 1
        val out = FloatArray(len)
        val base = QrsDetector.estimateLocalPrBaseline(signal, peakIdx, fs)
        for (k in 0 until len) {
            val idx = peakIdx + startOffset + k
            out[k] = if (idx in signal.indices) (signal[idx] - base) else 0f
        }
        return out
    }

    private fun bestLagCorrelation(
        signal: FloatArray,
        peakIdx: Int,
        template: FloatArray,
        halfWin: Int,
        maxShift: Int,
        fs: Float
    ): Pair<Float, Int> {
        if (peakIdx - halfWin - maxShift < 0 || peakIdx + halfWin + maxShift >= signal.size) {
            val c = computeCorrAtShift(signal, peakIdx, template, halfWin, 0, fs)
            return Pair(c, 0)
        }
        var bestCorr = -1f
        var bestShift = 0
        for (shift in -maxShift..maxShift) {
            val c = computeCorrAtShift(signal, peakIdx, template, halfWin, shift, fs)
            if (c > bestCorr || (abs(c - bestCorr) < 1e-4f && abs(shift) < abs(bestShift))) {
                bestCorr = c
                bestShift = shift
            }
        }
        return Pair(bestCorr, bestShift)
    }

    private fun computeCorrAtShift(
        signal: FloatArray,
        peakIdx: Int,
        template: FloatArray,
        halfWin: Int,
        shift: Int,
        fs: Float
    ): Float {
        val len = template.size
        val start = peakIdx - halfWin + shift
        if (start < 0 || start + len - 1 >= signal.size) return 1.0f
        val base = QrsDetector.estimateLocalPrBaseline(signal, peakIdx, fs)
        var sumA = 0f
        var sumB = 0f
        for (k in 0 until len) {
            sumA += (signal[start + k] - base)
            sumB += template[k]
        }
        val meanA = sumA / len
        val meanB = sumB / len
        var num = 0f
        var denA = 0f
        var denB = 0f
        for (k in 0 until len) {
            val da = (signal[start + k] - base) - meanA
            val db = template[k] - meanB
            num += da * db
            denA += da * da
            denB += db * db
        }
        val denom = sqrt(denA * denB)
        return if (denom > 1e-6f) (num / denom).coerceIn(-1f, 1f) else 1.0f
    }

    private fun computeNrmseAtShift(
        signal: FloatArray,
        peakIdx: Int,
        template: FloatArray,
        templateNorm: Float,
        halfWin: Int,
        shift: Int,
        fs: Float
    ): Float {
        val len = template.size
        val start = peakIdx - halfWin + shift
        if (start < 0 || start + len - 1 >= signal.size) return 0f
        val base = QrsDetector.estimateLocalPrBaseline(signal, peakIdx, fs)
        var sqDiff = 0f
        for (k in 0 until len) {
            val d = (signal[start + k] - base) - template[k]
            sqDiff += d * d
        }
        return (sqrt(sqDiff) / templateNorm.coerceAtLeast(0.05f)).coerceIn(0f, 4f)
    }

    private fun pearson(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        if (len < 2) return 1f
        var sumA = 0f
        var sumB = 0f
        for (k in 0 until len) {
            sumA += a[k]
            sumB += b[k]
        }
        val mA = sumA / len
        val mB = sumB / len
        var num = 0f
        var dA = 0f
        var dB = 0f
        for (k in 0 until len) {
            val x = a[k] - mA
            val y = b[k] - mB
            num += x * y
            dA += x * x
            dB += y * y
        }
        val den = sqrt(dA * dB)
        return if (den > 1e-6f) (num / den).coerceIn(-1f, 1f) else 1f
    }

    private fun l2Norm(v: FloatArray): Float {
        var sq = 0f
        for (x in v) sq += x * x
        return sqrt(sq)
    }
}
