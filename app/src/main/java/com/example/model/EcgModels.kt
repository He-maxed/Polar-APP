package com.example.model

enum class BeatType(val label: String, val code: String) {
    NORMAL("Normal", "N"),
    VEB("Ventricular Ectopic Beat (PVC)", "VEB"),
    SVEB("Supraventricular Ectopic Beat (PAC)", "SVEB"),
    LOW_CONFIDENCE("Low Confidence Beat", "LC"),
    ARTIFACT("Motion / Lead Artifact", "ART")
}

enum class SignalQualityState(val label: String) {
    GOOD_CONTACT("Skin Contact OK"),
    MOTION_ARTIFACT("Motion / EMG Artifact"),
    POOR_SKIN_CONTACT("Strap Contact Lost"),
    UNKNOWN("Waiting for H10")
}

data class SignalQualityEvent(
    val state: SignalQualityState,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val durationSeconds: Float,
    val details: String
)

data class TimeGap(
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val reason: String = "BLE_DROPOUT"
) {
    val durationMs: Long
        get() = (endTimestampMs - startTimestampMs).coerceAtLeast(0L)
}

data class SignalQualityStatus(
    val state: SignalQualityState = SignalQualityState.UNKNOWN,
    val cleanSignalPercent: Float = 0f,
    val leadOffEpisodes: Int = 0,
    val artifactEpisodes: Int = 0,
    val bleContactDetected: Boolean? = null,
    val noiseLevelPercent: Int = 0
)

data class StSegmentPoint(
    val timestampMs: Long,
    val stLevelUv: Float,
    val st80LevelUv: Float
)

data class BeatAnnotation(
    val sampleIndex: Int,
    val timestampMs: Long,
    val beatType: BeatType,
    val rrIntervalMs: Float,
    val qrsWidthMs: Float,
    val stElevationMv: Float, // ST J+60 / J+80 level in millivolts (1 mm = 0.1 mV)
    val rAmplitudeMv: Float,
    val isCouplet: Boolean = false,
    val isTriplet: Boolean = false,
    val isBigeminy: Boolean = false,
    val isTrigeminy: Boolean = false
)

enum class RhythmEventType(
    val title: String,
    val colorHex: Long,
    val isArrhythmia: Boolean = true
) {
    PVC_ISOLATED("PVC (Ventricular Ectopic)", 0xFFFF3B30, true),
    PAC_ISOLATED("PAC (Atrial Ectopic)", 0xFFFFA000, true),
    VEB_COUPLET("PVC Couplet", 0xFFFF3B30, true),
    VEB_TRIPLET("PVC Triplet", 0xFFFF2D55, true),
    NSVT("NSVT (Non-Sustained VT)", 0xFFFF5722, true),
    VEB_RUN("VT (Sustained VT >=30s)", 0xFFD50000, true),
    AIVR("Idioventricular Rhythm (AIVR)", 0xFFFF7A45, true),
    SVEB_RUN("Atrial / PAC Run", 0xFFB48CFF, true),
    BIGEMINY("Ventricular Bigeminy", 0xFFFF9500, true),
    TRIGEMINY("Ventricular Trigeminy", 0xFFFFCC00, true),
    AFIB_SUSPECT("Atrial Fibrillation (Irregular)", 0xFFFF2D7A, true),
    PAUSE("Sinus Pause / Arrest", 0xFF8E8E93, true),
    BRADYCARDIA("Severe Bradycardia", 0xFF34C759, true),
    NS_SVT("Non-Sustained SVT (<30s)", 0xFFFF9F0A, true),
    TACHYCARDIA("Sustained SVT (>=30s)", 0xFFE65100, true),
    ST_DEPRESSION("ST Depression", 0xFF007AFF, false),
    ST_ELEVATION("ST Elevation", 0xFF5856D6, false),
    SYMPTOM_EVENT("Patient Symptom", 0xFF00897B, false)
}

