package com.example.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ble.BleConnectionState
import com.example.ble.HolterSessionRecorder
import com.example.ble.PolarH10BleService
import com.example.data.AppDatabase
import com.example.data.DetectionLogEntity
import com.example.data.EcgRepository
import com.example.data.FalsePositiveMarkEntity
import com.example.data.BeatRecordEntity
import com.example.data.GapRecordEntity
import com.example.data.EdfExporter
import com.example.data.HolterChunkCodec
import com.example.data.HolterDataExporter
import com.example.data.RecordingSessionEntity
import com.example.data.SymptomEntryEntity
import com.example.dsp.ActivityProcessor
import com.example.dsp.BeatClassifier
import com.example.dsp.GuidedBreathingEngine
import com.example.dsp.HeartRateRecoveryTracker
import com.example.dsp.HolterReportBuilder
import com.example.dsp.HrrStage
import com.example.dsp.HrrState
import com.example.dsp.HrvCalculator
import com.example.dsp.LiveBreathingHrvStats
import com.example.dsp.LongTermTrendsCalculator
import com.example.dsp.LongTermTrendsSummary
import com.example.dsp.PreRecordingCheckResult
import com.example.dsp.PreRecordingSignalCheck
import com.example.dsp.QrsDetector
import com.example.dsp.SleepSummary
import com.example.dsp.SleepSummaryAnalyzer
import com.example.dsp.TrendGrouping
import com.example.dsp.WaveAnalyzer
import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.FalsePositiveMatcher
import com.example.model.HolterReportSummary
import com.example.model.HourlyHolterStat
import com.example.model.HrLogSample
import com.example.model.HrvResult
import com.example.model.PhysicalActivityData
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
import com.example.model.SymptomEntry
import com.example.model.TimeGap
import com.example.model.WaveAnalysisResult
import com.example.report.HolterPdfExporter
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

enum class AnalysisSourceMode(val label: String) {
    CURRENT_SESSION("Current Session"),
    SAVED_RECORDING("Saved Recording")
}

enum class AppTab(val title: String) {
    LIVE_OSCILLOSCOPE("Monitor"),
    PERIODIC("Review"),
    ECG_STRIP("Strip Review"),
    HOLTER_REPORT("Holter Report"),
    ARRHYTHMIA_SNAPSHOTS("Snapshots"),
    SAVED_RECORDINGS("Recordings"),
    HRV("HRV & EDR"),
    ACTIVITY("Activity"),
    WAVES("Waves")
}

data class DetailedEcgViewState(
    val currentCoupletIndex: Int = 0,
    val totalCouplets: Int = 0,
    val windowDurationSeconds: Float = 6.0f,
    val isSixRowMode: Boolean = false,
    val centerTimeMs: Long = 0L,
    val sessionStartTimeMs: Long = 0L,
    val sessionEndTimeMs: Long = 0L,
    val gainMmPerMv: Float = 10.0f,
    val verticalOffsetMv: Float = 0.0f,
    val baselineCorrectionEnabled: Boolean = true,
    val showBeatMarkers: Boolean = true,
    val currentEventDescription: String = "N/A",
    val hrChartZoomMinutes: Int = 60
) {
    val windowStartMs: Long
        get() {
            val effectiveDur = if (isSixRowMode) 60f else windowDurationSeconds
            val halfWin = (effectiveDur * 500f).toLong()
            val start = centerTimeMs - halfWin
            return if (sessionStartTimeMs > 0) start.coerceAtLeast(sessionStartTimeMs) else start
        }
    val windowEndMs: Long
        get() {
            val effectiveDur = if (isSixRowMode) 60f else windowDurationSeconds
            val halfWin = (effectiveDur * 500f).toLong()
            val end = centerTimeMs + halfWin
            return if (sessionEndTimeMs > 0) end.coerceAtMost(sessionEndTimeMs) else end
        }
}

