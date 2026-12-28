package com.example.dsp

import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
import com.example.model.TimeGap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

object BeatClassifier {

    const val GAP_THRESHOLD_MS = 250L

    // Strict physiological coupling & ELR/Holter evidence thresholds
    private const val PAC_PREMATURITY_RATIO = 0.83f
    private const val PAC_STEP_RATIO = 0.84f
    private const val PVC_PREMATURITY_RATIO = 0.87f
    private const val COMPENSATORY_RATIO = 1.15f
    private const val WIDE_QRS_MS = 120f
    private const val VERY_WIDE_QRS_MS = 128f
    private const val AFIB_IRREG_THRESH = 0.22f
    private const val AFIB_MIN_MS = 30000L
    private const val PAUSE_MS = 2500f
    private const val ST_DEP_THRESH_MV = -0.10f // -1.0 mm at 10mm/mV
    private const val ST_ELEV_THRESH_MV = 0.10f // +1.0 mm
    private const val SVT_MAX_RR_MS = 500f      // >= 120 BPM
    private const val SVT_FAST_RR_MS = 415f     // >= 145 BPM
    private const val VT_MIN_BPM = 100
    private const val SUSTAINED_THRESHOLD_SEC = 30.0f
    private const val BRADY_MIN_RR_MS = 1500f   // <= 40 BPM

    data class ClassificationResult(
        val annotations: List<BeatAnnotation>,
        val events: List<RhythmEvent>,       // Strictly arrhythmias (NO ST episodes mixed in!)
        val stEvents: List<RhythmEvent>,     // Strictly ST elevation / ST depression episodes
        val stHistory: List<StSegmentPoint>, // Real beat-by-beat ST60 / ST80 points (µV)
        val signalQuality: SignalQualityStatus,
        val svebCount: Int,
        val vebCount: Int,
        val coupletCount: Int,
        val tripletCount: Int,
        val nsvtCount: Int,
        val vtCount: Int,
        val nsSvtCount: Int,
        val svtCount: Int,
        val pauseCount: Int,
        val afibCount: Int
    )