data class RhythmEvent(
    val id: String,
    val type: RhythmEventType,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val durationSeconds: Float,
    val details: String,
    val sampleStartIndex: Int,
    val sampleEndIndex: Int,
    val motionArtifactScore: Int = 0 // 0 - 100
)

/**
 * Captured clinical arrhythmia event paired with its real ECG lead waveform snippet
 * so PVC, PAC, SVT, NSVT, NS-SVT, and VT events can be inspected & exported to PDF.
 */
data class ArrhythmiaSnapshot(
    val id: String,
    val type: RhythmEventType,
    val title: String,
    val details: String,
    val eventTimestampMs: Long,
    val endTimestampMs: Long,
    val durationSeconds: Float,
    val windowStartMs: Long,
    val sampleRateHz: Float,
    val leadSamplesMv: FloatArray,
    val beatMarkersInSnippet: List<BeatAnnotation>,
    val heartRateBpm: Int,
    val qrsWidthMs: Float,
    val rrIntervalMs: Float,
    val couplingRatioPercent: Int,
    val compensatoryPauseMs: Float,
    val leadLabel: String = "Lead II / Polar H10 Chest"
)

/**
 * Dedicated patient-reported symptom marker kept strictly separate from
 * automated arrhythmia types (PAC/PVC/SVT/VT) so symptoms never affect ectopy counts.
 */
data class SymptomEntry(
    val id: Long = 0L,
    val sessionId: String,
    val timestampMs: Long,
    val markedAtMs: Long = timestampMs,
    val tag: String = "Marked Symptom",
    val notes: String = "",
    val severity: String = "",
    val heartRateBpm: Int = 0,
    val windowStartMs: Long = 0L,
    val sampleRateHz: Float = 130f,
    val leadSamplesMv: FloatArray = FloatArray(0),
    val beatMarkersInSnippet: List<BeatAnnotation> = emptyList()
) {
    val isBackDated: Boolean
        get() = markedAtMs > 0L && (markedAtMs - timestampMs) >= 60_000L

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SymptomEntry) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            timestampMs == other.timestampMs &&
            markedAtMs == other.markedAtMs &&
            tag == other.tag &&
            notes == other.notes &&
            severity == other.severity &&
            heartRateBpm == other.heartRateBpm &&
            windowStartMs == other.windowStartMs &&
            sampleRateHz == other.sampleRateHz &&
            leadSamplesMv.contentEquals(other.leadSamplesMv) &&
            beatMarkersInSnippet == other.beatMarkersInSnippet
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + markedAtMs.hashCode()
        result = 31 * result + tag.hashCode()
        result = 31 * result + notes.hashCode()
        result = 31 * result + severity.hashCode()
        result = 31 * result + heartRateBpm
        result = 31 * result + windowStartMs.hashCode()
        result = 31 * result + sampleRateHz.hashCode()
        result = 31 * result + leadSamplesMv.contentHashCode()
        result = 31 * result + beatMarkersInSnippet.hashCode()
        return result
    }
}

data class HourlyHolterStat(
    val intervalLabel: String,
    val startMs: Long,
    val endMs: Long,
    val totalBeats: Int,
    val minHr: Int,
    val meanHr: Int,
    val maxHr: Int,
    val pvcCount: Int,
    val pacCount: Int,
    val svtCount: Int,
    val pauseCount: Int
)