/**
 * Thin presentation ViewModel that observes state from PolarH10BleService and Room,
 * and dispatches Start/Stop/Connect/Disconnect commands to the foreground service.
 * Holds NO BLE drivers and NO unbounded sample ArrayLists (bounded <= 60 s in memory).
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val vmExceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Recovered from background coroutine error: ${t.message}", t)
    }

    private val db = AppDatabase.getDatabase(application)
    val ecgRepository = EcgRepository.from(db)

    // ---- Observed directly from PolarH10BleService (ViewModel does NOT own BLE or recording) ----
    val connectionState: StateFlow<BleConnectionState> = PolarH10BleService.connectionState
    val batteryLevel: StateFlow<Int> = PolarH10BleService.batteryLevel
    val currentHeartRate: StateFlow<Int> = PolarH10BleService.currentHeartRate
    val bleSkinContactStatus: StateFlow<Boolean?> = PolarH10BleService.skinContactStatus
    val isRecording: StateFlow<Boolean> = PolarH10BleService.isRecording
    val recordingDurationSeconds: StateFlow<Long> = PolarH10BleService.recordingDurationSeconds
    val liveOscilloscopeBuffer: StateFlow<FloatArray> = PolarH10BleService.liveEcgBuffer
    val isLivePaused: StateFlow<Boolean> = PolarH10BleService.isLivePaused
    val liveSnapshots: StateFlow<List<ArrhythmiaSnapshot>> = PolarH10BleService.liveSnapshots
    val liveRhythmEvents: StateFlow<List<RhythmEvent>> = PolarH10BleService.liveRhythmEvents

    val savedSessions: StateFlow<List<RecordingSessionEntity>> = ecgRepository.allSessions
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Navigation
    private val _selectedTab = MutableStateFlow(AppTab.LIVE_OSCILLOSCOPE)
    val selectedTab: StateFlow<AppTab> = _selectedTab.asStateFlow()

    // Analysis summary state (always computed on bounded <= 60 s windows or persisted Room metadata)
    private val _svebCount = MutableStateFlow(0)
    val svebCount: StateFlow<Int> = _svebCount.asStateFlow()

    private val _vebCount = MutableStateFlow(0)
    val vebCount: StateFlow<Int> = _vebCount.asStateFlow()

    private val _totalExtrasystoles = MutableStateFlow(0)
    val totalExtrasystoles: StateFlow<Int> = _totalExtrasystoles.asStateFlow()

    private val _extrapolationPerDay = MutableStateFlow(0)
    val extrapolationPerDay: StateFlow<Int> = _extrapolationPerDay.asStateFlow()

    private val _sessionTimestamp = MutableStateFlow("N/A")
    val sessionTimestamp: StateFlow<String> = _sessionTimestamp.asStateFlow()

    private val _sessionDurationText = MutableStateFlow("-")
    val sessionDurationText: StateFlow<String> = _sessionDurationText.asStateFlow()

    // Strip Reviewer state (loads only the visible <= 60 s window from Room chunks)
    private val _detailViewState = MutableStateFlow(DetailedEcgViewState())
    val detailViewState: StateFlow<DetailedEcgViewState> = _detailViewState.asStateFlow()

    val windowSignal = MutableStateFlow(FloatArray(0))
    val windowAnnotations = MutableStateFlow<List<BeatAnnotation>>(emptyList())
    val windowTimestamps = MutableStateFlow(LongArray(0))
    val windowGaps = MutableStateFlow<List<GapRecordEntity>>(emptyList())

    // Bounded <= 60 s preview signal for fallbacks (never full 24-48 h session!)
    val fullSignalRaw = MutableStateFlow(FloatArray(0))
    val fullSignalCorrected = MutableStateFlow(FloatArray(0))
    val beatAnnotations = MutableStateFlow<List<BeatAnnotation>>(emptyList())
    val rhythmEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())

    private val _capturedArrhythmias = MutableStateFlow<List<ArrhythmiaSnapshot>>(emptyList())
    val capturedArrhythmias: StateFlow<List<ArrhythmiaSnapshot>> = _capturedArrhythmias.asStateFlow()

    private val _falsePositives = MutableStateFlow<List<FalsePositiveMarkEntity>>(emptyList())
    val falsePositives: StateFlow<List<FalsePositiveMarkEntity>> = _falsePositives.asStateFlow()

    private val _holterReport = MutableStateFlow<HolterReportSummary?>(null)
    val holterReport: StateFlow<HolterReportSummary?> = _holterReport.asStateFlow()

    private val _symptoms = MutableStateFlow<List<SymptomEntry>>(emptyList())
    val symptoms: StateFlow<List<SymptomEntry>> = _symptoms.asStateFlow()

    private val _lastMarkedSymptom = MutableStateFlow<SymptomEntry?>(null)
    val lastMarkedSymptom: StateFlow<SymptomEntry?> = _lastMarkedSymptom.asStateFlow()

    private val _pdfExportStatus = MutableStateFlow<String?>(null)
    val pdfExportStatus: StateFlow<String?> = _pdfExportStatus.asStateFlow()

    private val _pendingSavePdfFile = MutableStateFlow<File?>(null)
    val pendingSavePdfFile: StateFlow<File?> = _pendingSavePdfFile.asStateFlow()

    private val _lastHolterExportFolder = MutableStateFlow<String?>(null)
    val lastHolterExportFolder: StateFlow<String?> = _lastHolterExportFolder.asStateFlow()

    private val _hrHistory = MutableStateFlow<List<Pair<Long, Int>>>(emptyList())
    val hrHistory: StateFlow<List<Pair<Long, Int>>> = _hrHistory.asStateFlow()

    private val _stHistory = MutableStateFlow<List<StSegmentPoint>>(emptyList())
    val stHistory: StateFlow<List<StSegmentPoint>> = _stHistory.asStateFlow()

    private val _stEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())
    val stEvents: StateFlow<List<RhythmEvent>> = _stEvents.asStateFlow()

    private val _signalQuality = MutableStateFlow(SignalQualityStatus())
    val signalQuality: StateFlow<SignalQualityStatus> = _signalQuality.asStateFlow()

    private val _waveAnalysis = MutableStateFlow<WaveAnalysisResult?>(null)
    val waveAnalysis: StateFlow<WaveAnalysisResult?> = _waveAnalysis.asStateFlow()

    private val _hrvResult = MutableStateFlow<HrvResult?>(null)
    val hrvResult: StateFlow<HrvResult?> = _hrvResult.asStateFlow()

    private val _activityData = MutableStateFlow<PhysicalActivityData?>(null)
    val activityData: StateFlow<PhysicalActivityData?> = _activityData.asStateFlow()

    // ---- v1.8.1 Feature State ----
    private val _trendGrouping = MutableStateFlow(TrendGrouping.DAY)
    val trendGrouping: StateFlow<TrendGrouping> = _trendGrouping.asStateFlow()

    private val _longTermTrends = MutableStateFlow(
        LongTermTrendsSummary(TrendGrouping.DAY, emptyList(), 0, 0, 0f, 0, 0)
    )
    val longTermTrends: StateFlow<LongTermTrendsSummary> = _longTermTrends.asStateFlow()

    private val _liveBreathingHrv = MutableStateFlow(LiveBreathingHrvStats(0f, 0, 0, 0))
    val liveBreathingHrv: StateFlow<LiveBreathingHrvStats> = _liveBreathingHrv.asStateFlow()

    private val _hrrState = MutableStateFlow(HrrState())
    val hrrState: StateFlow<HrrState> = _hrrState.asStateFlow()

    private val _sleepSummary = MutableStateFlow<SleepSummary?>(null)
    val sleepSummary: StateFlow<SleepSummary?> = _sleepSummary.asStateFlow()

    private val _preRecordingCheck = MutableStateFlow<PreRecordingCheckResult?>(null)
    val preRecordingCheck: StateFlow<PreRecordingCheckResult?> = _preRecordingCheck.asStateFlow()

    private var pendingEdfSession: RecordingSessionEntity? = null

    val analysisSourceMode = MutableStateFlow(AnalysisSourceMode.CURRENT_SESSION)
    private var loadedSavedSession: RecordingSessionEntity? = null

    init {
        // Relay service status messages (resumed, recovered, saved) to Snackbar
        viewModelScope.launch(Dispatchers.Main.immediate + vmExceptionHandler) {
            PolarH10BleService.serviceMessage.collect { msg ->
                if (msg != null) {
                    _pdfExportStatus.value = msg
                    PolarH10BleService.clearServiceMessage()
                }
            }
        }

        // Mirror live signal quality while viewing Current Session
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            PolarH10BleService.signalQuality.collect { q ->
                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                    _signalQuality.value = q
                }
            }
        }

        // Mirror bounded live HR history while viewing Current Session
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            PolarH10BleService.liveHrHistory.collect { hrs ->
                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION && hrs.isNotEmpty()) {
                    _hrHistory.value = hrs
                }
            }
        }

        // When the foreground service finishes completing a recording, refresh analysis view
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            var lastSeenId: String? = PolarH10BleService.lastCompletedSessionId.value
            PolarH10BleService.lastCompletedSessionId.collect { completedId ->
                if (completedId != null && completedId != lastSeenId) {
                    lastSeenId = completedId
                    val session = ecgRepository.getSessionById(completedId)
                    if (session != null) {
                        loadSavedSession(session, targetTab = null)
                    }
                }
            }
        }

        // Reload persisted symptoms and false-positive marks whenever active recording session changes
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            PolarH10BleService.activeSessionId.collect { sid ->
                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                    loadSymptomsForSession(sid ?: "live_unrecorded")
                    _falsePositives.value = db.falsePositiveMarkDao().getForSession(sid ?: "live_unrecorded")
                }
            }
        }

        // Recompute long-term trends whenever saved sessions list changes
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            savedSessions.collect { sessions ->
                _longTermTrends.value = LongTermTrendsCalculator.compute(sessions, _trendGrouping.value)
            }
        }

        startCurrentSessionRefreshLoop()
        startHrrTickerLoop()
    }

    /**
     * Periodically refreshes Current Session clinical preview metrics from the service's
     * bounded 60 s live ring (never accumulates unbounded arrays in the ViewModel).
     */
    private fun startCurrentSessionRefreshLoop() {
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            while (isActive) {
                delay(3500L)
                if (analysisSourceMode.value != AnalysisSourceMode.CURRENT_SESSION) continue
                try {
                    refreshCurrentSessionAnalysis()
                } catch (e: Exception) {
                    Log.w(TAG, "Current session analysis refresh handled safely: ${e.message}")
                }
            }
        }
    }

    private suspend fun refreshCurrentSessionAnalysis() {
        val liveSamples = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
        if (liveSamples.size < 260) return

        val fs = 130f
        val sig = FloatArray(liveSamples.size) { liveSamples[it].filteredMv }
        val raw = FloatArray(liveSamples.size) { liveSamples[it].microvolts / 1000f }
        val sampleTs = LongArray(liveSamples.size) { liveSamples[it].timestampMs }
        val startMs = sampleTs.first()
        val endMs = sampleTs.last()

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        if (peaks.size < 2) return

        val cls = BeatClassifier.classify(
            peaks = peaks,
            signal = sig,
            fs = fs,
            startTimestampMs = startMs,
            bleContactDetected = bleSkinContactStatus.value,
            sampleTimestampsMs = sampleTs
        )
        val waveRes = WaveAnalyzer.analyze(sig, peaks, fs)
        val rrArray = cls.annotations.map { it.rrIntervalMs }.toFloatArray()
        val timesArray = cls.annotations.map { it.timestampMs }.toLongArray()
        val ampArray = cls.annotations.map { it.rAmplitudeMv }.toFloatArray()
        val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
        val recentHrInts = PolarH10BleService.liveHrHistory.value.takeLast(30).map { it.second }
        _liveBreathingHrv.value = GuidedBreathingEngine.computeLiveHrv(rrArray, recentHrInts)

        val marks = _falsePositives.value
        val filtered = filterFalsePositives(
            annotations = cls.annotations,
            events = if (PolarH10BleService.liveRhythmEvents.value.isNotEmpty()) {
                PolarH10BleService.liveRhythmEvents.value
            } else cls.events.filter { it.type.isArrhythmia },
            snapshots = PolarH10BleService.liveSnapshots.value,
            marks = marks
        )
        val liveSnaps = filtered.snapshots
        val filteredEvents = filtered.events

        val svebTotal = maxOf(
            filtered.annotations.count { it.beatType == BeatType.SVEB },
            liveSnaps.count { it.type == RhythmEventType.PAC_ISOLATED || it.type == RhythmEventType.SVEB_RUN }
        )
        val vebTotal = maxOf(
            filtered.annotations.count { it.beatType == BeatType.VEB },
            liveSnaps.count {
                it.type == RhythmEventType.PVC_ISOLATED ||
                    it.type == RhythmEventType.VEB_COUPLET ||
                    it.type == RhythmEventType.VEB_TRIPLET ||
                    it.type == RhythmEventType.NSVT ||
                    it.type == RhythmEventType.VEB_RUN ||
                    it.type == RhythmEventType.AIVR
            }
        )
        val totalEctopies = svebTotal + vebTotal
        val effectiveStart = if (isRecording.value && PolarH10BleService.recordingStartTimestampMs.value > 0L) {
            PolarH10BleService.recordingStartTimestampMs.value
        } else if (PolarH10BleService.liveStreamStartMs.value > 0L) {
            PolarH10BleService.liveStreamStartMs.value
        } else startMs

        val spanSec = ((endMs - effectiveStart) / 1000L).coerceAtLeast(1L)
        val durSec = if (isRecording.value) {
            recordingDurationSeconds.value.coerceAtLeast(spanSec)
        } else {
            spanSec
        }

        fullSignalRaw.value = raw
        fullSignalCorrected.value = sig
        beatAnnotations.value = filtered.annotations
        rhythmEvents.value = filteredEvents
        _capturedArrhythmias.value = liveSnaps
        _stHistory.value = cls.stHistory
        _stEvents.value = cls.stEvents
        _signalQuality.value = cls.signalQuality
        _waveAnalysis.value = waveRes
        _hrvResult.value = hrv

        _svebCount.value = svebTotal
        _vebCount.value = vebTotal
        _totalExtrasystoles.value = totalEctopies
        _extrapolationPerDay.value = if (durSec >= 60L) {
            ((totalEctopies.toDouble() / durSec) * 86400.0).toInt()
        } else 0

        val accSnap = PolarH10BleService.getLiveAccSnapshot(HolterSessionRecorder.MAX_LIVE_ACC_SAMPLES)
        if (accSnap.isNotEmpty()) {
            val accMag = FloatArray(accSnap.size) { accSnap[it].magnitudeG }
            val accTs = LongArray(accSnap.size) { accSnap[it].timestampMs }
            _activityData.value = ActivityProcessor.process(accMag, accTs, svebTotal, vebTotal)
        }

        _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(effectiveStart))
        _sessionDurationText.value = formatHms(durSec)
        _holterReport.value = HolterReportBuilder.build(
            sessionTitle = if (isRecording.value) "Active Holter Recording" else "Live ECG Monitoring Session",
            startTimestampMs = effectiveStart,
            durationSeconds = durSec.coerceAtLeast(1L),
            sampleRateHz = fs,
            annotations = filtered.annotations,
            events = filteredEvents,
            snapshots = liveSnaps,
            waveAnalysis = waveRes,
            hrvResult = hrv,
            hrHistory = _hrHistory.value,
            fullSignal = sig,
            stEvents = cls.stEvents,
            stHistory = cls.stHistory,
            signalQuality = cls.signalQuality,
            symptoms = _symptoms.value
        )
        val accForSleep = SleepSummaryAnalyzer.PositionAccumulator().apply { add(accSnap) }
        _holterReport.value?.let { rep ->
            _sleepSummary.value = SleepSummaryAnalyzer.build(rep, accForSleep)
        }
    }

    private data class FilteredAnalysis(
        val annotations: List<BeatAnnotation>,
        val events: List<RhythmEvent>,
        val snapshots: List<ArrhythmiaSnapshot>
    )

    private fun filterFalsePositives(
        annotations: List<BeatAnnotation>,
        events: List<RhythmEvent>,
        snapshots: List<ArrhythmiaSnapshot>,
        marks: List<FalsePositiveMarkEntity>
    ): FilteredAnalysis {
        if (marks.isEmpty()) return FilteredAnalysis(annotations, events, snapshots)
        return FilteredAnalysis(
            annotations = annotations.map { ann ->
                if (FalsePositiveMatcher.matchesBeat(ann, marks)) ann.copy(beatType = BeatType.NORMAL) else ann
            },
            events = events.filterNot { FalsePositiveMatcher.matchesEvent(it, marks) },
            snapshots = snapshots.filterNot { FalsePositiveMatcher.matchesSnapshot(it, marks) }
        )
    }

    private fun currentFalsePositiveSessionId(): String =
        if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
            loadedSavedSession?.sessionId ?: "live_unrecorded"
        } else {
            PolarH10BleService.activeSessionId.value ?: "live_unrecorded"
        }

    /** Permanently removes a false-positive arrhythmia result from lists, counts, and reports. */
    fun markSnapshotAsFalsePositive(snapshot: ArrhythmiaSnapshot) {
        val sid = currentFalsePositiveSessionId()
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val mark = FalsePositiveMatcher.fromSnapshot(sid, snapshot)
            val existing = db.falsePositiveMarkDao().getForSession(sid)
            if (FalsePositiveMatcher.isDuplicate(existing, mark)) return@launch
            db.falsePositiveMarkDao().insert(mark)
            _falsePositives.value = existing + mark
            reloadAfterFalsePositiveChange()
        }
    }

    /** Restores a previously removed false-positive result. */
    fun restoreFalsePositiveMark(mark: FalsePositiveMarkEntity) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            db.falsePositiveMarkDao().deleteById(mark.id)
            _falsePositives.value = _falsePositives.value.filterNot { it.id == mark.id }
            reloadAfterFalsePositiveChange()
        }
    }

    fun clearAllFalsePositiveMarks() {
        val sid = currentFalsePositiveSessionId()
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            db.falsePositiveMarkDao().deleteForSession(sid)
            _falsePositives.value = emptyList()
            reloadAfterFalsePositiveChange()
        }
    }

    private fun reloadAfterFalsePositiveChange() {
        if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
            loadedSavedSession?.let { loadSavedSession(it, preserveCenterTime = true) }
        } else {
            viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
                refreshCurrentSessionAnalysis()
                val center = _detailViewState.value.centerTimeMs
                updateVisibleWindow(center, if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds)
            }
        }
    }

    // ---- Commands delegated strictly to PolarH10BleService ----

    fun hasBluetoothPermissions(): Boolean {
        val context = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun startHolterService() {
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_ENSURE_RUNNING)
    }

    fun startScan() {
        if (!hasBluetoothPermissions()) {
            Log.w(TAG, "startScan blocked cleanly until Bluetooth permissions are granted")
            return
        }
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_START_SCAN)
    }

    fun stopScan() {
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_STOP_SCAN)
    }

    fun disconnect() {
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_DISCONNECT)
    }

    fun toggleRecording() {
        val action = if (isRecording.value) {
            PolarH10BleService.ACTION_STOP_RECORDING
        } else {
            analysisSourceMode.value = AnalysisSourceMode.CURRENT_SESSION
            PolarH10BleService.ACTION_START_RECORDING
        }
        PolarH10BleService.sendCommand(getApplication(), action)
    }

    fun refreshHolterNotification() {
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_REFRESH_NOTIFICATION)
    }

    fun toggleLivePause() {
        PolarH10BleService.setLivePaused(!isLivePaused.value)
    }

    fun onDisplayResumed() {
        PolarH10BleService.setDisplaySuspended(false)
    }

    fun onDisplayPaused() {
        PolarH10BleService.setDisplaySuspended(true)
    }

    /**
     * Test shim forwarding incoming samples into PolarH10BleService's bounded live ring.
     */
    internal fun processIncomingSample(sample: EcgSample) {
        PolarH10BleService.ingestTestSample(sample)
    }

    // ---- Navigation & Strip Reviewer ----

    fun selectTab(tab: AppTab) {
        _selectedTab.value = tab
        when (tab) {
            AppTab.ECG_STRIP -> {
                val (startTime, endTime) = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
                    Pair(_detailViewState.value.sessionStartTimeMs, _detailViewState.value.sessionEndTimeMs)
                } else {
                    val live = PolarH10BleService.getLiveEcgSnapshot()
                    if (live.isNotEmpty()) Pair(live.first().timestampMs, live.last().timestampMs) else Pair(0L, 0L)
                }
                if (_detailViewState.value.centerTimeMs <= 0L && startTime > 0L) {
                    _detailViewState.value = _detailViewState.value.copy(
                        centerTimeMs = startTime,
                        sessionStartTimeMs = startTime,
                        sessionEndTimeMs = endTime
                    )
                }
                if (startTime > 0L) {
                    val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
                    updateVisibleWindow(_detailViewState.value.centerTimeMs.coerceAtLeast(startTime), dur)
                }
            }
            AppTab.HOLTER_REPORT -> {
                if (_holterReport.value == null) {
                    rebuildHolterReportFromAvailableData()
                }
            }
            else -> Unit
        }
    }

    fun jumpToSnippet(timestampMs: Long) {
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        _detailViewState.value = _detailViewState.value.copy(centerTimeMs = timestampMs)
        updateVisibleWindow(timestampMs, dur)
        _selectedTab.value = AppTab.ECG_STRIP
    }

    fun jumpToSnapshot(snapshot: ArrhythmiaSnapshot) {
        if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION && snapshot.leadSamplesMv.isNotEmpty()) {
            fullSignalCorrected.value = snapshot.leadSamplesMv
            fullSignalRaw.value = snapshot.leadSamplesMv
            windowSignal.value = snapshot.leadSamplesMv
            windowAnnotations.value = snapshot.beatMarkersInSnippet
            _detailViewState.value = _detailViewState.value.copy(
                centerTimeMs = snapshot.eventTimestampMs,
                sessionStartTimeMs = snapshot.windowStartMs,
                sessionEndTimeMs = snapshot.windowStartMs + ((snapshot.leadSamplesMv.size / snapshot.sampleRateHz) * 1000f).toLong(),
                currentEventDescription = "${snapshot.title} • ${snapshot.details}"
            )
            _selectedTab.value = AppTab.ECG_STRIP
            return
        }
        _detailViewState.value = _detailViewState.value.copy(
            centerTimeMs = snapshot.eventTimestampMs,
            currentEventDescription = "${snapshot.title} • ${snapshot.details}"
        )
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(snapshot.eventTimestampMs, dur)
        _selectedTab.value = AppTab.ECG_STRIP
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            ecgRepository.deleteSession(sessionId)
            db.falsePositiveMarkDao().deleteForSession(sessionId)
            if (loadedSavedSession?.sessionId == sessionId) {
                loadedSavedSession = null
                _falsePositives.value = emptyList()
            }
        }
    }

    fun setAnalysisSourceMode(mode: AnalysisSourceMode) {
        analysisSourceMode.value = mode
        if (mode == AnalysisSourceMode.CURRENT_SESSION) {
            loadedSavedSession = null
            viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
                val sid = PolarH10BleService.activeSessionId.value ?: "live_unrecorded"
                loadSymptomsForSession(sid)
                _falsePositives.value = db.falsePositiveMarkDao().getForSession(sid)
            }
            analyzeFromBeginning(navigateToStrip = false)
        }
    }

    /**
     * Loads a saved session (chunked v3 or legacy v2) using bounded <= 60 s windows from Room.
     */
    fun loadSavedSession(
        session: RecordingSessionEntity,
        targetTab: AppTab? = null,
        preserveCenterTime: Boolean = false
    ) {
        loadedSavedSession = session
        analysisSourceMode.value = AnalysisSourceMode.SAVED_RECORDING
        _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(session.startTimestampMs))
        _sessionDurationText.value = formatHms(session.durationSeconds)
        targetTab?.let { _selectedTab.value = it }

        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val bounds = ecgRepository.getSessionTimeBounds(session.sessionId)
            val startMs = bounds?.first ?: session.startTimestampMs
            val endMs = bounds?.second ?: (session.startTimestampMs + (session.durationSeconds * 1000L).coerceAtLeast(1000L))
            val fs = session.sampleRateHz.coerceAtLeast(1f)
            val marks = db.falsePositiveMarkDao().getForSession(session.sessionId)
            _falsePositives.value = marks

            // Only query the bounded windows around user-confirmed false positives.
            val excludedBeats = HashSet<Long>()
            val excludedLogs = HashSet<Long>()
            if (marks.isNotEmpty()) {
                val ranges = mutableListOf<Pair<Long, Long>>()
                for (mark in marks) {
                    val tol = FalsePositiveMatcher.toleranceFor(mark.eventType)
                    val from = mark.timestampMs - tol
                    val to = maxOf(mark.endTimestampMs, mark.timestampMs) + tol
                    val existing = ranges.indexOfFirst { from <= it.second && to >= it.first }
                    if (existing >= 0) {
                        ranges[existing] = minOf(ranges[existing].first, from) to maxOf(ranges[existing].second, to)
                    } else {
                        ranges.add(from to to)
                    }
                }
                for ((from, to) in ranges) {
                    ecgRepository.getBeatsInRange(session.sessionId, from, to)
                        .filter { FalsePositiveMatcher.matchesBeatRecord(it.beatType, it.timestampMs, marks) }
                        .forEach { excludedBeats.add(it.id) }
                    ecgRepository.getDetectionLogsRange(session.sessionId, from, to)
                        .filter { FalsePositiveMatcher.matchesLog(it.eventType, it.timestampMs, marks) }
                        .forEach { excludedLogs.add(it.id) }
                }
            }

            // Read ONLY up to 60 s for preview analysis (keeps memory strictly bounded even on 48 h recordings!)
            val previewSamples = ecgRepository.getLatestEcgSamples(session.sessionId, HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
            val previewCorrected = FloatArray(previewSamples.size) { previewSamples[it].filteredMv }
            val previewRaw = FloatArray(previewSamples.size) { previewSamples[it].microvolts / 1000f }
            val previewTs = LongArray(previewSamples.size) { previewSamples[it].timestampMs }
            val previewStartMs = previewTs.firstOrNull() ?: startMs
            val previewEndMs = previewTs.lastOrNull() ?: endMs

            fullSignalCorrected.value = previewCorrected
            fullSignalRaw.value = previewRaw

            // Paged logs (bounded page) + FULL-SESSION SQL aggregates (covers hour 0..N, not just last 60 min)
            val logs = ecgRepository.getDetectionLogsPage(session.sessionId, limit = 500, offset = 0)
            val logEvents = logs.filterNot { it.id in excludedLogs }.mapNotNull { log ->
                val type = RhythmEventType.entries.firstOrNull { it.name == log.eventType } ?: return@mapNotNull null
                RhythmEvent(
                    id = "log_${log.id}",
                    type = type,
                    startTimestampMs = log.timestampMs,
                    endTimestampMs = log.timestampMs,
                    durationSeconds = 0f,
                    details = log.description,
                    sampleStartIndex = 0,
                    sampleEndIndex = 0
                )
            }

            val loadedSymptoms = loadSymptomsForSession(session.sessionId)

            val totalGapMs = ecgRepository.getTotalGapDurationMs(session.sessionId).coerceAtLeast(session.totalGapDurationMs)
            val totalGapCount = ecgRepository.getGapCount(session.sessionId).coerceAtLeast(session.gapCount)
            val recordedSec = session.recordedDurationSeconds.takeIf { it > 0L }
                ?: ((endMs - startMs) / 1000L).coerceAtLeast(session.durationSeconds)
            val analyzableSec = session.analyzableDurationSeconds.takeIf { it > 0L }
                ?: (recordedSec - (totalGapMs / 1000L)).coerceAtLeast(0L)

            val beatCounts = ecgRepository.getBeatCountsByType(session.sessionId)
            val totalCleanBeats = ecgRepository.getTotalCleanBeatCount(session.sessionId)
            val eventCounts = ecgRepository.getEventCountsByType(session.sessionId)
            val hrStats = ecgRepository.getSessionHrStats(session.sessionId)
            val minHrBeat = ecgRepository.getMinHrBeat(session.sessionId)
            val maxHrBeat = ecgRepository.getMaxHrBeat(session.sessionId)
            val longestRrMs = ecgRepository.getLongestRrMs(session.sessionId)

            val bucketMs = when {
                recordedSec >= 7200L -> 3600_000L
                recordedSec >= 1200L -> 600_000L
                recordedSec >= 120L -> 60_000L
                else -> (endMs - startMs).coerceAtLeast(1000L)
            }
            val excludedCounts = if (marks.isEmpty()) {
                FalsePositiveMatcher.ExcludedCounts()
            } else {
                val allBeats = ArrayList<BeatRecordEntity>()
                val allLogs = ArrayList<DetectionLogEntity>()
                val ranges = mutableListOf<Pair<Long, Long>>()
                for (mark in marks) {
                    val tol = FalsePositiveMatcher.toleranceFor(mark.eventType)
                    val from = mark.timestampMs - tol
                    val to = maxOf(mark.endTimestampMs, mark.timestampMs) + tol
                    val existing = ranges.indexOfFirst { from <= it.second && to >= it.first }
                    if (existing >= 0) {
                        ranges[existing] = minOf(ranges[existing].first, from) to maxOf(ranges[existing].second, to)
                    } else {
                        ranges.add(from to to)
                    }
                }
                for ((from, to) in ranges) {
                    allBeats.addAll(ecgRepository.getBeatsInRange(session.sessionId, from, to))
                    allLogs.addAll(ecgRepository.getDetectionLogsRange(session.sessionId, from, to))
                }
                FalsePositiveMatcher.computeExcludedCounts(
                    beats = allBeats.filter { it.id in excludedBeats }.distinctBy { it.id },
                    logs = allLogs.filter { it.id in excludedLogs }.distinctBy { it.id },
                    startMs = startMs,
                    bucketMs = bucketMs
                )
            }

            val hourlyStats = if (totalCleanBeats > 0 || eventCounts.isNotEmpty()) {
                val beatBuckets = ecgRepository.getHourlyBeatBuckets(session.sessionId, startMs, bucketMs)
                    .associateBy { it.bucketIndex }
                val eventBuckets = ecgRepository.getHourlyEventBuckets(session.sessionId, startMs, bucketMs)
                    .associateBy { it.bucketIndex }
                val allKeys = (beatBuckets.keys + eventBuckets.keys).sorted()
                val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                val stats = allKeys.map { bIdx ->
                    val bb = beatBuckets[bIdx]
                    val eb = eventBuckets[bIdx]
                    val bStart = startMs + bIdx * bucketMs
                    val bEnd = (bStart + bucketMs).coerceAtMost(endMs.coerceAtLeast(bStart + bucketMs))
                    HourlyHolterStat(
                        intervalLabel = "${timeFmt.format(Date(bStart))}-${timeFmt.format(Date(bEnd))}",
                        startMs = bStart,
                        endMs = bEnd,
                        totalBeats = bb?.totalBeats ?: 0,
                        minHr = bb?.minHr ?: 0,
                        meanHr = bb?.avgHr?.roundToInt() ?: 0,
                        maxHr = bb?.maxHr ?: 0,
                        pvcCount = bb?.pvcCount ?: 0,
                        pacCount = bb?.pacCount ?: 0,
                        svtCount = eb?.svtCount ?: 0,
                        pauseCount = eb?.pauseCount ?: 0
                    )
                }
                if (marks.isEmpty()) stats else FalsePositiveMatcher.adjustHourlyStats(stats, excludedCounts, startMs, bucketMs)
            } else emptyList()

            val fullSessionMetrics = if (totalCleanBeats > 0 || eventCounts.isNotEmpty()) {
                val metrics = HolterReportBuilder.FullSessionReportMetrics(
                    totalBeats = if (totalCleanBeats > 0) totalCleanBeats else session.totalBeats,
                    pvcTotal = beatCounts[BeatType.VEB.name] ?: session.vebCount,
                    pacTotal = beatCounts[BeatType.SVEB.name] ?: session.svebCount,
                    minHrBpm = minHrBeat?.hrBpm ?: hrStats?.minHr ?: session.minHr,
                    minHrTimeMs = minHrBeat?.timestampMs ?: startMs,
                    meanHrBpm = hrStats?.avgHr?.roundToInt() ?: session.meanHr,
                    maxHrBpm = maxHrBeat?.hrBpm ?: hrStats?.maxHr ?: session.maxHr,
                    maxHrTimeMs = maxHrBeat?.timestampMs ?: startMs,
                    pvcCouplets = eventCounts[RhythmEventType.VEB_COUPLET.name] ?: session.coupletCount,
                    pvcTriplets = eventCounts[RhythmEventType.VEB_TRIPLET.name] ?: 0,
                    nsvtEpisodes = eventCounts[RhythmEventType.NSVT.name] ?: 0,
                    vtRuns = eventCounts[RhythmEventType.VEB_RUN.name] ?: 0,
                    bigeminyEpisodes = eventCounts[RhythmEventType.BIGEMINY.name] ?: 0,
                    trigeminyEpisodes = eventCounts[RhythmEventType.TRIGEMINY.name] ?: 0,
                    atrialRuns = eventCounts[RhythmEventType.SVEB_RUN.name] ?: 0,
                    nsSvtEpisodes = eventCounts[RhythmEventType.NS_SVT.name] ?: 0,
                    svtEpisodes = eventCounts[RhythmEventType.TACHYCARDIA.name] ?: 0,
                    afibEpisodes = eventCounts[RhythmEventType.AFIB_SUSPECT.name] ?: 0,
                    pauseCount = eventCounts[RhythmEventType.PAUSE.name] ?: 0,
                    longestPauseMs = if (longestRrMs > 0f) longestRrMs else session.longestPauseMs,
                    bradycardiaEpisodes = eventCounts[RhythmEventType.BRADYCARDIA.name] ?: 0,
                    stElevationEpisodes = eventCounts[RhythmEventType.ST_ELEVATION.name] ?: 0,
                    stDepressionEpisodes = eventCounts[RhythmEventType.ST_DEPRESSION.name] ?: 0,
                    hourlyStats = hourlyStats
                )
                if (marks.isEmpty()) metrics else FalsePositiveMatcher.adjustFullSessionMetrics(metrics, excludedCounts)
            } else null

            // Downsampled ST history across full session from paged normal beats (bounded <= 2000 pts)
            val sampledStPoints = ArrayList<StSegmentPoint>()
            if (totalCleanBeats > 0) {
                var offset = 0
                val pageSize = 500
                val stride = (totalCleanBeats / 1500).coerceAtLeast(1)
                var seen = 0
                while (sampledStPoints.size < 2000) {
                    val page = ecgRepository.getNormalBeatsPage(session.sessionId, pageSize, offset)
                    if (page.isEmpty()) break
                    for (b in page) {
                        if (seen % stride == 0 && sampledStPoints.size < 2000) {
                            val uv = b.stElevationMv * 1000f
                            sampledStPoints.add(StSegmentPoint(b.timestampMs, uv, uv))
                        }
                        seen++
                    }
                    if (page.size < pageSize) break
                    offset += page.size
                }
            }

            // Downsampled HR trend from chunked HR logs (or bounded preview beats)
            val hrPoints = ArrayList<Pair<Long, Int>>()
            ecgRepository.forEachHrChunk(session.sessionId) { _, chunk ->
                for (h in chunk) {
                    if (h.heartRateBpm > 0 && (hrPoints.isEmpty() || h.timestampMs - hrPoints.last().first >= 30_000L)) {
                        hrPoints.add(Pair(h.timestampMs, h.heartRateBpm))
                    }
                }
            }

            if (previewCorrected.size >= 260) {
                val previewGaps = ecgRepository.getGapsOverlappingRange(session.sessionId, previewStartMs, previewEndMs)
                    .map { TimeGap(it.startTimestampMs, it.endTimestampMs, it.reason) }
                val peaks = QrsDetector.detectRPeaks(previewCorrected, fs)
                val cls = BeatClassifier.classify(
                    peaks = peaks,
                    signal = previewCorrected,
                    fs = fs,
                    startTimestampMs = previewStartMs,
                    sampleTimestampsMs = previewTs,
                    gaps = previewGaps
                )
                val snapshots = BeatClassifier.extractLeadSnapshots(
                    events = cls.events,
                    annotations = cls.annotations,
                    signal = previewCorrected,
                    fs = fs,
                    startTimestampMs = previewStartMs,
                    windowDurationSeconds = 6.0f,
                    sampleTimestampsMs = previewTs
                )
                val previewFiltered = filterFalsePositives(
                    annotations = cls.annotations,
                    events = if (logEvents.isNotEmpty()) logEvents else cls.events,
                    snapshots = snapshots,
                    marks = marks
                )
                beatAnnotations.value = previewFiltered.annotations
                rhythmEvents.value = previewFiltered.events
                _capturedArrhythmias.value = previewFiltered.snapshots
                _stHistory.value = if (sampledStPoints.isNotEmpty()) sampledStPoints else cls.stHistory
                _stEvents.value = cls.stEvents
                _signalQuality.value = cls.signalQuality

                val sveb = fullSessionMetrics?.pacTotal ?: maxOf(session.svebCount, cls.svebCount)
                val veb = fullSessionMetrics?.pvcTotal ?: maxOf(session.vebCount, cls.vebCount)
                val total = sveb + veb
                _svebCount.value = sveb
                _vebCount.value = veb
                _totalExtrasystoles.value = total
                _extrapolationPerDay.value = if (analyzableSec >= 60L) {
                    ((total.toDouble() / analyzableSec.toDouble()) * 86400.0).toInt()
                } else 0

                val waveRes = WaveAnalyzer.analyze(previewCorrected, peaks, fs)
                _waveAnalysis.value = waveRes

                val rrArray = cls.annotations.map { it.rrIntervalMs }.toFloatArray()
                val timesArray = cls.annotations.map { it.timestampMs }.toLongArray()
                val ampArray = cls.annotations.map { it.rAmplitudeMv }.toFloatArray()
                val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
                _hrvResult.value = hrv

                if (hrPoints.isEmpty()) {
                    cls.annotations.forEach { ann ->
                        if (ann.rrIntervalMs in 200f..2500f) {
                            hrPoints.add(Pair(ann.timestampMs, (60000f / ann.rrIntervalMs).roundToInt().coerceIn(30, 260)))
                        }
                    }
                }
                _hrHistory.value = hrPoints

                _holterReport.value = HolterReportBuilder.build(
                    sessionTitle = "${session.title} [${session.status}]",
                    startTimestampMs = startMs,
                    durationSeconds = recordedSec.coerceAtLeast(1L),
                    sampleRateHz = fs,
                    annotations = previewFiltered.annotations,
                    events = rhythmEvents.value,
                    snapshots = previewFiltered.snapshots,
                    waveAnalysis = waveRes,
                    hrvResult = hrv,
                    hrHistory = hrPoints,
                    fullSignal = previewCorrected,
                    stEvents = cls.stEvents,
                    stHistory = _stHistory.value,
                    signalQuality = cls.signalQuality,
                    recordedDurationSeconds = recordedSec,
                    analyzableDurationSeconds = analyzableSec,
                    totalGapDurationMs = totalGapMs,
                    gapCount = totalGapCount,
                    fullSessionMetrics = fullSessionMetrics,
                    symptoms = loadedSymptoms
                )
            } else {
                val sveb = fullSessionMetrics?.pacTotal ?: session.svebCount
                val veb = fullSessionMetrics?.pvcTotal ?: session.vebCount
                _svebCount.value = sveb
                _vebCount.value = veb
                _totalExtrasystoles.value = sveb + veb
                rhythmEvents.value = logEvents
                _stHistory.value = sampledStPoints
                _hrHistory.value = hrPoints
                _holterReport.value = HolterReportBuilder.build(
                    sessionTitle = "${session.title} [${session.status}]",
                    startTimestampMs = startMs,
                    durationSeconds = recordedSec.coerceAtLeast(1L),
                    sampleRateHz = fs,
                    annotations = emptyList(),
                    events = logEvents,
                    snapshots = emptyList(),
                    waveAnalysis = null,
                    hrvResult = null,
                    hrHistory = hrPoints,
                    fullSignal = previewCorrected,
                    stHistory = sampledStPoints,
                    recordedDurationSeconds = recordedSec,
                    analyzableDurationSeconds = analyzableSec,
                    totalGapDurationMs = totalGapMs,
                    gapCount = totalGapCount,
                    fullSessionMetrics = fullSessionMetrics,
                    symptoms = loadedSymptoms
                )
            }

            val center = if (preserveCenterTime) _detailViewState.value.centerTimeMs else startMs
            _detailViewState.value = _detailViewState.value.copy(
                sessionStartTimeMs = startMs,
                sessionEndTimeMs = endMs,
                centerTimeMs = center,
                currentEventDescription = "${session.title} (${session.status})"
            )
            val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
            updateVisibleWindow(center, dur)

            _holterReport.value?.let { rep ->
                val acc = SleepSummaryAnalyzer.PositionAccumulator()
                ecgRepository.forEachAccChunk(session.sessionId) { _, chunk ->
                    acc.add(chunk)
                }
                _sleepSummary.value = SleepSummaryAnalyzer.build(rep, acc)
            }
        }
    }

    fun setBaselineCorrection(enabled: Boolean) {
        _detailViewState.value = _detailViewState.value.copy(baselineCorrectionEnabled = enabled)
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(_detailViewState.value.centerTimeMs, dur)
    }

    fun setDetailSixRowMode(enabled: Boolean) {
        _detailViewState.value = _detailViewState.value.copy(isSixRowMode = enabled)
        val dur = if (enabled) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(_detailViewState.value.centerTimeMs, dur)
    }

    fun adjustGain(increase: Boolean) {
        val current = _detailViewState.value.gainMmPerMv
        val newGain = if (increase) (current * 1.5f).coerceAtMost(30f) else (current / 1.5f).coerceAtLeast(3f)
        _detailViewState.value = _detailViewState.value.copy(gainMmPerMv = newGain)
    }

    fun adjustVerticalOffset(up: Boolean) {
        val current = _detailViewState.value.verticalOffsetMv
        val delta = if (up) 0.25f else -0.25f
        _detailViewState.value = _detailViewState.value.copy(verticalOffsetMv = (current + delta).coerceIn(-2f, 2f))
    }

    fun zoomTemporal(zoomIn: Boolean) {
        val current = _detailViewState.value.windowDurationSeconds
        val newDur = if (zoomIn) (current * 0.7f).coerceAtLeast(2.5f) else (current * 1.4f).coerceAtMost(20f)
        _detailViewState.value = _detailViewState.value.copy(windowDurationSeconds = newDur, isSixRowMode = false)
        updateVisibleWindow(_detailViewState.value.centerTimeMs, newDur)
    }

    fun navigateCouplet(direction: Int) {
        val coupletEvents = rhythmEvents.value.filter {
            it.type == RhythmEventType.VEB_COUPLET ||
                it.type == RhythmEventType.VEB_TRIPLET ||
                it.type == RhythmEventType.NSVT ||
                it.type == RhythmEventType.VEB_RUN ||
                it.type == RhythmEventType.AIVR ||
                it.type == RhythmEventType.NS_SVT ||
                it.type == RhythmEventType.TACHYCARDIA
        }
        if (coupletEvents.isEmpty()) return

        var newIdx = _detailViewState.value.currentCoupletIndex + direction
        if (newIdx < 1) newIdx = coupletEvents.size
        if (newIdx > coupletEvents.size) newIdx = 1

        val targetEvent = coupletEvents[newIdx - 1]
        _detailViewState.value = _detailViewState.value.copy(
            currentCoupletIndex = newIdx,
            totalCouplets = coupletEvents.size,
            centerTimeMs = targetEvent.startTimestampMs,
            currentEventDescription = "${targetEvent.type.title} ($newIdx/${coupletEvents.size})"
        )
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(targetEvent.startTimestampMs, dur)
    }

    fun locateNextExtrasystole() {
        val extrasystoles = beatAnnotations.value.filter { it.beatType == BeatType.VEB || it.beatType == BeatType.SVEB }
        if (extrasystoles.isEmpty()) return

        val currentCenter = _detailViewState.value.centerTimeMs
        val next = extrasystoles.firstOrNull { it.timestampMs > currentCenter + 500 } ?: extrasystoles.first()

        _detailViewState.value = _detailViewState.value.copy(
            centerTimeMs = next.timestampMs,
            currentEventDescription = "${next.beatType.code} at ${formatTime(next.timestampMs)}"
        )
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(next.timestampMs, dur)
    }

    fun locateMultiples() {
        navigateCouplet(1)
    }

    /**
     * Loads ONLY the visible ECG window ([centerMs - dur/2, centerMs + dur/2]) from Room
     * chunks (for saved/recording sessions) or the bounded 60 s live ring.
     */
    fun updateVisibleWindow(centerMs: Long, durationSec: Float) {
        val effectiveDur = if (_detailViewState.value.isSixRowMode) 60f else durationSec
        val halfWinMs = (effectiveDur * 500f).toLong()
        val startMs = centerMs - halfWinMs
        val endMs = centerMs + halfWinMs

        val savedId = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
            loadedSavedSession?.sessionId
        } else {
            PolarH10BleService.activeSessionId.value
        }

        if (savedId != null) {
            viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
                val samples = ecgRepository.getEcgSamplesInRange(savedId, startMs, endMs)
                val gaps = ecgRepository.getGapsOverlappingRange(savedId, startMs, endMs)
                windowGaps.value = gaps
                if (samples.isNotEmpty() || gaps.isNotEmpty()) {
                    val raw = FloatArray(samples.size) { samples[it].microvolts / 1000f }
                    val corr = FloatArray(samples.size) { samples[it].filteredMv }
                    val ts = LongArray(samples.size) { samples[it].timestampMs }
                    windowSignal.value = if (_detailViewState.value.baselineCorrectionEnabled) corr else raw
                    windowTimestamps.value = ts
                    val dbBeats = ecgRepository.getBeatsInRange(savedId, startMs, endMs).mapNotNull { b ->
                        val bType = BeatType.entries.firstOrNull { it.name == b.beatType } ?: return@mapNotNull null
                        BeatAnnotation(
                            sampleIndex = 0,
                            timestampMs = b.timestampMs,
                            beatType = bType,
                            rrIntervalMs = b.rrIntervalMs,
                            qrsWidthMs = b.qrsWidthMs,
                            stElevationMv = b.stElevationMv,
                            rAmplitudeMv = b.rAmplitudeMv,
                            isCouplet = b.isCouplet,
                            isTriplet = b.isTriplet,
                            isBigeminy = b.isBigeminy,
                            isTrigeminy = b.isTrigeminy
                        )
                    }
                    val marks = _falsePositives.value
                    val filteredDbBeats = if (marks.isEmpty()) dbBeats else dbBeats.map { ann ->
                        if (FalsePositiveMatcher.matchesBeat(ann, marks)) ann.copy(beatType = BeatType.NORMAL) else ann
                    }
                    windowAnnotations.value = if (filteredDbBeats.isNotEmpty()) {
                        filteredDbBeats
                    } else {
                        beatAnnotations.value.filter { it.timestampMs in startMs..endMs }
                    }
                    return@launch
                }
                fallbackWindowFromLiveRing(startMs, endMs, effectiveDur)
            }
        } else {
            fallbackWindowFromLiveRing(startMs, endMs, effectiveDur)
        }
    }

    private fun fallbackWindowFromLiveRing(startMs: Long, endMs: Long, effectiveDur: Float) {
        windowGaps.value = emptyList()
        val live = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
        if (live.isEmpty()) {
            windowSignal.value = FloatArray(0)
            windowTimestamps.value = LongArray(0)
            windowAnnotations.value = emptyList()
            return
        }
        val filtered = live.filter { it.timestampMs in startMs..endMs }
        val chosen = if (filtered.isNotEmpty()) {
            filtered
        } else {
            val take = (effectiveDur * 130f).toInt().coerceAtMost(live.size)
            live.subList(live.size - take, live.size)
        }
        val raw = FloatArray(chosen.size) { chosen[it].microvolts / 1000f }
        val corr = FloatArray(chosen.size) { chosen[it].filteredMv }
        val ts = LongArray(chosen.size) { chosen[it].timestampMs }
        windowSignal.value = if (_detailViewState.value.baselineCorrectionEnabled) corr else raw
        windowTimestamps.value = ts
        windowAnnotations.value = beatAnnotations.value.filter { it.timestampMs in startMs..endMs }
    }

    fun seekToTimestamp(timeMs: Long) {
        _detailViewState.value = _detailViewState.value.copy(centerTimeMs = timeMs)
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(timeMs, dur)
    }

    fun stepTime(deltaSeconds: Float) {
        val newCenter = _detailViewState.value.centerTimeMs + (deltaSeconds * 1000f).toLong()
        val clamped = if (_detailViewState.value.sessionEndTimeMs > 0 && _detailViewState.value.sessionStartTimeMs > 0) {
            newCenter.coerceIn(_detailViewState.value.sessionStartTimeMs, _detailViewState.value.sessionEndTimeMs)
        } else newCenter
        seekToTimestamp(clamped)
    }

    fun setHrZoom(minutes: Int) {
        _detailViewState.value = _detailViewState.value.copy(hrChartZoomMinutes = minutes)
    }

    /**
     * One-tap patient symptom marker: captures current timestamp, real HR, and latest 6 s
     * ECG snippet in its own symptom_entries table with RhythmEventType.SYMPTOM_EVENT
     * (never uses PAC_ISOLATED, so symptoms never change PAC counts).
     */
    fun bookmarkSymptomSnippet(tag: String = "Marked Symptom") {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val snippet = PolarH10BleService.getLiveEcgSnapshot(maxSamples = 780) // 6s @ 130Hz
            val snippetSamples = FloatArray(snippet.size) { snippet[it].filteredMv }
            val winStart = snippet.firstOrNull()?.timestampMs ?: 0L
            val now = System.currentTimeMillis()
            val hr = currentHeartRate.value
            val sid = PolarH10BleService.activeSessionId.value ?: loadedSavedSession?.sessionId ?: "live_unrecorded"
            val payload = if (snippet.isNotEmpty()) HolterChunkCodec.encodeEcg(snippet) else ByteArray(0)

            val entity = SymptomEntryEntity(
                sessionId = sid,
                timestampMs = now,
                markedAtMs = now,
                tag = tag.ifBlank { "Marked Symptom" },
                notes = "",
                severity = "",
                heartRateBpm = hr,
                windowStartMs = winStart,
                sampleRateHz = 130f,
                ecgSnippetPayload = payload
            )
            val newId = ecgRepository.insertSymptom(entity)
            ecgRepository.logDetectionEvent(
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = now,
                    eventType = RhythmEventType.SYMPTOM_EVENT.name,
                    hrBpm = hr,
                    rrIntervalMs = if (hr > 0) (60000f / hr) else 0f,
                    rAmplitudeMv = if (snippetSamples.isNotEmpty()) snippetSamples.maxOrNull() ?: 0f else 0f,
                    description = "Patient Symptom: ${entity.tag} at ${formatTime(now)}",
                    severity = "INFO"
                )
            )

            val beatMarkers = if (snippetSamples.size >= 65) {
                val snippetTs = LongArray(snippet.size) { snippet[it].timestampMs }
                val peaks = QrsDetector.detectRPeaks(snippetSamples, 130f)
                if (peaks.size >= 2) {
                    BeatClassifier.classify(
                        peaks = peaks,
                        signal = snippetSamples,
                        fs = 130f,
                        startTimestampMs = winStart,
                        sampleTimestampsMs = snippetTs
                    ).annotations
                } else emptyList()
            } else emptyList()

            val created = SymptomEntry(
                id = newId,
                sessionId = sid,
                timestampMs = now,
                markedAtMs = now,
                tag = entity.tag,
                notes = "",
                severity = "",
                heartRateBpm = hr,
                windowStartMs = winStart,
                sampleRateHz = 130f,
                leadSamplesMv = snippetSamples,
                beatMarkersInSnippet = beatMarkers
            )
            val updated = (listOf(created) + _symptoms.value).sortedByDescending { it.timestampMs }
            _symptoms.value = updated
            _lastMarkedSymptom.value = created
            _holterReport.value = _holterReport.value?.copy(symptoms = updated)
        }
    }

    fun addBackDatedSymptom(tag: String, notes: String, severity: String, timestampMs: Long) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val now = System.currentTimeMillis()
            val sid = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
                loadedSavedSession?.sessionId ?: "live_unrecorded"
            } else {
                PolarH10BleService.activeSessionId.value ?: "live_unrecorded"
            }
            val (snippet, winStart, hr) = fetchEcgSnippetAround(sid, timestampMs)
            val payload = if (snippet.isNotEmpty()) HolterChunkCodec.encodeEcg(snippet) else ByteArray(0)
            val resolvedTag = tag.ifBlank { "Marked Symptom" }

            val entity = SymptomEntryEntity(
                sessionId = sid,
                timestampMs = timestampMs,
                markedAtMs = now,
                tag = resolvedTag,
                notes = notes.trim(),
                severity = severity,
                heartRateBpm = hr,
                windowStartMs = winStart,
                sampleRateHz = 130f,
                ecgSnippetPayload = payload
            )
            val newId = ecgRepository.insertSymptom(entity)
            ecgRepository.logDetectionEvent(
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = timestampMs,
                    eventType = RhythmEventType.SYMPTOM_EVENT.name,
                    hrBpm = hr,
                    rrIntervalMs = if (hr > 0) (60000f / hr) else 0f,
                    rAmplitudeMv = 0f,
                    description = "Patient Symptom (back-dated): $resolvedTag${if (notes.isNotBlank()) " - $notes" else ""}",
                    severity = "INFO"
                )
            )
            val updated = loadSymptomsForSession(sid)
            _holterReport.value = _holterReport.value?.copy(symptoms = updated)
            _lastMarkedSymptom.value = updated.firstOrNull { it.id == newId }
            _pdfExportStatus.value = "Symptom logged at ${formatTime(timestampMs)}"
        }
    }

    fun updateSymptomEntry(entry: SymptomEntry, tag: String, notes: String, severity: String, timestampMs: Long) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val timestampChanged = kotlin.math.abs(timestampMs - entry.timestampMs) >= 1000L
            val snippetSamples: List<EcgSample>
            val winStart: Long
            val hr: Int
            if (timestampChanged) {
                val fetched = fetchEcgSnippetAround(entry.sessionId, timestampMs)
                snippetSamples = fetched.first
                winStart = fetched.second
                hr = fetched.third
            } else {
                val existingEntity = ecgRepository.getSymptomById(entry.id)
                snippetSamples = if (existingEntity != null && existingEntity.ecgSnippetPayload.isNotEmpty()) {
                    HolterChunkCodec.decodeEcg(existingEntity.ecgSnippetPayload)
                } else emptyList()
                winStart = entry.windowStartMs
                hr = entry.heartRateBpm
            }
            val payload = if (snippetSamples.isNotEmpty()) HolterChunkCodec.encodeEcg(snippetSamples) else ByteArray(0)
            val updatedEntity = SymptomEntryEntity(
                id = entry.id,
                sessionId = entry.sessionId,
                timestampMs = timestampMs,
                markedAtMs = entry.markedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                tag = tag.ifBlank { "Marked Symptom" },
                notes = notes.trim(),
                severity = severity,
                heartRateBpm = hr,
                windowStartMs = winStart,
                sampleRateHz = entry.sampleRateHz.coerceAtLeast(1f),
                ecgSnippetPayload = payload
            )
            ecgRepository.updateSymptom(updatedEntity)
            val updated = loadSymptomsForSession(entry.sessionId)
            _holterReport.value = _holterReport.value?.copy(symptoms = updated)
            if (_lastMarkedSymptom.value?.id == entry.id) {
                _lastMarkedSymptom.value = null
            }
            _pdfExportStatus.value = "Symptom updated"
        }
    }

    fun deleteSymptomEntry(id: Long) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            ecgRepository.deleteSymptomById(id)
            val updated = _symptoms.value.filterNot { it.id == id }
            _symptoms.value = updated
            _holterReport.value = _holterReport.value?.copy(symptoms = updated)
            if (_lastMarkedSymptom.value?.id == id) {
                _lastMarkedSymptom.value = null
            }
        }
    }

    fun clearLastMarkedSymptom() {
        _lastMarkedSymptom.value = null
    }

    fun jumpToSymptom(entry: SymptomEntry) {
        if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION && entry.leadSamplesMv.isNotEmpty()) {
            fullSignalCorrected.value = entry.leadSamplesMv
            fullSignalRaw.value = entry.leadSamplesMv
            windowSignal.value = entry.leadSamplesMv
            windowAnnotations.value = entry.beatMarkersInSnippet
            _detailViewState.value = _detailViewState.value.copy(
                centerTimeMs = entry.timestampMs,
                sessionStartTimeMs = if (entry.windowStartMs > 0L) entry.windowStartMs else entry.timestampMs - 3000L,
                sessionEndTimeMs = (if (entry.windowStartMs > 0L) entry.windowStartMs else entry.timestampMs - 3000L) +
                    ((entry.leadSamplesMv.size / entry.sampleRateHz.coerceAtLeast(1f)) * 1000f).toLong(),
                currentEventDescription = "Symptom: ${entry.tag}${if (entry.notes.isNotBlank()) " • ${entry.notes}" else ""}"
            )
            _selectedTab.value = AppTab.ECG_STRIP
            return
        }
        _detailViewState.value = _detailViewState.value.copy(
            centerTimeMs = entry.timestampMs,
            currentEventDescription = "Symptom: ${entry.tag}${if (entry.notes.isNotBlank()) " • ${entry.notes}" else ""}"
        )
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(entry.timestampMs, dur)
        _selectedTab.value = AppTab.ECG_STRIP
    }

    private suspend fun fetchEcgSnippetAround(sessionId: String, timestampMs: Long): Triple<List<EcgSample>, Long, Int> {
        val fromMs = timestampMs - 3000L
        val toMs = timestampMs + 3000L
        val dbSamples = if (sessionId != "live_unrecorded") {
            ecgRepository.getEcgSamplesInRange(sessionId, fromMs, toMs)
        } else emptyList()
        val chosen = if (dbSamples.isNotEmpty()) {
            dbSamples
        } else {
            PolarH10BleService.getLiveEcgSnapshot().filter { it.timestampMs in fromMs..toMs }
        }
        val winStart = chosen.firstOrNull()?.timestampMs ?: 0L
        val hrFromBeats = if (sessionId != "live_unrecorded") {
            val beats = ecgRepository.getBeatsInRange(sessionId, fromMs, toMs)
            val nearest = beats.minByOrNull { kotlin.math.abs(it.timestampMs - timestampMs) }
            if (nearest != null && nearest.rrIntervalMs in 200f..2500f) {
                (60000f / nearest.rrIntervalMs).roundToInt().coerceIn(25, 280)
            } else 0
        } else 0
        val hr = if (hrFromBeats > 0) hrFromBeats else if (kotlin.math.abs(System.currentTimeMillis() - timestampMs) < 15_000L) currentHeartRate.value else 0
        return Triple(chosen, winStart, hr)
    }

    private suspend fun loadSymptomsForSession(sessionId: String): List<SymptomEntry> {
        val loaded = ArrayList<SymptomEntry>()
        ecgRepository.forEachSymptomPage(sessionId, pageSize = 50) { page ->
            for (entity in page) {
                var samples = if (entity.ecgSnippetPayload.isNotEmpty()) {
                    HolterChunkCodec.decodeEcg(entity.ecgSnippetPayload)
                } else emptyList()
                var winStart = entity.windowStartMs
                if (samples.isEmpty() && sessionId != "live_unrecorded") {
                    samples = ecgRepository.getEcgSamplesInRange(sessionId, entity.timestampMs - 3000L, entity.timestampMs + 3000L)
                    if (samples.isNotEmpty()) winStart = samples.first().timestampMs
                }
                val mv = FloatArray(samples.size) { samples[it].filteredMv }
                val beatMarkers = if (mv.size >= 65) {
                    val tsArr = LongArray(samples.size) { samples[it].timestampMs }
                    val fs = entity.sampleRateHz.coerceAtLeast(1f)
                    val peaks = QrsDetector.detectRPeaks(mv, fs)
                    if (peaks.size >= 2) {
                        BeatClassifier.classify(
                            peaks = peaks,
                            signal = mv,
                            fs = fs,
                            startTimestampMs = if (winStart > 0L) winStart else tsArr.first(),
                            sampleTimestampsMs = tsArr
                        ).annotations
                    } else emptyList()
                } else emptyList()
                loaded.add(
                    SymptomEntry(
                        id = entity.id,
                        sessionId = entity.sessionId,
                        timestampMs = entity.timestampMs,
                        markedAtMs = entity.markedAtMs,
                        tag = entity.tag,
                        notes = entity.notes,
                        severity = entity.severity,
                        heartRateBpm = entity.heartRateBpm,
                        windowStartMs = winStart,
                        sampleRateHz = entity.sampleRateHz.coerceAtLeast(1f),
                        leadSamplesMv = mv,
                        beatMarkersInSnippet = beatMarkers
                    )
                )
            }
        }
        val sorted = loaded.sortedByDescending { it.timestampMs }
        _symptoms.value = sorted
        return sorted
    }

    fun analyzeFromBeginning(navigateToStrip: Boolean = true) {
        analysisSourceMode.value = AnalysisSourceMode.CURRENT_SESSION
        loadedSavedSession = null
        _hrHistory.value = PolarH10BleService.liveHrHistory.value

        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val samples = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
            if (samples.size < 130) return@launch

            val fs = 130f
            val raw = FloatArray(samples.size) { samples[it].microvolts / 1000f }
            val corrected = FloatArray(samples.size) { samples[it].filteredMv }
            val sampleTs = LongArray(samples.size) { samples[it].timestampMs }
            val startTime = sampleTs.first()
            val endTime = sampleTs.last()

            fullSignalRaw.value = raw
            fullSignalCorrected.value = corrected

            val peaks = QrsDetector.detectRPeaks(corrected, fs)
            val cls = BeatClassifier.classify(
                peaks = peaks,
                signal = corrected,
                fs = fs,
                startTimestampMs = startTime,
                bleContactDetected = bleSkinContactStatus.value,
                sampleTimestampsMs = sampleTs
            )
            val rawSnaps = PolarH10BleService.liveSnapshots.value.ifEmpty {
                BeatClassifier.extractLeadSnapshots(
                    events = cls.events,
                    annotations = cls.annotations,
                    signal = corrected,
                    fs = fs,
                    startTimestampMs = startTime,
                    windowDurationSeconds = 6.0f,
                    sampleTimestampsMs = sampleTs
                )
            }
            val marks = _falsePositives.value
            val filtered = filterFalsePositives(cls.annotations, cls.events, rawSnaps, marks)

            beatAnnotations.value = filtered.annotations
            rhythmEvents.value = filtered.events
            _capturedArrhythmias.value = filtered.snapshots
            _stHistory.value = cls.stHistory
            _stEvents.value = cls.stEvents
            _signalQuality.value = cls.signalQuality
            val svebTotal = filtered.annotations.count { it.beatType == BeatType.SVEB }
            val vebTotal = filtered.annotations.count { it.beatType == BeatType.VEB }
            _svebCount.value = svebTotal
            _vebCount.value = vebTotal
            val totalEctopies = svebTotal + vebTotal
            _totalExtrasystoles.value = totalEctopies

            val durationSec = ((endTime - startTime) / 1000L).coerceAtLeast(1L)
            _sessionDurationText.value = formatHms(durationSec)
            _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(startTime))
            _extrapolationPerDay.value = if (durationSec >= 60L) {
                ((totalEctopies.toDouble() / durationSec) * 86400.0).toInt()
            } else 0

            val waveRes = WaveAnalyzer.analyze(corrected, peaks, fs)
            _waveAnalysis.value = waveRes

            val rrArray = cls.annotations.map { it.rrIntervalMs }.toFloatArray()
            val timesArray = cls.annotations.map { it.timestampMs }.toLongArray()
            val ampArray = cls.annotations.map { it.rAmplitudeMv }.toFloatArray()
            val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
            _hrvResult.value = hrv

            val accSnap = PolarH10BleService.getLiveAccSnapshot()
            if (accSnap.isNotEmpty()) {
                _activityData.value = ActivityProcessor.process(
                    FloatArray(accSnap.size) { accSnap[it].magnitudeG },
                    LongArray(accSnap.size) { accSnap[it].timestampMs },
                    svebTotal,
                    vebTotal
                )
            }

            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = if (isRecording.value) "Active Holter Recording" else "Current ECG Session",
                startTimestampMs = startTime,
                durationSeconds = durationSec,
                sampleRateHz = fs,
                annotations = filtered.annotations,
                events = filtered.events,
                snapshots = filtered.snapshots,
                waveAnalysis = waveRes,
                hrvResult = hrv,
                hrHistory = _hrHistory.value,
                fullSignal = corrected,
                stEvents = cls.stEvents,
                stHistory = cls.stHistory,
                signalQuality = cls.signalQuality,
                symptoms = _symptoms.value
            )

            _detailViewState.value = _detailViewState.value.copy(
                centerTimeMs = startTime,
                sessionStartTimeMs = startTime,
                sessionEndTimeMs = endTime,
                currentEventDescription = "Holter Analysis ($totalEctopies total ectopies)"
            )
            val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
            updateVisibleWindow(startTime, dur)
            if (navigateToStrip) {
                _selectedTab.value = AppTab.ECG_STRIP
            }
        }
    }

    fun rebuildHolterReportFromAvailableData() {
        val saved = loadedSavedSession
        if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING && saved != null) {
            loadSavedSession(saved, targetTab = null)
            return
        }
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val fs = 130f
            val live = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
            val signal = if (fullSignalCorrected.value.isNotEmpty()) {
                fullSignalCorrected.value
            } else {
                FloatArray(live.size) { live[it].filteredMv }
            }
            val startMs = when {
                _detailViewState.value.sessionStartTimeMs > 0L -> _detailViewState.value.sessionStartTimeMs
                live.isNotEmpty() -> live.first().timestampMs
                PolarH10BleService.liveStreamStartMs.value > 0L -> PolarH10BleService.liveStreamStartMs.value
                else -> 0L
            }
            val endMs = when {
                live.isNotEmpty() -> live.last().timestampMs
                _detailViewState.value.sessionEndTimeMs > startMs -> _detailViewState.value.sessionEndTimeMs
                else -> startMs
            }
            val durSec = when {
                endMs > startMs -> ((endMs - startMs) / 1000L).coerceAtLeast(1L)
                recordingDurationSeconds.value > 0L -> recordingDurationSeconds.value
                else -> 0L
            }
            val snaps = if (_capturedArrhythmias.value.isNotEmpty()) {
                _capturedArrhythmias.value
            } else {
                PolarH10BleService.liveSnapshots.value.filterNot {
                    FalsePositiveMatcher.matchesSnapshot(it, _falsePositives.value)
                }
            }

            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = "Polar H10 Holter Session",
                startTimestampMs = startMs,
                durationSeconds = durSec,
                sampleRateHz = fs,
                annotations = beatAnnotations.value,
                events = rhythmEvents.value,
                snapshots = snaps,
                waveAnalysis = _waveAnalysis.value,
                hrvResult = _hrvResult.value,
                hrHistory = _hrHistory.value,
                fullSignal = signal,
                stEvents = _stEvents.value,
                stHistory = _stHistory.value,
                signalQuality = _signalQuality.value,
                symptoms = _symptoms.value
            )
        }
    }

    fun exportSnapshotPdf(context: Context, snapshot: ArrhythmiaSnapshot, openOrShare: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                val file = HolterPdfExporter.exportSnapshotPdf(context, snapshot)
                _pendingSavePdfFile.value = file
                _pdfExportStatus.value = "PDF ready: ${file.name}"
                if (openOrShare) {
                    withContext(Dispatchers.Main) {
                        HolterPdfExporter.sharePdf(context, file, "ECG Snapshot: ${snapshot.title}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Snapshot PDF export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "PDF export error: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    fun exportHolterReportPdf(context: Context, openOrShare: Boolean = true, prepareForSaveOnly: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                val summary = _holterReport.value ?: run {
                    val fs = 130f
                    val live = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
                    val signal = if (fullSignalCorrected.value.isNotEmpty()) fullSignalCorrected.value else FloatArray(live.size) { live[it].filteredMv }
                    val startMs = when {
                        _detailViewState.value.sessionStartTimeMs > 0L -> _detailViewState.value.sessionStartTimeMs
                        live.isNotEmpty() -> live.first().timestampMs
                        PolarH10BleService.liveStreamStartMs.value > 0L -> PolarH10BleService.liveStreamStartMs.value
                        else -> 0L
                    }
                    val endMs = if (live.isNotEmpty()) live.last().timestampMs else _detailViewState.value.sessionEndTimeMs
                    val durSec = if (endMs > startMs) ((endMs - startMs) / 1000L).coerceAtLeast(1L) else recordingDurationSeconds.value.coerceAtLeast(0L)
                    HolterReportBuilder.build(
                        sessionTitle = "Polar H10 Holter Report",
                        startTimestampMs = startMs,
                        durationSeconds = durSec,
                        sampleRateHz = fs,
                        annotations = beatAnnotations.value,
                        events = rhythmEvents.value,
                        snapshots = if (_capturedArrhythmias.value.isNotEmpty()) {
                            _capturedArrhythmias.value
                        } else {
                            PolarH10BleService.liveSnapshots.value.filterNot {
                                FalsePositiveMatcher.matchesSnapshot(it, _falsePositives.value)
                            }
                        },
                        waveAnalysis = _waveAnalysis.value,
                        hrvResult = _hrvResult.value,
                        hrHistory = _hrHistory.value,
                        fullSignal = signal,
                        stEvents = _stEvents.value,
                        stHistory = _stHistory.value,
                        signalQuality = _signalQuality.value,
                        symptoms = _symptoms.value
                    )
                }
                _holterReport.value = summary
                val persisted = loadedSavedSession
                val file = if (persisted != null) {
                    HolterPdfExporter.exportHolterReportPdfPaged(context, ecgRepository, persisted, summary)
                } else {
                    HolterPdfExporter.exportHolterReportPdf(context, summary)
                }
                _pendingSavePdfFile.value = file
                _pdfExportStatus.value = "Holter Report PDF exported: ${file.name}"
                if (openOrShare && !prepareForSaveOnly) {
                    withContext(Dispatchers.Main) {
                        HolterPdfExporter.sharePdf(context, file, "Holter Report: ${summary.sessionTitle}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Holter PDF export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "Holter PDF error: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    fun copyPendingPdfToUri(context: Context, destinationUri: Uri) {
        val sourceFile = _pendingSavePdfFile.value ?: return
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                context.contentResolver.openOutputStream(destinationUri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                }
                _pdfExportStatus.value = "Saved PDF to device storage (${sourceFile.name})"
            } catch (e: Exception) {
                Log.e(TAG, "Failed saving PDF to chosen URI: ${e.message}", e)
                _pdfExportStatus.value = "Save failed: ${e.localizedMessage ?: "Unable to write file"}"
            }
        }
    }

    fun clearPdfExportStatus() {
        _pdfExportStatus.value = null
    }

    /**
     * Streams ECG_, ACC_, and HR_ CSV files straight from Room chunks to Holter/<YYYY-MM-DD>/
     * without loading 24-48 h sessions into RAM. Falls back to the bounded 60 s live ring if
     * no persisted session is active or selected.
     */
    fun exportCurrentHolterFolder() {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                val targetSession = loadedSavedSession
                    ?: PolarH10BleService.activeSessionId.value?.let { ecgRepository.getSessionById(it) }
                    ?: PolarH10BleService.lastCompletedSessionId.value?.let { ecgRepository.getSessionById(it) }

                if (targetSession != null) {
                    val res = HolterDataExporter.exportSessionFromRepository(
                        context = getApplication(),
                        repository = ecgRepository,
                        session = targetSession
                    )
                    _lastHolterExportFolder.value = res.folderDisplayPath
                    _pdfExportStatus.value = "Exported ECG/ACC/HR to ${res.folderDisplayPath}"
                    return@launch
                }

                val live = PolarH10BleService.getLiveEcgSnapshot()
                val accSnap = PolarH10BleService.getLiveAccSnapshot()
                val hrSnap = PolarH10BleService.liveHrHistory.value.map {
                    HrLogSample(it.first, it.second, bleSkinContactStatus.value)
                }
                if (live.isEmpty() && accSnap.isEmpty() && hrSnap.isEmpty()) {
                    _pdfExportStatus.value = "No Polar H10 data available to export yet"
                    return@launch
                }
                val startMs = live.firstOrNull()?.timestampMs ?: System.currentTimeMillis()
                val res = HolterDataExporter.exportSession(
                    context = getApplication(),
                    sessionStartMs = startMs,
                    ecgTimestampsMs = LongArray(live.size) { live[it].timestampMs },
                    ecgRawMicrovolts = FloatArray(live.size) { live[it].microvolts },
                    ecgFilteredMv = FloatArray(live.size) { live[it].filteredMv },
                    accSamples = accSnap,
                    hrSamples = hrSnap
                )
                _lastHolterExportFolder.value = res.folderDisplayPath
                _pdfExportStatus.value = "Exported ECG/ACC/HR to ${res.folderDisplayPath}"
            } catch (e: Exception) {
                Log.e(TAG, "Holter folder export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "Holter export failed: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    // ---- v1.8.1 Feature Actions ----

    fun setTrendGrouping(grouping: TrendGrouping) {
        _trendGrouping.value = grouping
        _longTermTrends.value = LongTermTrendsCalculator.compute(savedSessions.value, grouping)
    }

    fun requestPreRecordingCheck() {
        val live = PolarH10BleService.getLiveEcgSnapshot(maxSamples = 520)
        val samplesMv = FloatArray(live.size) { live[it].filteredMv }
        val connected = connectionState.value is BleConnectionState.Connected
        _preRecordingCheck.value = PreRecordingSignalCheck.evaluate(
            recentSamplesMv = samplesMv,
            sampleRateHz = 130f,
            isConnected = connected,
            bleContactDetected = bleSkinContactStatus.value,
            heartRateBpm = currentHeartRate.value
        )
    }

    fun dismissPreRecordingCheck() {
        _preRecordingCheck.value = null
    }

    fun confirmStartRecordingFromCheck() {
        _preRecordingCheck.value = null
        analysisSourceMode.value = AnalysisSourceMode.CURRENT_SESSION
        PolarH10BleService.sendCommand(getApplication(), PolarH10BleService.ACTION_START_RECORDING)
    }

    fun startHrrExercise() {
        _hrrState.value = HeartRateRecoveryTracker.startExercise(System.currentTimeMillis(), currentHeartRate.value)
    }

    fun startHrrRecovery() {
        _hrrState.value = HeartRateRecoveryTracker.startRecovery(_hrrState.value, System.currentTimeMillis(), currentHeartRate.value)
    }

    fun resetHrr() {
        _hrrState.value = HeartRateRecoveryTracker.reset()
    }

    private fun startHrrTickerLoop() {
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            while (isActive) {
                delay(1000L)
                val st = _hrrState.value
                if (st.stage == HrrStage.EXERCISING || st.stage == HrrStage.RECOVERING) {
                    _hrrState.value = HeartRateRecoveryTracker.onHeartRateTick(
                        state = st,
                        nowMs = System.currentTimeMillis(),
                        hrBpm = currentHeartRate.value
                    )
                }
            }
        }
    }

    fun prepareEdfExport(session: RecordingSessionEntity? = null): String {
        val target = session
            ?: loadedSavedSession
            ?: savedSessions.value.firstOrNull { it.sessionId == PolarH10BleService.activeSessionId.value }
        pendingEdfSession = target
        val ts = target?.startTimestampMs ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(ts))
        return "PolarH10_ECG_${stamp}.edf"
    }

    fun exportPendingEdfToUri(context: Context, destinationUri: Uri) {
        val targetSession = pendingEdfSession
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                val out = context.contentResolver.openOutputStream(destinationUri)
                    ?: run {
                        _pdfExportStatus.value = "EDF export failed: unable to open file"
                        return@launch
                    }
                val result = out.use { stream ->
                    if (targetSession != null) {
                        EdfExporter.exportSessionFromRepository(stream, ecgRepository, targetSession)
                    } else {
                        val live = PolarH10BleService.getLiveEcgSnapshot()
                        if (live.isEmpty()) {
                            null
                        } else {
                            EdfExporter.writeSamples(
                                out = stream,
                                samples = live,
                                sessionTitle = "LiveSession",
                                startTimestampMs = live.first().timestampMs,
                                sampleRateHz = EdfExporter.DEFAULT_SAMPLE_RATE_HZ
                            )
                        }
                    }
                }
                if (result == null) {
                    _pdfExportStatus.value = "No ECG samples available to export yet"
                } else {
                    _pdfExportStatus.value = "Exported EDF (${result.durationSeconds}s, ${result.samplesWritten} samples)"
                }
            } catch (e: Exception) {
                Log.e(TAG, "EDF export failed: ${e.message}", e)
                _pdfExportStatus.value = "EDF export error: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    private fun formatTime(ms: Long): String {
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))
    }

    private fun formatHms(durationSeconds: Long): String {
        val h = durationSeconds / 3600
        val m = (durationSeconds % 3600) / 60
        val s = durationSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    override fun onCleared() {
        // Intentionally does NOT stop PolarH10BleService or disconnect BLE:
        // 24-48 h recording survives UI destruction and Activity recreation.
        super.onCleared()
    }

    companion object {
        private const val TAG = "MainViewModel"
    }
}