    fun classify(
        peaks: IntArray,
        signal: FloatArray,
        fs: Float,
        startTimestampMs: Long,
        bleContactDetected: Boolean? = null,
        sampleTimestampsMs: LongArray? = null,
        gaps: List<TimeGap> = emptyList()
    ): ClassificationResult {
        val hasRealTs = sampleTimestampsMs != null && sampleTimestampsMs.size == signal.size
        fun sampleTimeMs(idx: Int): Long {
            if (signal.isEmpty()) return startTimestampMs
            val clamped = idx.coerceIn(0, signal.size - 1)
            return if (hasRealTs) {
                sampleTimestampsMs!![clamped]
            } else {
                startTimestampMs + ((clamped / fs) * 1000.0).toLong()
            }
        }

        // Prefix sum of inter-sample dropouts (>= GAP_THRESHOLD_MS) for O(1) gap checks
        val gapPrefix = if (hasRealTs && signal.size > 1) {
            IntArray(signal.size).also { pref ->
                for (k in 1 until signal.size) {
                    val delta = sampleTimestampsMs!![k] - sampleTimestampsMs[k - 1]
                    pref[k] = pref[k - 1] + if (delta >= GAP_THRESHOLD_MS) 1 else 0
                }
            }
        } else null

        fun hasGapBetweenSamples(sampleA: Int, sampleB: Int): Boolean {
            if (signal.isEmpty()) return false
            val lo = minOf(sampleA, sampleB).coerceIn(0, signal.size - 1)
            val hi = maxOf(sampleA, sampleB).coerceIn(0, signal.size - 1)
            if (hi > lo && gapPrefix != null && (gapPrefix[hi] - gapPrefix[lo]) > 0) {
                return true
            }
            if (gaps.isNotEmpty()) {
                val tA = sampleTimeMs(lo)
                val tB = sampleTimeMs(hi)
                for (g in gaps) {
                    if (g.endTimestampMs >= tA && g.startTimestampMs <= tB) {
                        return true
                    }
                }
            }
            return false
        }

        val qualityAnalysis = SignalQualityAnalyzer.analyzeSignal(
            signal = signal,
            fs = fs,
            startTimestampMs = startTimestampMs,
            bleContactDetected = bleContactDetected,
            sampleTimestampsMs = sampleTimestampsMs
        )
        val n = peaks.size
        if (n == 0 || signal.isEmpty() || fs <= 0f) {
            return ClassificationResult(
                annotations = emptyList(),
                events = emptyList(),
                stEvents = emptyList(),
                stHistory = emptyList(),
                signalQuality = qualityAnalysis.status,
                svebCount = 0,
                vebCount = 0,
                coupletCount = 0,
                tripletCount = 0,
                nsvtCount = 0,
                vtCount = 0,
                nsSvtCount = 0,
                svtCount = 0,
                pauseCount = 0,
                afibCount = 0
            )
        }

        val rr = FloatArray(n)
        val qrsWidth = FloatArray(n)
        val stDev = FloatArray(n)
        val st80Dev = FloatArray(n)
        val rAmp = FloatArray(n)
        val rSignedRel = FloatArray(n)
        val labels = Array(n) { BeatType.NORMAL }

        for (i in 0 until n) {
            val p = peaks[i].coerceIn(0, signal.size - 1)
            val isoBase = QrsDetector.estimateLocalPrBaseline(signal, p, fs)
            rSignedRel[i] = signal[p] - isoBase
            rAmp[i] = abs(rSignedRel[i])
            rr[i] = if (i > 0) {
                val prevP = peaks[i - 1].coerceIn(0, signal.size - 1)
                if (hasGapBetweenSamples(prevP, p)) {
                    0f // Never compute RR across a dropout/gap
                } else if (hasRealTs) {
                    val dt = (sampleTimestampsMs!![p] - sampleTimestampsMs[prevP]).toFloat()
                    if (dt > 0f) dt else 0f
                } else {
                    ((p - prevP) / fs) * 1000f
                }
            } else 0f

            // Gate artifacts / lead-off segments before beat feature extraction
            val winQuality = qualityAnalysis.stateAtSample(p)
            if (winQuality != SignalQualityState.GOOD_CONTACT ||
                rAmp[i] > 4.5f ||
                hasLocalSpikeArtifact(signal, p, fs)
            ) {
                labels[i] = BeatType.ARTIFACT
                qrsWidth[i] = 0f
                stDev[i] = 0f
                st80Dev[i] = 0f
            } else {
                qrsWidth[i] = QrsDetector.estimateQrsWidthMs(signal, p, fs)
                val (st60, st80) = QrsDetector.measureSt60AndSt80Mv(signal, p, fs)
                stDev[i] = st60
                st80Dev[i] = st80
            }
        }

        // Compute median R amplitude and global median RR over clean physiological beats
        val cleanAmps = (0 until n).filter { labels[it] != BeatType.ARTIFACT && rAmp[it] > 0.1f }.map { rAmp[it] }.sorted()
        val medianRAmp = if (cleanAmps.isNotEmpty()) cleanAmps[cleanAmps.size / 2] else 1.0f

        val allValidRr = (1 until n)
            .filter { labels[it] != BeatType.ARTIFACT && labels[it - 1] != BeatType.ARTIFACT && rr[it] in 350f..1800f }
            .map { rr[it] }
            .sorted()
        val globalMedianRr = if (allValidRr.isNotEmpty()) allValidRr[allValidRr.size / 2] else 800f

        // Build Dominant Conducted Sinus Template Bank (QRS + P-wave + T-wave morphology clustering)
        val templateBank = MorphologyAnalyzer.buildDominantTemplateBank(
            peaks = peaks,
            signal = signal,
            rr = rr,
            qrsWidth = qrsWidth,
            rAmp = rAmp,
            labels = labels,
            medianRr = globalMedianRr,
            medianRAmp = medianRAmp,
            fs = fs
        )

        val features = Array(n) { idx ->
            if (labels[idx] == BeatType.ARTIFACT) {
                null
            } else {
                MorphologyAnalyzer.extractBeatFeatures(
                    beatIdx = idx,
                    peaks = peaks,
                    signal = signal,
                    rr = rr,
                    qrsWidth = qrsWidth,
                    rSignedRel = rSignedRel,
                    bank = templateBank,
                    fs = fs
                )
            }
        }

        // Compute clean underlying global sinus RR from paired dominant-cluster beats (robust against bigeminy!)
        val dominantSinusRrs = ArrayList<Float>()
        for (k in 1 until n) {
            if (labels[k] != BeatType.ARTIFACT && labels[k - 1] != BeatType.ARTIFACT && rr[k] in 350f..1800f) {
                val fCur = features[k]
                val fPrev = features[k - 1]
                if (fCur?.matchesDominantCluster == true && fPrev?.matchesDominantCluster == true) {
                    dominantSinusRrs.add(rr[k])
                }
            }
        }
        dominantSinusRrs.sort()
        val globalSinusRr = if (dominantSinusRrs.size >= 2) dominantSinusRrs[dominantSinusRrs.size / 2] else globalMedianRr
        val dominantQrsMs = templateBank?.dominantQrsWidthMs ?: 80f

        // Pass 1: ELR/Holter multi-criteria classification (morphology + pause physics + atrial/T markers + RSA guard)
        val localBaselineRr = FloatArray(n) { globalSinusRr }
        val timingNotes = Array(n) { "" }

        for (i in 0 until n) {
            if (labels[i] == BeatType.ARTIFACT) continue
            val feat = features[i] ?: continue

            if (i > 0) {
                val baselineRr = estimateUnderlyingSinusRr(i, rr, labels, features, globalSinusRr)
                localBaselineRr[i] = baselineRr

                val curRR = rr[i]
                val nextRR = if (i + 1 < n && labels[i + 1] != BeatType.ARTIFACT && rr[i + 1] > 0f) rr[i + 1] else null
                val prevCleanRR = findPreviousSinusRr(i, rr, labels, baselineRr)
                val expectedTrendRr = estimateRsaTrendRr(i, rr, labels, baselineRr)

                val corr = feat.qrsCorr
                val nrmse = feat.qrsNrmse
                val isWideStandard = qrsWidth[i] >= WIDE_QRS_MS
                val isClearlyWiderThanDominant = qrsWidth[i] >= maxOf(115f, dominantQrsMs * 1.32f)
                val isVeryWideVsDominant = qrsWidth[i] >= maxOf(VERY_WIDE_QRS_MS, dominantQrsMs * 1.42f)
                val extremeAreaDivergence = !feat.samePolarity || feat.qrsAreaRatio < 0f || abs(feat.qrsAreaRatio) >= 1.75f

                // Compensatory vs Interpolated vs Non-Compensatory pause physics
                val cycleSumRatio = if (nextRR != null && curRR in 200f..1800f && nextRR in 200f..2500f) {
                    (curRR + nextRR) / baselineRr.coerceAtLeast(1f)
                } else {
                    null
                }
                val isFullCompensatory = cycleSumRatio != null &&
                    cycleSumRatio in 1.78f..2.32f &&
                    curRR < baselineRr * 0.88f &&
                    nextRR != null && nextRR >= baselineRr * COMPENSATORY_RATIO
                val isInterpolatedTiming = cycleSumRatio != null &&
                    cycleSumRatio in 0.84f..1.24f &&
                    curRR in (baselineRr * 0.34f)..(baselineRr * 0.72f) &&
                    nextRR != null && nextRR in (baselineRr * 0.34f)..(baselineRr * 0.74f)
                val isNonCompensatoryReset = cycleSumRatio != null &&
                    cycleSumRatio in 1.24f..1.79f &&
                    curRR < baselineRr * 0.85f &&
                    nextRR != null && nextRR >= curRR * 1.08f

                val isPvcPremature = curRR in 200f..(baselineRr * PVC_PREMATURITY_RATIO)
                val isPacPremature = curRR in 200f..(baselineRr * PAC_PREMATURITY_RATIO)

                // Post-interpolated-PVC sinus beat: R_{i-2} -> R_i matches 1.0x sinus cycle while matching dominant cluster
                val isPostInterpolatedSinus = i >= 2 &&
                    labels[i - 1] == BeatType.VEB &&
                    rr[i - 1] > 0f &&
                    curRR > 0f &&
                    feat.matchesDominantCluster &&
                    ((rr[i - 1] + curRR) / baselineRr.coerceAtLeast(1f)) in 0.84f..1.25f

                // Dominant Sinus Cluster Lock: regular-timed beat matching dominant conducted family is NORMAL
                // (prevents chronic RBBB/LBBB dominant rhythm from being mislabeled as PVC/VT)
                val isNormalClusterLocked = isPostInterpolatedSinus || (
                    feat.matchesDominantCluster &&
                        !isPvcPremature &&
                        !isPacPremature &&
                        !feat.stTDiscordant
                    )

                if (!isNormalClusterLocked) {
                    // Evidence scoring: Ventricular (VEB) vs Supraventricular (SVEB)
                    var pvcScore = 0f
                    var pacScore = 0f

                    // 1. QRS morphology & width divergence relative to patient's dominant cluster
                    if (isClearlyWiderThanDominant || (isWideStandard && dominantQrsMs < 110f)) pvcScore += 2.5f
                    if (isVeryWideVsDominant) pvcScore += 1.5f
                    if (corr < 0.74f || nrmse >= 0.56f) pvcScore += 2.2f
                    if (corr < 0.55f || nrmse >= 0.80f || !feat.samePolarity) pvcScore += 2.3f
                    if (extremeAreaDivergence) pvcScore += 1.2f

                    // 2. Repolarization discordance & missing P-wave
                    if (feat.stTDiscordant) pvcScore += 2.5f
                    if (feat.pWaveMissing) pvcScore += 1.5f

                    // 3. Ventricular coupling / pause physics
                    if (isPvcPremature) pvcScore += 1.2f
                    if (isFullCompensatory) pvcScore += 2.0f
                    if (isInterpolatedTiming && (isClearlyWiderThanDominant || corr < 0.78f || feat.stTDiscordant)) {
                        pvcScore += 2.2f
                    }
                    // Late-diastolic/escape beats need strong intrinsic morphological abnormality
                    if (!isPvcPremature && !feat.stTDiscordant && corr >= 0.62f && !isVeryWideVsDominant) {
                        pvcScore -= 3.0f
                    }

                    // 4. Supraventricular (PAC) evidence with Respiratory Sinus Arrhythmia (RSA) rejection
                    val isNarrowOrMildAberrant = !isVeryWideVsDominant &&
                        (corr >= 0.66f && nrmse <= 0.62f) &&
                        !feat.stTDiscordant
                    val isAbruptStepPremature = curRR <= prevCleanRR * PAC_STEP_RATIO && curRR <= expectedTrendRr * 0.85f
                    val hasAtrialResetEvidence = isNonCompensatoryReset || feat.pWaveAltered || feat.prevTDistorted
                    val inFastAtrialTrain = curRR <= SVT_MAX_RR_MS && i > 1 &&
                        (labels[i - 1] == BeatType.SVEB || rr[i - 1] <= SVT_MAX_RR_MS)

                    if (isNarrowOrMildAberrant && isPacPremature &&
                        (isAbruptStepPremature || hasAtrialResetEvidence || inFastAtrialTrain)
                    ) {
                        pacScore += 2.5f
                        if (isAbruptStepPremature) pacScore += 1.5f
                        if (isNonCompensatoryReset) pacScore += 2.0f
                        if (feat.pWaveAltered || feat.prevTDistorted) pacScore += 1.8f
                        if (feat.matchesDominantCluster) pacScore += 1.2f
                        if (inFastAtrialTrain) pacScore += 1.5f
                    }

                    // Decision resolution
                    val hasStrongIntrinsicVebMorph = isClearlyWiderThanDominant ||
                        (corr < 0.68f && nrmse >= 0.60f) ||
                        feat.stTDiscordant ||
                        !feat.samePolarity

                    if (pvcScore >= 4.8f && hasStrongIntrinsicVebMorph && pvcScore > pacScore) {
                        labels[i] = BeatType.VEB
                        timingNotes[i] = buildList {
                            if (isFullCompensatory) add("compensatory pause")
                            if (isInterpolatedTiming) add("interpolated")
                            if (feat.stTDiscordant) add("discordant ST-T")
                            if (feat.pWaveMissing) add("absent P")
                        }.joinToString(", ")
                    } else if (pacScore >= 4.0f && pacScore >= pvcScore) {
                        labels[i] = BeatType.SVEB
                        timingNotes[i] = buildList {
                            if (isNonCompensatoryReset) add("non-compensatory reset")
                            if (feat.prevTDistorted) add("P-on-T")
                            else if (feat.pWaveAltered) add("ectopic P")
                        }.joinToString(", ")
                    }
                }
            }
        }

        // Pass 2: Group arrhythmias (strictly keeping arrhythmias separate from ST changes)
        val isCouplet = BooleanArray(n)
        val isTriplet = BooleanArray(n)
        val isBigeminy = BooleanArray(n)
        val isTrigeminy = BooleanArray(n)
        val inVebMulti = BooleanArray(n)
        val inSvtOrAtrialRun = BooleanArray(n)

        val events = ArrayList<RhythmEvent>()
        var couplets = 0
        var triplets = 0
        var nsvtCount = 0
        var vtCount = 0
        var nsSvtCount = 0
        var svtCount = 0

        // 2a. VEB clusters: Couplet (2), Triplet (3 @ <100 bpm), NSVT (>=3 @ >=100 bpm & <30s), VT (>=3 @ >=100 bpm & >=30s), AIVR (>=4 @ <100 bpm)
        var i = 0
        while (i < n) {
            if (labels[i] == BeatType.VEB) {
                var j = i
                while (j < n && labels[j] == BeatType.VEB && (j == i || !hasGapBetweenSamples(peaks[j - 1], peaks[j]))) {
                    j++
                }
                val runLen = j - i
                val runStartMs = sampleTimeMs(peaks[i])
                val runEndMs = sampleTimeMs(peaks[j - 1])
                val rawDurSec = ((runEndMs - runStartMs) / 1000f).coerceAtLeast(0.4f)
                val validRrs = (i until j).mapNotNull { idx -> if (idx > 0 && rr[idx] in 180f..2000f) rr[idx] else null }
                val meanRunRr = if (validRrs.isNotEmpty()) validRrs.average().toFloat() else 600f
                val runBpm = if (meanRunRr > 0f) (60000f / meanRunRr).roundToInt() else 100

                when {
                    runLen == 2 -> {
                        couplets++
                        isCouplet[i] = true
                        isCouplet[i + 1] = true
                        inVebMulti[i] = true
                        inVebMulti[i + 1] = true
                        events.add(
                            RhythmEvent(
                                id = "ev_couplet_${peaks[i]}",
                                type = RhythmEventType.VEB_COUPLET,
                                startTimestampMs = runStartMs,
                                endTimestampMs = runEndMs,
                                durationSeconds = rawDurSec,
                                details = String.format(Locale.US, "PVC Couplet (2 consecutive VEBs @ ~%d bpm, QRS %.0f ms)", runBpm, maxOf(qrsWidth[i], qrsWidth[i + 1])),
                                sampleStartIndex = peaks[i],
                                sampleEndIndex = peaks[j - 1]
                            )
                        )
                    }
                    runLen >= 3 -> {
                        for (k in i until j) inVebMulti[k] = true
                        if (runLen == 3) {
                            triplets++
                            for (k in i until j) isTriplet[k] = true
                        }
                        if (runBpm >= VT_MIN_BPM) {
                            if (rawDurSec >= SUSTAINED_THRESHOLD_SEC) {
                                vtCount++
                                events.add(
                                    RhythmEvent(
                                        id = "ev_vt_${peaks[i]}",
                                        type = RhythmEventType.VEB_RUN,
                                        startTimestampMs = runStartMs,
                                        endTimestampMs = runEndMs,
                                        durationSeconds = rawDurSec,
                                        details = String.format(Locale.US, "Sustained VT (%d wide VEBs over %.1fs @ ~%d bpm)", runLen, rawDurSec, runBpm),
                                        sampleStartIndex = peaks[i],
                                        sampleEndIndex = peaks[j - 1]
                                    )
                                )
                            } else {
                                nsvtCount++
                                events.add(
                                    RhythmEvent(
                                        id = "ev_nsvt_${peaks[i]}",
                                        type = RhythmEventType.NSVT,
                                        startTimestampMs = runStartMs,
                                        endTimestampMs = runEndMs,
                                        durationSeconds = rawDurSec,
                                        details = String.format(Locale.US, "Non-Sustained VT / NSVT (%d consecutive wide VEBs @ ~%d bpm, %.1fs)", runLen, runBpm, rawDurSec),
                                        sampleStartIndex = peaks[i],
                                        sampleEndIndex = peaks[j - 1]
                                    )
                                )
                            }
                        } else if (runLen == 3) {
                            events.add(
                                RhythmEvent(
                                    id = "ev_triplet_${peaks[i]}",
                                    type = RhythmEventType.VEB_TRIPLET,
                                    startTimestampMs = runStartMs,
                                    endTimestampMs = runEndMs,
                                    durationSeconds = rawDurSec,
                                    details = "PVC Triplet (3 consecutive VEBs @ ~$runBpm bpm)",
                                    sampleStartIndex = peaks[i],
                                    sampleEndIndex = peaks[j - 1]
                                )
                            )
                        } else {
                            events.add(
                                RhythmEvent(
                                    id = "ev_aivr_${peaks[i]}",
                                    type = RhythmEventType.AIVR,
                                    startTimestampMs = runStartMs,
                                    endTimestampMs = runEndMs,
                                    durationSeconds = rawDurSec,
                                    details = "Accelerated Idioventricular Rhythm ($runLen wide VEBs @ ~$runBpm bpm)",
                                    sampleStartIndex = peaks[i],
                                    sampleEndIndex = peaks[j - 1]
                                )
                            )
                        }
                    }
                }
                i = j
            } else {
                i++
            }
        }

        // 2b. Sustained SVT (>=30s), Non-Sustained SVT (<30s), and SVEB Atrial Runs
        var sIdx = 1
        while (sIdx < n) {
            val isNarrowNonVeb = labels[sIdx] != BeatType.VEB &&
                labels[sIdx] != BeatType.ARTIFACT &&
                (qrsWidth[sIdx] < WIDE_QRS_MS || features[sIdx]?.matchesDominantCluster == true)
            val isFastNarrow = isNarrowNonVeb && rr[sIdx] in 200f..SVT_MAX_RR_MS
            val isSvebStart = labels[sIdx] == BeatType.SVEB

            if (isFastNarrow || isSvebStart) {
                var endRun = sIdx
                while (endRun + 1 < n) {
                    val next = endRun + 1
                    if (hasGapBetweenSamples(peaks[endRun], peaks[next])) break
                    val nextNarrow = labels[next] != BeatType.VEB &&
                        labels[next] != BeatType.ARTIFACT &&
                        (qrsWidth[next] < WIDE_QRS_MS || features[next]?.matchesDominantCluster == true)
                    if (nextNarrow && (rr[next] in 200f..SVT_MAX_RR_MS || labels[next] == BeatType.SVEB)) {
                        endRun = next
                    } else {
                        break
                    }
                }
                val runBeats = endRun - sIdx + 1
                if (runBeats >= 3) {
                    val runRrs = (sIdx..endRun).map { rr[it] }.filter { it in 200f..1500f }
                    val meanRunRr = if (runRrs.isNotEmpty()) runRrs.average().toFloat() else 500f
                    val minRunRr = runRrs.minOrNull() ?: meanRunRr
                    val avgBpm = if (meanRunRr > 0f) (60000f / meanRunRr).roundToInt() else 120
                    val peakBpm = if (minRunRr > 0f) (60000f / minRunRr).roundToInt() else avgBpm
                    val runStartMs = sampleTimeMs(peaks[sIdx])
                    val runEndMs = sampleTimeMs(peaks[endRun])
                    val durSec = ((runEndMs - runStartMs) / 1000f).coerceAtLeast(0.5f)
                    val abruptOnset = (rr[sIdx] > 0f && rr[sIdx] <= localBaselineRr[sIdx] * 0.80f) || labels[sIdx] == BeatType.SVEB
                    val isTrueSvt = meanRunRr <= SVT_MAX_RR_MS && (abruptOnset || minRunRr <= SVT_FAST_RR_MS)

                    for (k in sIdx..endRun) inSvtOrAtrialRun[k] = true

                    if (isTrueSvt) {
                        if (durSec >= SUSTAINED_THRESHOLD_SEC) {
                            svtCount++
                            events.add(
                                RhythmEvent(
                                    id = "ev_svt_${peaks[sIdx]}",
                                    type = RhythmEventType.TACHYCARDIA,
                                    startTimestampMs = runStartMs,
                                    endTimestampMs = runEndMs,
                                    durationSeconds = durSec,
                                    details = String.format(Locale.US, "Sustained SVT ($runBeats narrow beats over %.1fs, avg $avgBpm bpm, peak $peakBpm bpm)", durSec),
                                    sampleStartIndex = peaks[sIdx],
                                    sampleEndIndex = peaks[endRun]
                                )
                            )
                        } else {
                            nsSvtCount++
                            events.add(
                                RhythmEvent(
                                    id = "ev_nssvt_${peaks[sIdx]}",
                                    type = RhythmEventType.NS_SVT,
                                    startTimestampMs = runStartMs,
                                    endTimestampMs = runEndMs,
                                    durationSeconds = durSec,
                                    details = String.format(Locale.US, "Non-Sustained SVT ($runBeats narrow beats, %.1fs, avg $avgBpm bpm, peak $peakBpm bpm)", durSec),
                                    sampleStartIndex = peaks[sIdx],
                                    sampleEndIndex = peaks[endRun]
                                )
                            )
                        }
                    } else if ((sIdx..endRun).count { labels[it] == BeatType.SVEB } >= 3) {
                        events.add(
                            RhythmEvent(
                                id = "ev_svebrun_${peaks[sIdx]}",
                                type = RhythmEventType.SVEB_RUN,
                                startTimestampMs = runStartMs,
                                endTimestampMs = runEndMs,
                                durationSeconds = durSec,
                                details = "Atrial / PAC Run ($runBeats SVEB beats @ ~$avgBpm bpm)",
                                sampleStartIndex = peaks[sIdx],
                                sampleEndIndex = peaks[endRun]
                            )
                        )
                    }
                    sIdx = endRun + 1
                    continue
                }
            }
            sIdx++
        }

        // 2c. Emit individual PVC & PAC events so isolated PVCs and PACs are always preserved with snapshots
        for (idx in 0 until n) {
            if (labels[idx] == BeatType.VEB && !inVebMulti[idx]) {
                val ts = sampleTimeMs(peaks[idx])
                val curRr = rr[idx]
                val baseRr = localBaselineRr[idx].coerceAtLeast(1f)
                val couplingPct = if (curRr > 0f) ((curRr / baseRr) * 100f).roundToInt() else 100
                val nextRr = if (idx + 1 < n) rr[idx + 1] else 0f
                val compNote = if (nextRr > baseRr * COMPENSATORY_RATIO) {
                    String.format(Locale.US, ", post-pause %.0f ms", nextRr)
                } else ""
                val extraNote = if (timingNotes[idx].isNotEmpty()) ", ${timingNotes[idx]}" else ""
                events.add(
                    RhythmEvent(
                        id = "ev_pvc_${peaks[idx]}",
                        type = RhythmEventType.PVC_ISOLATED,
                        startTimestampMs = ts,
                        endTimestampMs = ts + 400L,
                        durationSeconds = (qrsWidth[idx] / 1000f).coerceAtLeast(0.12f),
                        details = String.format(
                            Locale.US,
                            "Isolated PVC (QRS %.0f ms, coupling %d%% / %.0f ms%s%s)",
                            qrsWidth[idx], couplingPct, curRr, compNote, extraNote
                        ),
                        sampleStartIndex = peaks[idx],
                        sampleEndIndex = peaks[idx]
                    )
                )
            } else if (labels[idx] == BeatType.SVEB && !inSvtOrAtrialRun[idx]) {
                val ts = sampleTimeMs(peaks[idx])
                val curRr = rr[idx]
                val baseRr = localBaselineRr[idx].coerceAtLeast(1f)
                val couplingPct = if (curRr > 0f) ((curRr / baseRr) * 100f).roundToInt() else 100
                val extraNote = if (timingNotes[idx].isNotEmpty()) ", ${timingNotes[idx]}" else ""
                events.add(
                    RhythmEvent(
                        id = "ev_pac_${peaks[idx]}",
                        type = RhythmEventType.PAC_ISOLATED,
                        startTimestampMs = ts,
                        endTimestampMs = ts + 300L,
                        durationSeconds = (qrsWidth[idx] / 1000f).coerceAtLeast(0.08f),
                        details = String.format(
                            Locale.US,
                            "Isolated PAC (Narrow QRS %.0f ms, premature %d%% / %.0f ms%s)",
                            qrsWidth[idx], couplingPct, curRr, extraNote
                        ),
                        sampleStartIndex = peaks[idx],
                        sampleEndIndex = peaks[idx]
                    )
                )
            }
        }

        // 2d. Bigeminy pattern: N-V-N-V-N-V
        var idxB = 0
        while (idxB <= n - 6) {
            if (labels[idxB] == BeatType.NORMAL && labels[idxB + 1] == BeatType.VEB &&
                labels[idxB + 2] == BeatType.NORMAL && labels[idxB + 3] == BeatType.VEB &&
                labels[idxB + 4] == BeatType.NORMAL && labels[idxB + 5] == BeatType.VEB &&
                !hasGapBetweenSamples(peaks[idxB], peaks[idxB + 5])
            ) {
                var endB = idxB + 5
                while (endB + 2 < n &&
                    labels[endB + 1] == BeatType.NORMAL &&
                    labels[endB + 2] == BeatType.VEB &&
                    !hasGapBetweenSamples(peaks[endB], peaks[endB + 2])
                ) {
                    endB += 2
                }
                for (k in idxB..endB) isBigeminy[k] = true
                val startMs = sampleTimeMs(peaks[idxB])
                val endMs = sampleTimeMs(peaks[endB])
                events.add(
                    RhythmEvent(
                        id = "ev_bigeminy_${peaks[idxB]}",
                        type = RhythmEventType.BIGEMINY,
                        startTimestampMs = startMs,
                        endTimestampMs = endMs,
                        durationSeconds = ((endMs - startMs) / 1000f).coerceAtLeast(1f),
                        details = "Ventricular Bigeminy (Alternating Normal-PVC pattern across ${endB - idxB + 1} beats)",
                        sampleStartIndex = peaks[idxB],
                        sampleEndIndex = peaks[endB]
                    )
                )
                idxB = endB + 1
            } else {
                idxB++
            }
        }

        // 2e. Trigeminy pattern: N-N-V-N-N-V or N-V-N-N-V-N
        var idxT = 0
        while (idxT <= n - 6) {
            val isTrig = ((labels[idxT] == BeatType.NORMAL && labels[idxT + 1] == BeatType.NORMAL && labels[idxT + 2] == BeatType.VEB &&
                labels[idxT + 3] == BeatType.NORMAL && labels[idxT + 4] == BeatType.NORMAL && labels[idxT + 5] == BeatType.VEB) ||
                (labels[idxT] == BeatType.NORMAL && labels[idxT + 1] == BeatType.VEB && labels[idxT + 2] == BeatType.NORMAL &&
                    labels[idxT + 3] == BeatType.NORMAL && labels[idxT + 4] == BeatType.VEB && labels[idxT + 5] == BeatType.NORMAL)) &&
                !hasGapBetweenSamples(peaks[idxT], peaks[idxT + 5])
            if (isTrig) {
                for (k in idxT..idxT + 5) isTrigeminy[k] = true
                val startMs = sampleTimeMs(peaks[idxT])
                val endMs = sampleTimeMs(peaks[idxT + 5])
                events.add(
                    RhythmEvent(
                        id = "ev_trigeminy_${peaks[idxT]}",
                        type = RhythmEventType.TRIGEMINY,
                        startTimestampMs = startMs,
                        endTimestampMs = endMs,
                        durationSeconds = ((endMs - startMs) / 1000f).coerceAtLeast(1f),
                        details = "Ventricular Trigeminy (Recurring 2:1 sinus-to-PVC pattern)",
                        sampleStartIndex = peaks[idxT],
                        sampleEndIndex = peaks[idxT + 5]
                    )
                )
                idxT += 6
            } else {
                idxT++
            }
        }

        // 2f. True Sinus Pauses (strictly gated against strap skin contact loss / artifacts!)
        var pauseCount = 0
        for (idx in 1 until n) {
            if (rr[idx] >= PAUSE_MS &&
                labels[idx] != BeatType.ARTIFACT &&
                labels[idx - 1] != BeatType.ARTIFACT &&
                !hasGapBetweenSamples(peaks[idx - 1], peaks[idx]) &&
                !qualityAnalysis.hasLeadOffBetween(peaks[idx - 1], peaks[idx])
            ) {
                pauseCount++
                val pauseStart = sampleTimeMs(peaks[idx - 1])
                val pauseEnd = sampleTimeMs(peaks[idx])
                events.add(
                    RhythmEvent(
                        id = "ev_pause_${peaks[idx]}",
                        type = RhythmEventType.PAUSE,
                        startTimestampMs = pauseStart,
                        endTimestampMs = pauseEnd,
                        durationSeconds = rr[idx] / 1000f,
                        details = String.format(Locale.US, "Sinus pause / arrest of %.2f seconds (verified skin contact)", rr[idx] / 1000f),
                        sampleStartIndex = peaks[idx - 1],
                        sampleEndIndex = peaks[idx]
                    )
                )
            }
        }

        // 2g. Severe Bradycardia (>= 4 consecutive clean beats <= 40 BPM)
        var brIdx = 1
        while (brIdx < n) {
            if (labels[brIdx] != BeatType.ARTIFACT && rr[brIdx] >= BRADY_MIN_RR_MS && rr[brIdx] < PAUSE_MS) {
                var endBr = brIdx
                while (endBr + 1 < n && labels[endBr + 1] != BeatType.ARTIFACT && rr[endBr + 1] >= BRADY_MIN_RR_MS && rr[endBr + 1] < PAUSE_MS &&
                    !hasGapBetweenSamples(peaks[endBr], peaks[endBr + 1])
                ) {
                    endBr++
                }
                if (endBr - brIdx + 1 >= 4) {
                    val meanRrBr = (brIdx..endBr).map { rr[it] }.average().toFloat()
                    val bpm = if (meanRrBr > 0f) (60000f / meanRrBr).roundToInt() else 35
                    val brStart = sampleTimeMs(peaks[brIdx])
                    val brEnd = sampleTimeMs(peaks[endBr])
                    events.add(
                        RhythmEvent(
                            id = "ev_brady_${peaks[brIdx]}",
                            type = RhythmEventType.BRADYCARDIA,
                            startTimestampMs = brStart,
                            endTimestampMs = brEnd,
                            durationSeconds = ((brEnd - brStart) / 1000f).coerceAtLeast(1f),
                            details = "Severe Bradycardia (${endBr - brIdx + 1} beats @ ~$bpm bpm)",
                            sampleStartIndex = peaks[brIdx],
                            sampleEndIndex = peaks[endBr]
                        )
                    )
                }
                brIdx = endBr + 1
            } else {
                brIdx++
            }
        }

        // 2h. Dedicated ST Segment Analysis (SEPARATE from arrhythmia events! Measured only on clean NORMAL beats)
        val stEvents = ArrayList<RhythmEvent>()
        val stHistory = ArrayList<StSegmentPoint>(n)
        var stElevStart = -1
        var stDepStart = -1

        for (idx in 0 until n) {
            val isCleanNormal = labels[idx] == BeatType.NORMAL && qualityAnalysis.isSampleClean(peaks[idx])
            val ts = sampleTimeMs(peaks[idx])
            val brokeByGap = idx > 0 && hasGapBetweenSamples(peaks[idx - 1], peaks[idx])
            if (isCleanNormal) {
                stHistory.add(
                    StSegmentPoint(
                        timestampMs = ts,
                        stLevelUv = stDev[idx] * 1000f,
                        st80LevelUv = st80Dev[idx] * 1000f
                    )
                )
            }

            if (!brokeByGap && isCleanNormal && stDev[idx] >= ST_ELEV_THRESH_MV && st80Dev[idx] >= ST_ELEV_THRESH_MV * 0.8f) {
                if (stElevStart < 0) stElevStart = idx
            } else {
                if (stElevStart >= 0 && idx - stElevStart >= 5) {
                    val startMs = sampleTimeMs(peaks[stElevStart])
                    val endMs = sampleTimeMs(peaks[idx - 1])
                    val avgSt = (stElevStart until idx).map { stDev[it] }.average().toFloat()
                    stEvents.add(
                        RhythmEvent(
                            id = "st_elev_${peaks[stElevStart]}",
                            type = RhythmEventType.ST_ELEVATION,
                            startTimestampMs = startMs,
                            endTimestampMs = endMs,
                            durationSeconds = ((endMs - startMs) / 1000f).coerceAtLeast(1f),
                            details = String.format(Locale.US, "Sustained ST Elevation (+%.0f uV / +%.1f mm at J+60ms)", avgSt * 1000f, avgSt * 10f),
                            sampleStartIndex = peaks[stElevStart],
                            sampleEndIndex = peaks[idx - 1]
                        )
                    )
                }
                stElevStart = if (brokeByGap && isCleanNormal && stDev[idx] >= ST_ELEV_THRESH_MV && st80Dev[idx] >= ST_ELEV_THRESH_MV * 0.8f) idx else -1
            }

            if (!brokeByGap && isCleanNormal && stDev[idx] <= ST_DEP_THRESH_MV && st80Dev[idx] <= ST_DEP_THRESH_MV * 0.8f) {
                if (stDepStart < 0) stDepStart = idx
            } else {
                if (stDepStart >= 0 && idx - stDepStart >= 5) {
                    val startMs = sampleTimeMs(peaks[stDepStart])
                    val endMs = sampleTimeMs(peaks[idx - 1])
                    val avgSt = (stDepStart until idx).map { stDev[it] }.average().toFloat()
                    stEvents.add(
                        RhythmEvent(
                            id = "st_dep_${peaks[stDepStart]}",
                            type = RhythmEventType.ST_DEPRESSION,
                            startTimestampMs = startMs,
                            endTimestampMs = endMs,
                            durationSeconds = ((endMs - startMs) / 1000f).coerceAtLeast(1f),
                            details = String.format(Locale.US, "Sustained ST Depression (%.0f uV / %.1f mm at J+60ms)", avgSt * 1000f, avgSt * 10f),
                            sampleStartIndex = peaks[stDepStart],
                            sampleEndIndex = peaks[idx - 1]
                        )
                    )
                }
                stDepStart = if (brokeByGap && isCleanNormal && stDev[idx] <= ST_DEP_THRESH_MV && st80Dev[idx] <= ST_DEP_THRESH_MV * 0.8f) idx else -1
            }
        }

        // 2i. Scan AFib: rolling RR irregularity (>= 30s) over clean beats (rejects artifacts & pauses)
        var afibCount = 0
        var inAfib = false
        var afibStartIdx = 0
        for (idx in 6 until n) {
            val windowSlice = (idx - 5)..idx
            val allCleanNarrow = windowSlice.all {
                labels[it] != BeatType.ARTIFACT && labels[it] != BeatType.VEB && rr[it] in 260f..1400f
            }
            val isIrregular = if (allCleanNarrow) {
                var sumR = 0f
                for (k in windowSlice) sumR += rr[k]
                val meanR = sumR / 6f
                var sq = 0f
                for (k in (idx - 4)..idx) {
                    val d = rr[k] - rr[k - 1]
                    sq += d * d
                }
                val rmssd = sqrt(sq / 5f)
                val irregIndex = if (meanR > 0f) rmssd / meanR else 0f
                irregIndex > AFIB_IRREG_THRESH
            } else {
                false
            }

            if (isIrregular && !inAfib) {
                inAfib = true
                afibStartIdx = idx - 5
            } else if (!isIrregular && inAfib) {
                inAfib = false
                val afibStartMs = sampleTimeMs(peaks[afibStartIdx])
                val afibEndMs = sampleTimeMs(peaks[idx])
                val durMs = (afibEndMs - afibStartMs).coerceAtLeast(0L)
                if (durMs >= AFIB_MIN_MS && !hasGapBetweenSamples(peaks[afibStartIdx], peaks[idx])) {
                    afibCount++
                    events.add(
                        RhythmEvent(
                            id = "ev_afib_${peaks[afibStartIdx]}",
                            type = RhythmEventType.AFIB_SUSPECT,
                            startTimestampMs = afibStartMs,
                            endTimestampMs = afibEndMs,
                            durationSeconds = durMs / 1000f,
                            details = "Sustained irregular RR pattern suggestive of Atrial Fibrillation (${durMs / 1000}s)",
                            sampleStartIndex = peaks[afibStartIdx],
                            sampleEndIndex = peaks[idx]
                        )
                    )
                }
            }
        }

        if (inAfib) {
            val afibStartMs = sampleTimeMs(peaks[afibStartIdx])
            val afibEndMs = sampleTimeMs(peaks[n - 1])
            val durMs = (afibEndMs - afibStartMs).coerceAtLeast(0L)
            if (durMs >= AFIB_MIN_MS && !hasGapBetweenSamples(peaks[afibStartIdx], peaks[n - 1])) {
                afibCount++
                events.add(
                    RhythmEvent(
                        id = "ev_afib_${peaks[afibStartIdx]}",
                        type = RhythmEventType.AFIB_SUSPECT,
                        startTimestampMs = afibStartMs,
                        endTimestampMs = afibEndMs,
                        durationSeconds = durMs / 1000f,
                        details = "Sustained irregular RR pattern suggestive of Atrial Fibrillation (${durMs / 1000}s)",
                        sampleStartIndex = peaks[afibStartIdx],
                        sampleEndIndex = peaks[n - 1]
                    )
                )
            }
        }

        val annotations = ArrayList<BeatAnnotation>(n)
        var svebCount = 0
        var vebCount = 0

        for (idx in 0 until n) {
            if (labels[idx] == BeatType.SVEB) svebCount++
            if (labels[idx] == BeatType.VEB) vebCount++

            annotations.add(
                BeatAnnotation(
                    sampleIndex = peaks[idx],
                    timestampMs = sampleTimeMs(peaks[idx]),
                    beatType = labels[idx],
                    rrIntervalMs = rr[idx],
                    qrsWidthMs = qrsWidth[idx],
                    stElevationMv = stDev[idx],
                    rAmplitudeMv = rAmp[idx],
                    isCouplet = isCouplet[idx],
                    isTriplet = isTriplet[idx],
                    isBigeminy = isBigeminy[idx],
                    isTrigeminy = isTrigeminy[idx]
                )
            )
        }

        return ClassificationResult(
            annotations = annotations,
            events = events.sortedBy { it.startTimestampMs },
            stEvents = stEvents.sortedBy { it.startTimestampMs },
            stHistory = stHistory,
            signalQuality = qualityAnalysis.status,
            svebCount = svebCount,
            vebCount = vebCount,
            coupletCount = couplets,
            tripletCount = triplets,
            nsvtCount = nsvtCount,
            vtCount = vtCount,
            nsSvtCount = nsSvtCount,
            svtCount = svtCount,
            pauseCount = pauseCount,
            afibCount = afibCount
        )
    }

