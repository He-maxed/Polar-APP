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
import com.example.data.HolterDataExporter
import com.example.data.RecordingSessionEntity
import com.example.dsp.ActivityProcessor
import com.example.dsp.BeatClassifier
import com.example.dsp.HolterReportBuilder
import com.example.dsp.HrvCalculator
import com.example.dsp.QrsDetector
import com.example.dsp.WaveAnalyzer
import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.HolterReportSummary
import com.example.model.HrLogSample
import com.example.model.HrvResult
import com.example.model.PhysicalActivityData
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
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
    LIVE_OSCILLOSCOPE("Live ECG"),
    PERIODIC("Analysis"),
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

    // Bounded <= 60 s preview signal for fallbacks (never full 24-48 h session!)
    val fullSignalRaw = MutableStateFlow(FloatArray(0))
    val fullSignalCorrected = MutableStateFlow(FloatArray(0))
    val beatAnnotations = MutableStateFlow<List<BeatAnnotation>>(emptyList())
    val rhythmEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())

    private val _capturedArrhythmias = MutableStateFlow<List<ArrhythmiaSnapshot>>(emptyList())
    val capturedArrhythmias: StateFlow<List<ArrhythmiaSnapshot>> = _capturedArrhythmias.asStateFlow()

    private val _holterReport = MutableStateFlow<HolterReportSummary?>(null)
    val holterReport: StateFlow<HolterReportSummary?> = _holterReport.asStateFlow()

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

        startCurrentSessionRefreshLoop()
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
                    val liveSamples = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
                    if (liveSamples.size < 260) continue

                    val fs = 130f
                    val sig = FloatArray(liveSamples.size) { liveSamples[it].filteredMv }
                    val raw = FloatArray(liveSamples.size) { liveSamples[it].microvolts / 1000f }
                    val startMs = liveSamples.first().timestampMs
                    val endMs = liveSamples.last().timestampMs

                    val peaks = QrsDetector.detectRPeaks(sig, fs)
                    if (peaks.size < 2) continue

                    val cls = BeatClassifier.classify(
                        peaks = peaks,
                        signal = sig,
                        fs = fs,
                        startTimestampMs = startMs,
                        bleContactDetected = bleSkinContactStatus.value
                    )
                    val waveRes = WaveAnalyzer.analyze(sig, peaks, fs)
                    val rrArray = cls.annotations.map { it.rrIntervalMs }.toFloatArray()
                    val timesArray = cls.annotations.map { it.timestampMs }.toLongArray()
                    val ampArray = cls.annotations.map { it.rAmplitudeMv }.toFloatArray()
                    val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)

                    val liveSnaps = PolarH10BleService.liveSnapshots.value
                    val liveEvents = PolarH10BleService.liveRhythmEvents.value

                    val svebTotal = maxOf(
                        cls.svebCount,
                        liveSnaps.count { it.type == RhythmEventType.PAC_ISOLATED || it.type == RhythmEventType.SVEB_RUN }
                    )
                    val vebTotal = maxOf(
                        cls.vebCount,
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

                    val durSec = if (isRecording.value) {
                        recordingDurationSeconds.value.coerceAtLeast((sig.size / fs).toLong())
                    } else {
                        ((endMs - effectiveStart) / 1000L).coerceAtLeast((sig.size / fs).toLong())
                    }

                    fullSignalRaw.value = raw
                    fullSignalCorrected.value = sig
                    beatAnnotations.value = cls.annotations
                    rhythmEvents.value = if (liveEvents.isNotEmpty()) liveEvents else cls.events.filter { it.type.isArrhythmia }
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
                        annotations = cls.annotations,
                        events = rhythmEvents.value,
                        snapshots = liveSnaps,
                        waveAnalysis = waveRes,
                        hrvResult = hrv,
                        hrHistory = _hrHistory.value,
                        fullSignal = sig,
                        stEvents = cls.stEvents,
                        stHistory = cls.stHistory,
                        signalQuality = cls.signalQuality
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Current session analysis refresh handled safely: ${e.message}")
                }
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
            if (loadedSavedSession?.sessionId == sessionId) {
                loadedSavedSession = null
            }
        }
    }

    fun setAnalysisSourceMode(mode: AnalysisSourceMode) {
        analysisSourceMode.value = mode
        if (mode == AnalysisSourceMode.CURRENT_SESSION) {
            loadedSavedSession = null
            analyzeFromBeginning(navigateToStrip = false)
        }
    }

    /**
     * Loads a saved session (chunked v3 or legacy v2) using bounded <= 60 s windows from Room.
     */
    fun loadSavedSession(session: RecordingSessionEntity, targetTab: AppTab? = null) {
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

            // Read ONLY up to 60 s for preview analysis (keeps memory strictly bounded even on 48 h recordings!)
            val previewSamples = ecgRepository.getLatestEcgSamples(session.sessionId, HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
            val previewCorrected = FloatArray(previewSamples.size) { previewSamples[it].filteredMv }
            val previewRaw = FloatArray(previewSamples.size) { previewSamples[it].microvolts / 1000f }
            val previewStartMs = previewSamples.firstOrNull()?.timestampMs ?: startMs

            fullSignalCorrected.value = previewCorrected
            fullSignalRaw.value = previewRaw

            val logs = ecgRepository.getDetectionLogsList(session.sessionId)
            val logEvents = logs.mapNotNull { log ->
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

            if (previewCorrected.size >= 260) {
                val peaks = QrsDetector.detectRPeaks(previewCorrected, fs)
                val cls = BeatClassifier.classify(peaks, previewCorrected, fs, previewStartMs)
                val snapshots = BeatClassifier.extractLeadSnapshots(
                    events = cls.events,
                    annotations = cls.annotations,
                    signal = previewCorrected,
                    fs = fs,
                    startTimestampMs = previewStartMs,
                    windowDurationSeconds = 6.0f
                )
                beatAnnotations.value = cls.annotations
                rhythmEvents.value = if (logEvents.isNotEmpty()) logEvents else cls.events
                _capturedArrhythmias.value = snapshots
                _stHistory.value = cls.stHistory
                _stEvents.value = cls.stEvents
                _signalQuality.value = cls.signalQuality

                val sveb = maxOf(session.svebCount, cls.svebCount)
                val veb = maxOf(session.vebCount, cls.vebCount)
                val total = sveb + veb
                _svebCount.value = sveb
                _vebCount.value = veb
                _totalExtrasystoles.value = total
                _extrapolationPerDay.value = if (session.durationSeconds >= 60L) {
                    ((total.toDouble() / session.durationSeconds.toDouble()) * 86400.0).toInt()
                } else 0

                val waveRes = WaveAnalyzer.analyze(previewCorrected, peaks, fs)
                _waveAnalysis.value = waveRes

                val rrArray = cls.annotations.map { it.rrIntervalMs }.toFloatArray()
                val timesArray = cls.annotations.map { it.timestampMs }.toLongArray()
                val ampArray = cls.annotations.map { it.rAmplitudeMv }.toFloatArray()
                val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
                _hrvResult.value = hrv

                val hrPoints = ArrayList<Pair<Long, Int>>()
                ecgRepository.forEachHrChunk(session.sessionId) { _, chunk ->
                    for (h in chunk) {
                        if (h.heartRateBpm > 0 && (hrPoints.isEmpty() || h.timestampMs - hrPoints.last().first >= 30_000L)) {
                            hrPoints.add(Pair(h.timestampMs, h.heartRateBpm))
                        }
                    }
                }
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
                    startTimestampMs = session.startTimestampMs,
                    durationSeconds = session.durationSeconds.coerceAtLeast(1L),
                    sampleRateHz = fs,
                    annotations = cls.annotations,
                    events = rhythmEvents.value,
                    snapshots = snapshots,
                    waveAnalysis = waveRes,
                    hrvResult = hrv,
                    hrHistory = hrPoints,
                    fullSignal = previewCorrected,
                    stEvents = cls.stEvents,
                    stHistory = cls.stHistory,
                    signalQuality = cls.signalQuality
                )
            } else {
                _svebCount.value = session.svebCount
                _vebCount.value = session.vebCount
                _totalExtrasystoles.value = session.svebCount + session.vebCount
                rhythmEvents.value = logEvents
                _holterReport.value = HolterReportBuilder.build(
                    sessionTitle = "${session.title} [${session.status}]",
                    startTimestampMs = session.startTimestampMs,
                    durationSeconds = session.durationSeconds.coerceAtLeast(1L),
                    sampleRateHz = fs,
                    annotations = emptyList(),
                    events = logEvents,
                    snapshots = emptyList(),
                    waveAnalysis = null,
                    hrvResult = null,
                    hrHistory = emptyList(),
                    fullSignal = previewCorrected
                )
            }

            _detailViewState.value = _detailViewState.value.copy(
                sessionStartTimeMs = startMs,
                sessionEndTimeMs = endMs,
                centerTimeMs = startMs,
                currentEventDescription = "${session.title} (${session.status})"
            )
            val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
            updateVisibleWindow(startMs, dur)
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
                if (samples.isNotEmpty()) {
                    val raw = FloatArray(samples.size) { samples[it].microvolts / 1000f }
                    val corr = FloatArray(samples.size) { samples[it].filteredMv }
                    val ts = LongArray(samples.size) { samples[it].timestampMs }
                    windowSignal.value = if (_detailViewState.value.baselineCorrectionEnabled) corr else raw
                    windowTimestamps.value = ts
                    windowAnnotations.value = beatAnnotations.value.filter { it.timestampMs in startMs..endMs }
                    return@launch
                }
                fallbackWindowFromLiveRing(startMs, endMs, effectiveDur)
            }
        } else {
            fallbackWindowFromLiveRing(startMs, endMs, effectiveDur)
        }
    }

    private fun fallbackWindowFromLiveRing(startMs: Long, endMs: Long, effectiveDur: Float) {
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

    fun bookmarkSymptomSnippet(tag: String = "Symptom Bookmark") {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val snippet = PolarH10BleService.getLiveEcgSnapshot(maxSamples = 780) // 6s @ 130Hz
            val snippetSamples = FloatArray(snippet.size) { snippet[it].filteredMv }
            val now = System.currentTimeMillis()
            val hr = currentHeartRate.value
            val sid = PolarH10BleService.activeSessionId.value ?: loadedSavedSession?.sessionId ?: "live_unrecorded"
            val log = DetectionLogEntity(
                sessionId = sid,
                timestampMs = now,
                eventType = "SYMPTOM_SNIPPET",
                hrBpm = hr,
                rrIntervalMs = if (hr > 0) (60000f / hr) else 0f,
                rAmplitudeMv = if (snippetSamples.isNotEmpty()) snippetSamples.maxOrNull() ?: 0f else 0f,
                description = "Patient Holter Snippet: $tag at ${formatTime(now)}",
                severity = "WARNING"
            )
            ecgRepository.logDetectionEvent(log)

            if (snippetSamples.size >= 65) {
                val winStart = snippet.firstOrNull()?.timestampMs ?: (now - ((snippetSamples.size / 130f) * 1000f).toLong())
                val peaks = QrsDetector.detectRPeaks(snippetSamples, 130f)
                val cls = if (peaks.size >= 2) BeatClassifier.classify(peaks, snippetSamples, 130f, winStart) else null
                val snap = ArrhythmiaSnapshot(
                    id = "bookmark_$now",
                    type = RhythmEventType.PAC_ISOLATED,
                    title = "Patient Symptom Bookmark: $tag",
                    details = "Captured 6s ECG Lead strip manually tagged '$tag' (HR $hr bpm)",
                    eventTimestampMs = now,
                    endTimestampMs = now,
                    durationSeconds = snippetSamples.size / 130f,
                    windowStartMs = winStart,
                    sampleRateHz = 130f,
                    leadSamplesMv = snippetSamples,
                    beatMarkersInSnippet = cls?.annotations ?: emptyList(),
                    heartRateBpm = hr,
                    qrsWidthMs = cls?.annotations?.lastOrNull()?.qrsWidthMs ?: 0f,
                    rrIntervalMs = if (hr > 0) 60000f / hr else 0f,
                    couplingRatioPercent = 100,
                    compensatoryPauseMs = 0f
                )
                PolarH10BleService.addLiveSnapshot(snap)
                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                    _capturedArrhythmias.value = PolarH10BleService.liveSnapshots.value
                }
            }
        }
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
            val startTime = samples.first().timestampMs
            val endTime = samples.last().timestampMs

            fullSignalRaw.value = raw
            fullSignalCorrected.value = corrected

            val peaks = QrsDetector.detectRPeaks(corrected, fs)
            val cls = BeatClassifier.classify(
                peaks = peaks,
                signal = corrected,
                fs = fs,
                startTimestampMs = startTime,
                bleContactDetected = bleSkinContactStatus.value
            )
            val snaps = PolarH10BleService.liveSnapshots.value.ifEmpty {
                BeatClassifier.extractLeadSnapshots(cls.events, cls.annotations, corrected, fs, startTime, 6.0f)
            }

            beatAnnotations.value = cls.annotations
            rhythmEvents.value = cls.events
            _capturedArrhythmias.value = snaps
            _stHistory.value = cls.stHistory
            _stEvents.value = cls.stEvents
            _signalQuality.value = cls.signalQuality
            _svebCount.value = cls.svebCount
            _vebCount.value = cls.vebCount
            val totalEctopies = cls.svebCount + cls.vebCount
            _totalExtrasystoles.value = totalEctopies

            val durationSec = (corrected.size / fs).toLong().coerceAtLeast(1L)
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
                    cls.svebCount,
                    cls.vebCount
                )
            }

            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = if (isRecording.value) "Active Holter Recording" else "Current ECG Session",
                startTimestampMs = startTime,
                durationSeconds = durationSec,
                sampleRateHz = fs,
                annotations = cls.annotations,
                events = cls.events,
                snapshots = snaps,
                waveAnalysis = waveRes,
                hrvResult = hrv,
                hrHistory = _hrHistory.value,
                fullSignal = corrected,
                stEvents = cls.stEvents,
                stHistory = cls.stHistory,
                signalQuality = cls.signalQuality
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
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val fs = 130f
            val signal = if (fullSignalCorrected.value.isNotEmpty()) {
                fullSignalCorrected.value
            } else {
                val live = PolarH10BleService.getLiveEcgSnapshot(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
                FloatArray(live.size) { live[it].filteredMv }
            }
            val startMs = when {
                _detailViewState.value.sessionStartTimeMs > 0L -> _detailViewState.value.sessionStartTimeMs
                PolarH10BleService.liveStreamStartMs.value > 0L -> PolarH10BleService.liveStreamStartMs.value
                else -> 0L
            }
            val durSec = if (signal.isNotEmpty()) (signal.size / fs).toLong().coerceAtLeast(1L) else recordingDurationSeconds.value.coerceAtLeast(0L)
            val snaps = if (_capturedArrhythmias.value.isNotEmpty()) _capturedArrhythmias.value else PolarH10BleService.liveSnapshots.value

            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) "Saved Holter Recording" else "Polar H10 Holter Session",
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
                signalQuality = _signalQuality.value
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
                        PolarH10BleService.liveStreamStartMs.value > 0L -> PolarH10BleService.liveStreamStartMs.value
                        else -> 0L
                    }
                    val durSec = if (signal.isNotEmpty()) (signal.size / fs).toLong().coerceAtLeast(1L) else 0L
                    HolterReportBuilder.build(
                        sessionTitle = "Polar H10 Holter Report",
                        startTimestampMs = startMs,
                        durationSeconds = durSec,
                        sampleRateHz = fs,
                        annotations = beatAnnotations.value,
                        events = rhythmEvents.value,
                        snapshots = if (_capturedArrhythmias.value.isNotEmpty()) _capturedArrhythmias.value else PolarH10BleService.liveSnapshots.value,
                        waveAnalysis = _waveAnalysis.value,
                        hrvResult = _hrvResult.value,
                        hrHistory = _hrHistory.value,
                        fullSignal = signal,
                        stEvents = _stEvents.value,
                        stHistory = _stHistory.value,
                        signalQuality = _signalQuality.value
                    )
                }
                _holterReport.value = summary
                val file = HolterPdfExporter.exportHolterReportPdf(context, summary)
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