data class HolterReportSummary(
    val sessionTitle: String,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val durationSeconds: Long,
    val sampleRateHz: Float,
    val totalBeats: Int,
    val minHrBpm: Int,
    val minHrTimeMs: Long,
    val meanHrBpm: Int,
    val maxHrBpm: Int,
    val maxHrTimeMs: Long,
    val pvcTotal: Int,
    val pvcBurdenPercent: Float,
    val pvcCouplets: Int,
    val pvcTriplets: Int,
    val vtRuns: Int,
    val nsvtEpisodes: Int = 0,
    val bigeminyEpisodes: Int,
    val trigeminyEpisodes: Int,
    val pacTotal: Int,
    val pacBurdenPercent: Float,
    val atrialRuns: Int,
    val svtEpisodes: Int,
    val nsSvtEpisodes: Int = 0,
    val svtFastestBpm: Int,
    val svtLongestSec: Float,
    val afibEpisodes: Int,
    val pauseCount: Int,
    val longestPauseMs: Float,
    val bradycardiaEpisodes: Int,
    val stElevationEpisodes: Int,
    val stDepressionEpisodes: Int,
    val extrapolationPer24h: Int,
    val waveAnalysis: WaveAnalysisResult?,
    val hrvResult: HrvResult?,
    val hourlyStats: List<HourlyHolterStat>,
    val hrHistory: List<Pair<Long, Int>>,
    val stHistory: List<StSegmentPoint> = emptyList(),
    val stEvents: List<RhythmEvent> = emptyList(),
    val cleanSignalPercent: Float = 0f,
    val leadOffEpisodes: Int = 0,
    val artifactEpisodes: Int = 0,
    val recordedDurationSeconds: Long = durationSeconds,
    val analyzableDurationSeconds: Long = durationSeconds,
    val totalGapDurationMs: Long = 0L,
    val gapCount: Int = 0,
    val keySnapshots: List<ArrhythmiaSnapshot>,
    val clinicalFindings: List<String>,
    val symptoms: List<SymptomEntry> = emptyList()
)

data class FiducialPoint(
    val pOnset: Int = -1,
    val pPeak: Int = -1,
    val pOffset: Int = -1,
    val qPeak: Int = -1,
    val rPeak: Int = -1,
    val sPeak: Int = -1,
    val tPeak: Int = -1,
    val tOffset: Int = -1
)

data class WaveAnalysisItem(
    val name: String,
    val normalRange: String,
    val meanValue: String,
    val percentInNormal: Int,
    val isWarning: Boolean,
    val description: String
)

data class WaveAnalysisResult(
    val qrsDurationMs: Float,
    val prIntervalMs: Float,
    val qtIntervalMs: Float,
    val qtcBazettMs: Float,
    val stLevelMicrovolts: Float,
    val st80Microvolts: Float,
    val rAmplitudeMicrovolts: Float,
    val pWaveDurationMs: Float,
    val items: List<WaveAnalysisItem>,
    val averageMorphology: FloatArray, // normalized representative P-Q-R-S-T complex
    val sampleBeats: List<FloatArray> // superimposed raw beat windows
)

data class HrvResult(
    val rmssdMs: Float,
    val sdnnMs: Float,
    val meanRrMs: Float,
    val averageHrBpm: Float,
    val pnn50Percent: Float,
    val lnRmssd: Float,
    val averageRespiratoryRateBpm: Float,
    val respirationTimeSeries: List<Pair<Long, Float>> // (timestamp, breathsPerMin)
)

data class PhysicalActivityData(
    val steps: Int,
    val distanceMeters: Int,
    val currentVelocityKmh: Float,
    val averageCadenceRpm: Int,
    val velocityTimeSeries: List<Pair<Long, Float>>,
    val cadenceTimeSeries: List<Pair<Long, Float>>,
    val extrasystoleRestPercent: Int,
    val extrasystoleRecoveryPercent: Int,
    val extrasystoleAerobicPercent: Int = 0
)

data class EcgSample(
    val timestampMs: Long,
    val microvolts: Float,
    val filteredMv: Float
)

data class AccSample(
    val timestampMs: Long,
    val xMg: Int,
    val yMg: Int,
    val zMg: Int
) {
    val magnitudeG: Float
        get() {
            val x = xMg / 1000f
            val y = yMg / 1000f
            val z = zMg / 1000f
            return kotlin.math.sqrt(x * x + y * y + z * z)
        }
}

data class HrLogSample(
    val timestampMs: Long,
    val heartRateBpm: Int,
    val skinContact: Boolean? = null
)