    /**
     * Extracts real 6-second ECG Lead II/Chest snapshots for every classified RhythmEvent.
     */
    fun extractLeadSnapshots(
        events: List<RhythmEvent>,
        annotations: List<BeatAnnotation>,
        signal: FloatArray,
        fs: Float,
        startTimestampMs: Long,
        windowDurationSeconds: Float = 6.0f,
        sampleTimestampsMs: LongArray? = null
    ): List<ArrhythmiaSnapshot> {
        if (events.isEmpty() || signal.isEmpty() || fs <= 0f) return emptyList()
        val windowSamples = (windowDurationSeconds * fs).toInt().coerceAtLeast(130)
        val halfWin = windowSamples / 2
        val hasRealTs = sampleTimestampsMs != null && sampleTimestampsMs.size == signal.size

        return events.map { ev ->
            val centerIdx = ((ev.sampleStartIndex + ev.sampleEndIndex) / 2).coerceIn(0, signal.size - 1)
            var sliceStart = centerIdx - halfWin
            var sliceEnd = sliceStart + windowSamples
            if (sliceStart < 0) {
                sliceStart = 0
                sliceEnd = windowSamples.coerceAtMost(signal.size)
            }
            if (sliceEnd > signal.size) {
                sliceEnd = signal.size
                sliceStart = (sliceEnd - windowSamples).coerceAtLeast(0)
            }

            val snippet = signal.copyOfRange(sliceStart, sliceEnd)
            val windowStartMs = if (hasRealTs) {
                sampleTimestampsMs!![sliceStart.coerceIn(0, signal.size - 1)]
            } else {
                startTimestampMs + ((sliceStart / fs) * 1000f).toLong()
            }
            val windowEndMs = if (hasRealTs) {
                sampleTimestampsMs!![(sliceEnd - 1).coerceIn(0, signal.size - 1)]
            } else {
                startTimestampMs + ((sliceEnd / fs) * 1000f).toLong()
            }
            val markers = annotations.filter { it.timestampMs in windowStartMs..windowEndMs }

            val targetAnnIdx = annotations.indexOfFirst { it.sampleIndex >= ev.sampleStartIndex }
            val targetAnn = if (targetAnnIdx >= 0) annotations[targetAnnIdx] else null
            val nextAnn = if (targetAnnIdx >= 0 && targetAnnIdx + 1 < annotations.size) annotations[targetAnnIdx + 1] else null

            val hrBpm = if (targetAnn != null && targetAnn.rrIntervalMs > 0f) {
                (60000f / targetAnn.rrIntervalMs).roundToInt().coerceIn(25, 280)
            } else 0

            val validSinusRrs = annotations.filter { it.beatType == BeatType.NORMAL && it.rrIntervalMs in 350f..1800f }
                .map { it.rrIntervalMs }
            val avgRr = if (validSinusRrs.isNotEmpty()) validSinusRrs.average().toFloat() else 800f
            val couplingPct = if (targetAnn != null && targetAnn.rrIntervalMs > 0f && avgRr > 0f) {
                ((targetAnn.rrIntervalMs / avgRr) * 100f).roundToInt()
            } else 100

            ArrhythmiaSnapshot(
                id = ev.id,
                type = ev.type,
                title = ev.type.title,
                details = ev.details,
                eventTimestampMs = ev.startTimestampMs,
                endTimestampMs = ev.endTimestampMs,
                durationSeconds = ev.durationSeconds,
                windowStartMs = windowStartMs,
                sampleRateHz = fs,
                leadSamplesMv = snippet,
                beatMarkersInSnippet = markers,
                heartRateBpm = hrBpm,
                qrsWidthMs = targetAnn?.qrsWidthMs ?: 0f,
                rrIntervalMs = targetAnn?.rrIntervalMs ?: 0f,
                couplingRatioPercent = couplingPct,
                compensatoryPauseMs = nextAnn?.rrIntervalMs ?: 0f
            )
        }
    }

    private fun hasLocalSpikeArtifact(signal: FloatArray, peakIdx: Int, fs: Float): Boolean {
        val lo = (peakIdx - (0.04f * fs).toInt()).coerceAtLeast(1)
        val hi = (peakIdx + (0.04f * fs).toInt()).coerceAtMost(signal.size - 1)
        for (k in lo..hi) {
            if (!signal[k].isFinite() || abs(signal[k] - signal[k - 1]) > 1.8f) return true
        }
        return false
    }

    /**
     * Estimates the true underlying sinus PP interval prior to beat [beatIdx], staying invariant
     * during ventricular bigeminy/trigeminy by excluding post-ectopic compensatory pauses and
     * incorporating paired `(RR_ectopic + RR_pause) / 2` cycle averages when needed.
     */
    private fun estimateUnderlyingSinusRr(
        beatIdx: Int,
        rr: FloatArray,
        labels: Array<BeatType>,
        features: Array<MorphologyAnalyzer.BeatMorphFeatures?>,
        globalSinusRr: Float
    ): Float {
        val startK = (beatIdx - 12).coerceAtLeast(1)
        val pureSinus = ArrayList<Float>(12)
        val pairedCycles = ArrayList<Float>(6)

        for (k in startK until beatIdx) {
            if (rr[k] in 350f..1800f &&
                labels[k] == BeatType.NORMAL &&
                labels[k - 1] == BeatType.NORMAL
            ) {
                pureSinus.add(rr[k])
            }
            if (k + 1 < beatIdx &&
                (labels[k] == BeatType.VEB || labels[k] == BeatType.SVEB) &&
                labels[k - 1] == BeatType.NORMAL &&
                labels[k + 1] == BeatType.NORMAL
            ) {
                val halfPair = (rr[k] + rr[k + 1]) * 0.5f
                if (halfPair in 380f..1650f) {
                    pairedCycles.add(halfPair)
                }
            }
        }

        if (pureSinus.size >= 2) {
            pureSinus.sort()
            return pureSinus[pureSinus.size / 2]
        }
        if (pairedCycles.isNotEmpty()) {
            val combined = ArrayList<Float>(pureSinus.size + pairedCycles.size)
            combined.addAll(pureSinus)
            combined.addAll(pairedCycles)
            combined.sort()
            return combined[combined.size / 2]
        }
        val dominantPrev = (startK until beatIdx)
            .filter { rr[it] in 350f..1800f && features[it]?.matchesDominantCluster == true }
            .map { rr[it] }
            .sorted()
        if (dominantPrev.size >= 2) {
            return dominantPrev[dominantPrev.size / 2]
        }
        return globalSinusRr
    }

    private fun findPreviousSinusRr(
        beatIdx: Int,
        rr: FloatArray,
        labels: Array<BeatType>,
        fallback: Float
    ): Float {
        for (k in (beatIdx - 1) downTo (beatIdx - 6).coerceAtLeast(1)) {
            if (labels[k] == BeatType.NORMAL && labels[k - 1] == BeatType.NORMAL && rr[k] in 350f..1800f) {
                return rr[k]
            }
        }
        return fallback
    }

    private fun estimateRsaTrendRr(
        beatIdx: Int,
        rr: FloatArray,
        labels: Array<BeatType>,
        fallback: Float
    ): Float {
        if (beatIdx >= 3 &&
            labels[beatIdx - 1] == BeatType.NORMAL &&
            labels[beatIdx - 2] == BeatType.NORMAL &&
            labels[beatIdx - 3] == BeatType.NORMAL &&
            rr[beatIdx - 1] in 350f..1800f &&
            rr[beatIdx - 2] in 350f..1800f
        ) {
            val slope = (rr[beatIdx - 1] - rr[beatIdx - 2]).coerceIn(-120f, 120f)
            return (rr[beatIdx - 1] + 0.65f * slope).coerceIn(350f, 1800f)
        }
        return findPreviousSinusRr(beatIdx, rr, labels, fallback)
    }
}
