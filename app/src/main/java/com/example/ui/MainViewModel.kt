package com.example.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ble.BleConnectionState
import com.example.ble.HolterTelemetry
import com.example.ble.PolarBleSdkWrapper
import com.example.ble.PolarH10BleManager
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
import com.example.dsp.SignalQualityAnalyzer
import com.example.dsp.WaveAnalyzer
import com.example.model.AccSample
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
import com.example.model.SignalQualityState
import com.example.model.SignalQualityStatus
import com.example.model.StSegmentPoint
import com.example.model.WaveAnalysisResult
import com.example.report.HolterPdfExporter
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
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
import kotlin.math.abs
import kotlin.math.roundToInt

private const val DISPLAY_FRAME_INTERVAL_MS = 66L
private const val MAX_LIVE_SNAPSHOTS = 250

private data class LiveDisplayFrame(val buffer: FloatArray)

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

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val vmExceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e("MainViewModel", "Recovered from background coroutine error: ${t.message}", t)
    }

    private val db = AppDatabase.getDatabase(application)
    val ecgRepository = EcgRepository(db.sessionDao(), db.ecgDataPointDao(), db.detectionLogDao())

    // Official Polar BLE SDK Wrapper (Primary)
    val polarSdkWrapper = PolarBleSdkWrapper(application)
    // Direct BLE fallback driver (invoked ONLY if SDK discovery fails/times out)
    val bleManager = PolarH10BleManager(application)

    // Unified Connection State & Telemetry (Connected > Connecting > Scanning > Error > Disconnected)
    val connectionState: StateFlow<BleConnectionState> = combine(
        polarSdkWrapper.connectionState,
        bleManager.connectionState
    ) { sdkState, nativeState ->
        when {
            sdkState is BleConnectionState.Connected -> sdkState
            nativeState is BleConnectionState.Connected -> nativeState
            sdkState is BleConnectionState.Connecting -> sdkState
            nativeState is BleConnectionState.Connecting -> nativeState
            sdkState is BleConnectionState.Scanning -> sdkState
            nativeState is BleConnectionState.Scanning -> nativeState
            sdkState is BleConnectionState.Error -> sdkState
            nativeState is BleConnectionState.Error -> nativeState
            else -> BleConnectionState.Disconnected
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BleConnectionState.Disconnected)

    val batteryLevel: StateFlow<Int> = combine(
        polarSdkWrapper.batteryLevel,
        bleManager.batteryLevel
    ) { b1, b2 ->
        if (b1 > 0) b1 else b2
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val currentHeartRate: StateFlow<Int> = combine(
        polarSdkWrapper.currentHeartRate,
        bleManager.currentHeartRate
    ) { h1, h2 ->
        if (h1 > 0) h1 else h2
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val bleSkinContactStatus: StateFlow<Boolean?> = combine(
        polarSdkWrapper.skinContactStatus,
        bleManager.skinContactStatus,
        connectionState
    ) { sdkContact, nativeContact, conn ->
        if (conn is BleConnectionState.Connected) sdkContact ?: nativeContact else null
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val savedSessions: StateFlow<List<RecordingSessionEntity>> = ecgRepository.allSessions
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Start cleanly on Live ECG view; Analysis / Holter / Recordings remain strictly separated
    private val _selectedTab = MutableStateFlow(AppTab.LIVE_OSCILLOSCOPE)
    val selectedTab: StateFlow<AppTab> = _selectedTab.asStateFlow()

    // Recording session state
    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordingDurationSeconds = MutableStateFlow(0L)
    val recordingDurationSeconds: StateFlow<Long> = _recordingDurationSeconds.asStateFlow()

    // Active Holter Analysis Data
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

    // Detailed Strip Reviewer State
    private val _detailViewState = MutableStateFlow(DetailedEcgViewState())
    val detailViewState: StateFlow<DetailedEcgViewState> = _detailViewState.asStateFlow()

    // Windowed signal and annotations for lightweight ECG strip rendering
    val windowSignal = MutableStateFlow(FloatArray(0))
    val windowAnnotations = MutableStateFlow<List<BeatAnnotation>>(emptyList())
    val windowTimestamps = MutableStateFlow<LongArray>(LongArray(0))

    // Full session signal and annotations
    val fullSignalRaw = MutableStateFlow(FloatArray(0))
    val fullSignalCorrected = MutableStateFlow(FloatArray(0))
    val beatAnnotations = MutableStateFlow<List<BeatAnnotation>>(emptyList())
    val rhythmEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())

    // Captured Arrhythmia Lead Snapshots (PVC, PAC, SVT, Couplets, VT, Pauses, AFib)
    private val _capturedArrhythmias = MutableStateFlow<List<ArrhythmiaSnapshot>>(emptyList())
    val capturedArrhythmias: StateFlow<List<ArrhythmiaSnapshot>> = _capturedArrhythmias.asStateFlow()

    // Live-only captured snapshots & events (isolated from saved recording analysis)
    private val _liveSnapshots = MutableStateFlow<List<ArrhythmiaSnapshot>>(emptyList())
    val liveSnapshots: StateFlow<List<ArrhythmiaSnapshot>> = _liveSnapshots.asStateFlow()

    private val _liveRhythmEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())
    val liveRhythmEvents: StateFlow<List<RhythmEvent>> = _liveRhythmEvents.asStateFlow()

    // Full Holter Report Summary
    private val _holterReport = MutableStateFlow<HolterReportSummary?>(null)
    val holterReport: StateFlow<HolterReportSummary?> = _holterReport.asStateFlow()

    // PDF export UI feedback
    private val _pdfExportStatus = MutableStateFlow<String?>(null)
    val pdfExportStatus: StateFlow<String?> = _pdfExportStatus.asStateFlow()

    private val _pendingSavePdfFile = MutableStateFlow<File?>(null)
    val pendingSavePdfFile: StateFlow<File?> = _pendingSavePdfFile.asStateFlow()

    private val _lastHolterExportFolder = MutableStateFlow<String?>(null)
    val lastHolterExportFolder: StateFlow<String?> = _lastHolterExportFolder.asStateFlow()

    // Heart Rate history (timestampMs to BPM) for trend chart
    private val _hrHistory = MutableStateFlow<List<Pair<Long, Int>>>(emptyList())
    val hrHistory: StateFlow<List<Pair<Long, Int>>> = _hrHistory.asStateFlow()

    // Dedicated ST-Segment Trend & Events (strictly separated from arrhythmia counts/charts)
    private val _stHistory = MutableStateFlow<List<StSegmentPoint>>(emptyList())
    val stHistory: StateFlow<List<StSegmentPoint>> = _stHistory.asStateFlow()

    private val _stEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())
    val stEvents: StateFlow<List<RhythmEvent>> = _stEvents.asStateFlow()

    // Live Skin Contact & Motion/EMG Artifact Status
    private val _signalQuality = MutableStateFlow(SignalQualityStatus())
    val signalQuality: StateFlow<SignalQualityStatus> = _signalQuality.asStateFlow()
    private var lastQualityCheckTimeMs = 0L

    // Wave Analysis Result
    private val _waveAnalysis = MutableStateFlow<WaveAnalysisResult?>(null)
    val waveAnalysis: StateFlow<WaveAnalysisResult?> = _waveAnalysis.asStateFlow()

    // HRV & EDR Result
    private val _hrvResult = MutableStateFlow<HrvResult?>(null)
    val hrvResult: StateFlow<HrvResult?> = _hrvResult.asStateFlow()

    // Activity Data
    private val _activityData = MutableStateFlow<PhysicalActivityData?>(null)
    val activityData: StateFlow<PhysicalActivityData?> = _activityData.asStateFlow()

    // Analysis Source Mode (Current Session vs Saved Recording)
    val analysisSourceMode = MutableStateFlow(AnalysisSourceMode.CURRENT_SESSION)

    private val bufferSize = 7800
    private val _liveOscilloscopeBuffer = MutableStateFlow(FloatArray(0))
    val liveOscilloscopeBuffer: StateFlow<FloatArray> = _liveOscilloscopeBuffer.asStateFlow()

    private val displayHistory = ArrayDeque<Float>(bufferSize)
    private val displayTimestamps = ArrayDeque<Long>(bufferSize)
    private val displayHistoryLock = Any()
    private var lastDisplayFrameTimeMs = 0L
    @Volatile
    private var isDisplayFlowSuspended = false
    private val _liveDisplayFrames = MutableSharedFlow<LiveDisplayFrame>(
        replay = 1,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val liveDisplayFrames: SharedFlow<LiveDisplayFrame> = _liveDisplayFrames.asSharedFlow()

    private val _isLivePaused = MutableStateFlow(false)
    val isLivePaused: StateFlow<Boolean> = _isLivePaused.asStateFlow()

    // Live capture accumulation (never drops detected PVCs, PACs, SVTs across sliding windows)
    private val liveCaptureLock = Any()
    private val liveSnapshotAccumulator = ArrayList<ArrhythmiaSnapshot>()
    private val liveEventAccumulator = ArrayList<RhythmEvent>()
    @Volatile
    private var liveStreamStartMs: Long = 0L

    // Real recorded stream accumulation & continuous Room flush with thread safety
    private val sampleLock = Any()
    private val recordedRawSamples = ArrayList<Float>()
    private val recordedRawMicrovolts = ArrayList<Float>()
    private val recordedCorrectedSamples = ArrayList<Float>()
    private val recordedTimestamps = ArrayList<Long>()
    private val recordedAccSamples = ArrayList<AccSample>()
    private val liveAccWindow = ArrayDeque<AccSample>(1500)
    private val recordedHrSamples = ArrayList<HrLogSample>()
    private val continuousDbBuffer = ArrayList<EcgSample>()
    private val hrAccumulator = ArrayList<Pair<Long, Int>>()
    private var activeSessionId = UUID.randomUUID().toString()
    private var currentSequenceIndex = 0L
    private var recordingStartTimeMs = 0L
    private var recordingTimerJob: Job? = null
    private var lastHrRecordTimeMs = 0L
    private var lastHrCsvTimeMs = 0L

    init {
        // Fallback wiring: launch native BLE fallback when Polar SDK scan hits error/timeout
        polarSdkWrapper.onSdkDiscoveryFallbackNeeded = {
            val sdkState = polarSdkWrapper.connectionState.value
            val nativeState = bleManager.connectionState.value
            if (sdkState !is BleConnectionState.Connected &&
                sdkState !is BleConnectionState.Connecting &&
                sdkState !is BleConnectionState.Scanning &&
                nativeState !is BleConnectionState.Connected &&
                nativeState !is BleConnectionState.Connecting &&
                nativeState !is BleConnectionState.Scanning
            ) {
                Log.i("MainViewModel", "Polar SDK discovery timed out/failed; launching native BLE fallback")
                bleManager.startScan(autoRescan = false)
            }
        }

        // Prevent dual active connections: stop the other driver once one connects
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            polarSdkWrapper.connectionState.collect { state ->
                if (state is BleConnectionState.Connected) {
                    bleManager.stopScan()
                }
            }
        }
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            bleManager.connectionState.collect { state ->
                if (state is BleConnectionState.Connected) {
                    polarSdkWrapper.stopDiscovery()
                }
            }
        }

        // Single unified live-sample consumer updating ring buffer, display, and active recording safely
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            merge(polarSdkWrapper.liveSampleFlow, bleManager.liveSampleFlow).collect { sample ->
                processIncomingSample(sample)
            }
        }

        // Real Polar H10 accelerometer consumer for ActivityView & Holter ACC_ CSV export
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            polarSdkWrapper.liveAccFlow.collect { acc ->
                processIncomingAccSample(acc)
            }
        }

        // Telemetry relay: pushes live status + captured event count into the always-on Holter foreground service
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            combine(
                connectionState,
                isRecording,
                currentHeartRate,
                recordingDurationSeconds,
                _liveSnapshots
            ) { state, recording, hr, elapsed, liveSnaps ->
                HolterTelemetry(
                    isStreaming = state is BleConnectionState.Connected,
                    isRecording = recording,
                    heartRateBpm = hr,
                    elapsedSeconds = elapsed,
                    capturedAlertCount = liveSnaps.size
                )
            }.distinctUntilChanged().collect { t ->
                PolarH10BleService.updateTelemetry(t)
            }
        }

        startPeriodicAnalysisLoop()
        startHolterService()
    }

    private fun startPeriodicAnalysisLoop() {
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            while (isActive) {
                delay(3500L)
                try {
                    // Always keep live stream arrhythmia detection running so PVCs/PACs/SVTs are never missed
                    val (liveSignal, liveTimes) = synchronized(displayHistoryLock) {
                        if (displayHistory.size >= 260) {
                            val count = displayHistory.size.coerceAtMost(2600) // last 20s @ 130 Hz
                            val sigList = displayHistory.toList()
                            val tsList = displayTimestamps.toList()
                            val startIdx = (sigList.size - count).coerceAtLeast(0)
                            val tsStart = (tsList.size - count).coerceAtLeast(0)
                            val sigArr = sigList.subList(startIdx, sigList.size).toFloatArray()
                            val tsArr = if (tsList.size >= sigList.size) {
                                tsList.subList(tsStart, tsList.size).toLongArray()
                            } else {
                                LongArray(0)
                            }
                            Pair(sigArr, tsArr)
                        } else {
                            Pair(FloatArray(0), LongArray(0))
                        }
                    }

                    // Analyze full active recording up to 60 min (468,000 samples @ 130 Hz) so multi-minute Holter tables never miss earlier minutes
                    val maxLiveRecSamples = 468_000
                    val (sessionSig, sessionTimes) = synchronized(sampleLock) {
                        if (recordedCorrectedSamples.size >= 260) {
                            val count = recordedCorrectedSamples.size.coerceAtMost(maxLiveRecSamples)
                            val start = recordedCorrectedSamples.size - count
                            Pair(
                                recordedCorrectedSamples.subList(start, recordedCorrectedSamples.size).toFloatArray(),
                                recordedTimestamps.subList(start, recordedTimestamps.size).toLongArray()
                            )
                        } else {
                            Pair(liveSignal, liveTimes)
                        }
                    }

                    val currentBleContact = bleSkinContactStatus.value

                    // 1. Detect live stream arrhythmias (never cleared by sliding window or saved session view)
                    if (liveSignal.size >= 260) {
                        val fs = 130f
                        val livePeaks = QrsDetector.detectRPeaks(liveSignal, fs)
                        if (livePeaks.size >= 2) {
                            val liveStart = if (liveTimes.isNotEmpty()) liveTimes.first() else System.currentTimeMillis()
                            val liveClass = BeatClassifier.classify(
                                peaks = livePeaks,
                                signal = liveSignal,
                                fs = fs,
                                startTimestampMs = liveStart,
                                bleContactDetected = currentBleContact
                            )
                            val arrhythmiaOnlyEvents = liveClass.events.filter { it.type.isArrhythmia }
                            val newSnapshots = BeatClassifier.extractLeadSnapshots(
                                events = arrhythmiaOnlyEvents,
                                annotations = liveClass.annotations,
                                signal = liveSignal,
                                fs = fs,
                                startTimestampMs = liveStart,
                                windowDurationSeconds = 6.0f
                            )
                            accumulateLiveCaptures(arrhythmiaOnlyEvents, newSnapshots)
                            if (recordedCorrectedSamples.size < 260) {
                                _signalQuality.value = liveClass.signalQuality
                            }
                        }
                    }

                    // 2. If user is viewing Current Session analysis, update live clinical metrics & Holter summary
                    if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION && sessionSig.size >= 260) {
                        val fs = 130f
                        val peaks = QrsDetector.detectRPeaks(sessionSig, fs)
                        if (peaks.size >= 2) {
                            val startTime = if (sessionTimes.isNotEmpty()) sessionTimes.first() else System.currentTimeMillis()
                            val classification = BeatClassifier.classify(
                                peaks = peaks,
                                signal = sessionSig,
                                fs = fs,
                                startTimestampMs = startTime,
                                bleContactDetected = currentBleContact
                            )
                            val waveRes = WaveAnalyzer.analyze(sessionSig, peaks, fs)

                            val recMode = _isRecording.value && recordedCorrectedSamples.size >= 260
                            val recSnaps = if (recMode) {
                                BeatClassifier.extractLeadSnapshots(
                                    events = classification.events,
                                    annotations = classification.annotations,
                                    signal = sessionSig,
                                    fs = fs,
                                    startTimestampMs = startTime,
                                    windowDurationSeconds = 6.0f
                                )
                            } else {
                                emptyList()
                            }

                            val mergedEvents = if (recMode) {
                                classification.events.filter { it.type.isArrhythmia }
                            } else {
                                synchronized(liveCaptureLock) {
                                    mergeEvents(
                                        liveEventAccumulator.filter { it.type.isArrhythmia },
                                        classification.events.filter { it.type.isArrhythmia }
                                    )
                                }
                            }
                            val mergedSnaps = if (recMode) {
                                recSnaps.sortedByDescending { it.eventTimestampMs }
                            } else {
                                synchronized(liveCaptureLock) {
                                    liveSnapshotAccumulator
                                        .filter { it.type.isArrhythmia }
                                        .sortedByDescending { it.eventTimestampMs }
                                }
                            }

                            val svebTotal = if (recMode) {
                                classification.svebCount
                            } else {
                                maxOf(
                                    classification.svebCount,
                                    mergedSnaps.count {
                                        it.type == RhythmEventType.PAC_ISOLATED || it.type == RhythmEventType.SVEB_RUN
                                    }
                                )
                            }
                            val vebTotal = if (recMode) {
                                classification.vebCount
                            } else {
                                maxOf(
                                    classification.vebCount,
                                    mergedSnaps.count {
                                        it.type == RhythmEventType.PVC_ISOLATED ||
                                            it.type == RhythmEventType.VEB_COUPLET ||
                                            it.type == RhythmEventType.VEB_TRIPLET ||
                                            it.type == RhythmEventType.NSVT ||
                                            it.type == RhythmEventType.VEB_RUN ||
                                            it.type == RhythmEventType.AIVR
                                    }
                                )
                            }

                            _svebCount.value = svebTotal
                            _vebCount.value = vebTotal
                            val totalEctopies = svebTotal + vebTotal
                            _totalExtrasystoles.value = totalEctopies

                            val totalDurSec = synchronized(sampleLock) {
                                if (recordedCorrectedSamples.isNotEmpty()) {
                                    (recordedCorrectedSamples.size / fs).toLong()
                                } else {
                                    ((System.currentTimeMillis() - (if (liveStreamStartMs > 0) liveStreamStartMs else startTime)) / 1000L)
                                        .coerceAtLeast((sessionSig.size / fs).toLong())
                                }
                            }
                            val extrap = if (totalDurSec > 0) ((totalEctopies.toDouble() / totalDurSec) * 86400.0).toInt() else 0
                            _extrapolationPerDay.value = extrap

                            _waveAnalysis.value = waveRes
                            _stHistory.value = classification.stHistory
                            _stEvents.value = classification.stEvents
                            _signalQuality.value = classification.signalQuality

                            val rrArray = classification.annotations.map { it.rrIntervalMs }.toFloatArray()
                            val timesArray = classification.annotations.map { it.timestampMs }.toLongArray()
                            val ampArray = classification.annotations.map { it.rAmplitudeMv }.toFloatArray()
                            val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
                            _hrvResult.value = hrv

                            beatAnnotations.value = classification.annotations
                            rhythmEvents.value = mergedEvents
                            _capturedArrhythmias.value = mergedSnaps

                            val (accMagLive, accTsLive) = synchronized(sampleLock) {
                                val src = if (_isRecording.value && recordedAccSamples.isNotEmpty()) {
                                    recordedAccSamples
                                } else {
                                    liveAccWindow.toList()
                                }
                                if (src.isEmpty()) {
                                    Pair(FloatArray(0), LongArray(0))
                                } else {
                                    Pair(
                                        FloatArray(src.size) { src[it].magnitudeG },
                                        LongArray(src.size) { src[it].timestampMs }
                                    )
                                }
                            }
                            if (accMagLive.isNotEmpty()) {
                                _activityData.value = ActivityProcessor.process(accMagLive, accTsLive, svebTotal, vebTotal)
                            }

                            if (_isRecording.value || liveStreamStartMs > 0L) {
                                val effectiveStart = if (_isRecording.value && recordingStartTimeMs > 0L) {
                                    recordingStartTimeMs
                                } else if (liveStreamStartMs > 0L) {
                                    liveStreamStartMs
                                } else startTime
                                _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(effectiveStart))
                                _sessionDurationText.value = formatHms(totalDurSec)

                                _holterReport.value = HolterReportBuilder.build(
                                    sessionTitle = if (_isRecording.value) "Active Holter Recording" else "Live ECG Monitoring Session",
                                    startTimestampMs = effectiveStart,
                                    durationSeconds = totalDurSec.coerceAtLeast(1L),
                                    sampleRateHz = fs,
                                    annotations = classification.annotations,
                                    events = mergedEvents,
                                    snapshots = mergedSnaps,
                                    waveAnalysis = waveRes,
                                    hrvResult = hrv,
                                    hrHistory = _hrHistory.value,
                                    fullSignal = sessionSig,
                                    stEvents = classification.stEvents,
                                    stHistory = classification.stHistory,
                                    signalQuality = classification.signalQuality
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("MainViewModel", "Periodic analysis error safely handled: ${e.message}")
                }
            }
        }
    }

    private fun accumulateLiveCaptures(
        newEvents: List<RhythmEvent>,
        newSnapshots: List<ArrhythmiaSnapshot>
    ) {
        if (newEvents.isEmpty() && newSnapshots.isEmpty()) return
        synchronized(liveCaptureLock) {
            for (ev in newEvents.filter { it.type.isArrhythmia }) {
                val existingIdx = liveEventAccumulator.indexOfFirst { existing ->
                    existing.type == ev.type && isSameEpisode(
                        existing.startTimestampMs,
                        existing.endTimestampMs,
                        ev.startTimestampMs,
                        ev.endTimestampMs,
                        ev.type
                    )
                }
                if (existingIdx < 0) {
                    liveEventAccumulator.add(ev)
                } else if (ev.durationSeconds > liveEventAccumulator[existingIdx].durationSeconds) {
                    liveEventAccumulator[existingIdx] = ev
                }
            }
            if (liveEventAccumulator.size > MAX_LIVE_SNAPSHOTS) {
                liveEventAccumulator.subList(0, liveEventAccumulator.size - MAX_LIVE_SNAPSHOTS).clear()
            }

            for (snap in newSnapshots) {
                val existingIdx = liveSnapshotAccumulator.indexOfFirst { existing ->
                    existing.type == snap.type && isSameEpisode(
                        existing.eventTimestampMs,
                        existing.endTimestampMs,
                        snap.eventTimestampMs,
                        snap.endTimestampMs,
                        snap.type
                    )
                }
                if (existingIdx < 0) {
                    liveSnapshotAccumulator.add(snap)
                } else if (snap.durationSeconds > liveSnapshotAccumulator[existingIdx].durationSeconds) {
                    liveSnapshotAccumulator[existingIdx] = snap
                }
            }
            if (liveSnapshotAccumulator.size > MAX_LIVE_SNAPSHOTS) {
                liveSnapshotAccumulator.subList(0, liveSnapshotAccumulator.size - MAX_LIVE_SNAPSHOTS).clear()
            }

            val orderedSnaps = liveSnapshotAccumulator.sortedByDescending { it.eventTimestampMs }
            val orderedEvents = liveEventAccumulator.sortedByDescending { it.startTimestampMs }
            _liveSnapshots.value = orderedSnaps
            _liveRhythmEvents.value = orderedEvents
        }
    }

    private fun isSameEpisode(
        startA: Long,
        endA: Long,
        startB: Long,
        endB: Long,
        type: RhythmEventType
    ): Boolean {
        return when (type) {
            RhythmEventType.PVC_ISOLATED, RhythmEventType.PAC_ISOLATED ->
                abs(startA - startB) <= 400L
            else ->
                startB <= endA + 600L && endB >= startA - 600L
        }
    }

    private fun mergeEvents(a: List<RhythmEvent>, b: List<RhythmEvent>): List<RhythmEvent> {
        val merged = ArrayList<RhythmEvent>(a.size + b.size)
        merged.addAll(a)
        for (ev in b) {
            val dupIdx = merged.indexOfFirst { ex ->
                ex.type == ev.type && isSameEpisode(ex.startTimestampMs, ex.endTimestampMs, ev.startTimestampMs, ev.endTimestampMs, ev.type)
            }
            if (dupIdx < 0) {
                merged.add(ev)
            } else if (ev.durationSeconds > merged[dupIdx].durationSeconds) {
                merged[dupIdx] = ev
            }
        }
        return merged.sortedByDescending { it.startTimestampMs }
    }

    fun hasBluetoothPermissions(): Boolean {
        val context = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun startScan() {
        if (!hasBluetoothPermissions()) {
            Log.w("MainViewModel", "startScan blocked cleanly until Bluetooth permissions are granted")
            return
        }
        // Use official Polar BLE SDK first; native BLE manager runs ONLY as fallback if SDK fails/times out
        bleManager.stopScan()
        val sdkState = polarSdkWrapper.connectionState.value
        val nativeState = bleManager.connectionState.value
        if (sdkState is BleConnectionState.Connected || nativeState is BleConnectionState.Connected) {
            return
        }
        polarSdkWrapper.startDiscovery(autoRetryOnTimeout = true)
    }

    fun stopScan() {
        polarSdkWrapper.stopDiscovery()
        bleManager.stopScan()
    }

    fun disconnect() {
        polarSdkWrapper.disconnect()
        bleManager.disconnect()
    }

    fun selectTab(tab: AppTab) {
        _selectedTab.value = tab
        when (tab) {
            AppTab.ECG_STRIP -> {
                val (latestTime, startTime) = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
                    Pair(_detailViewState.value.sessionEndTimeMs, _detailViewState.value.sessionStartTimeMs)
                } else {
                    synchronized(sampleLock) {
                        if (recordedTimestamps.isNotEmpty()) {
                            Pair(recordedTimestamps.last(), recordedTimestamps.first())
                        } else {
                            synchronized(displayHistoryLock) {
                                if (displayTimestamps.isNotEmpty()) {
                                    Pair(displayTimestamps.last(), displayTimestamps.first())
                                } else {
                                    Pair(0L, 0L)
                                }
                            }
                        }
                    }
                }
                if (_detailViewState.value.centerTimeMs <= 0L && startTime > 0L) {
                    _detailViewState.value = _detailViewState.value.copy(
                        centerTimeMs = startTime,
                        sessionStartTimeMs = startTime,
                        sessionEndTimeMs = latestTime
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
        _detailViewState.value = _detailViewState.value.copy(
            centerTimeMs = timestampMs
        )
        updateVisibleWindow(timestampMs, dur)
        _selectedTab.value = AppTab.ECG_STRIP
    }

    fun jumpToSnapshot(snapshot: ArrhythmiaSnapshot) {
        if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
            val hasRecorded = synchronized(sampleLock) { recordedCorrectedSamples.size >= 130 }
            if (!hasRecorded && snapshot.leadSamplesMv.isNotEmpty()) {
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
        }
        _detailViewState.value = _detailViewState.value.copy(
            centerTimeMs = snapshot.eventTimestampMs,
            currentEventDescription = "${snapshot.title} • ${snapshot.details}"
        )
        val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
        updateVisibleWindow(snapshot.eventTimestampMs, dur)
        _selectedTab.value = AppTab.ECG_STRIP
    }

    fun toggleRecording() {
        if (_isRecording.value) {
            _isRecording.value = false
            recordingTimerJob?.cancel()
            recordingTimerJob = null
            flushBufferToRoom()
            processAndSaveRecordedSession()
        } else {
            synchronized(sampleLock) {
                recordedRawSamples.clear()
                recordedRawMicrovolts.clear()
                recordedCorrectedSamples.clear()
                recordedTimestamps.clear()
                recordedAccSamples.clear()
                recordedHrSamples.clear()
                hrAccumulator.clear()
                continuousDbBuffer.clear()
                lastHrCsvTimeMs = 0L
                activeSessionId = UUID.randomUUID().toString()
                currentSequenceIndex = 0L
                recordingStartTimeMs = System.currentTimeMillis()
            }
            analysisSourceMode.value = AnalysisSourceMode.CURRENT_SESSION
            _recordingDurationSeconds.value = 0L
            _svebCount.value = 0
            _vebCount.value = 0
            _totalExtrasystoles.value = 0
            _extrapolationPerDay.value = 0
            _stHistory.value = emptyList()
            _stEvents.value = emptyList()
            _holterReport.value = null
            _isRecording.value = true
            _detailViewState.value = _detailViewState.value.copy(
                sessionStartTimeMs = recordingStartTimeMs,
                sessionEndTimeMs = recordingStartTimeMs,
                centerTimeMs = recordingStartTimeMs
            )

            recordingTimerJob = viewModelScope.launch(vmExceptionHandler) {
                while (isActive) {
                    delay(1000L)
                    _recordingDurationSeconds.value += 1
                }
            }
        }
    }

    private fun flushBufferToRoom() {
        synchronized(sampleLock) {
            flushBufferToRoomLocked()
        }
    }

    // Must be called while holding sampleLock
    private fun flushBufferToRoomLocked() {
        if (continuousDbBuffer.isEmpty()) return
        val chunk = ArrayList(continuousDbBuffer)
        continuousDbBuffer.clear()
        val seqStart = currentSequenceIndex
        currentSequenceIndex += chunk.size
        val sid = activeSessionId

        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                ecgRepository.insertDataPointsBatch(sid, chunk, seqStart)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Error persisting batch to Room: ${e.localizedMessage}")
            }
        }
    }

    private fun processAndSaveRecordedSession() {
        val snap = synchronized(sampleLock) {
            if (recordedCorrectedSamples.size < 130) {
                return
            }
            SessionSnapshotData(
                raw = recordedRawSamples.toFloatArray(),
                rawUv = recordedRawMicrovolts.toFloatArray(),
                corrected = recordedCorrectedSamples.toFloatArray(),
                timestamps = recordedTimestamps.toLongArray(),
                startTime = recordingStartTimeMs,
                sessionId = activeSessionId,
                hrList = ArrayList(hrAccumulator),
                hrLogList = ArrayList(recordedHrSamples),
                accList = ArrayList(recordedAccSamples)
            )
        }
        val raw = snap.raw
        val rawUv = snap.rawUv
        val corrected = snap.corrected
        val timestamps = snap.timestamps
        val recStart = snap.startTime
        val sid = snap.sessionId
        val hrSnap = snap.hrList
        val hrLogSnap = snap.hrLogList
        val accSnap = snap.accList

        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val fs = 130f
            fullSignalRaw.value = raw
            fullSignalCorrected.value = corrected

            val peaks = QrsDetector.detectRPeaks(corrected, fs)
            val startTime = if (timestamps.isNotEmpty()) timestamps.first() else recStart
            val classification = BeatClassifier.classify(
                peaks = peaks,
                signal = corrected,
                fs = fs,
                startTimestampMs = startTime,
                bleContactDetected = bleSkinContactStatus.value
            )
            val snapshots = BeatClassifier.extractLeadSnapshots(
                events = classification.events,
                annotations = classification.annotations,
                signal = corrected,
                fs = fs,
                startTimestampMs = startTime,
                windowDurationSeconds = 6.0f
            )

            beatAnnotations.value = classification.annotations
            rhythmEvents.value = classification.events
            _capturedArrhythmias.value = snapshots
            _stHistory.value = classification.stHistory
            _stEvents.value = classification.stEvents
            _signalQuality.value = classification.signalQuality

            val sveb = classification.svebCount
            val veb = classification.vebCount
            val total = sveb + veb
            _svebCount.value = sveb
            _vebCount.value = veb
            _totalExtrasystoles.value = total

            val durationSec = (corrected.size / fs).toLong().coerceAtLeast(1L)
            _sessionDurationText.value = formatHms(durationSec)

            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            _sessionTimestamp.value = sdf.format(Date(startTime))

            val extrap = if (durationSec > 0) ((total.toDouble() / durationSec.toDouble()) * 86400.0).toInt() else 0
            _extrapolationPerDay.value = extrap

            val waveRes = WaveAnalyzer.analyze(corrected, peaks, fs)
            _waveAnalysis.value = waveRes

            val rrArray = classification.annotations.map { it.rrIntervalMs }.toFloatArray()
            val timesArray = classification.annotations.map { it.timestampMs }.toLongArray()
            val ampArray = classification.annotations.map { it.rAmplitudeMv }.toFloatArray()
            val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
            _hrvResult.value = hrv

            val accMag = FloatArray(accSnap.size) { accSnap[it].magnitudeG }
            val accTimes = LongArray(accSnap.size) { accSnap[it].timestampMs }
            val act = ActivityProcessor.process(accMag, accTimes, sveb, veb)
            _activityData.value = act

            val sessionTitle = "Polar H10 Holter ${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date(startTime))}"
            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = sessionTitle,
                startTimestampMs = startTime,
                durationSeconds = durationSec,
                sampleRateHz = fs,
                annotations = classification.annotations,
                events = classification.events,
                snapshots = snapshots,
                waveAnalysis = waveRes,
                hrvResult = hrv,
                hrHistory = hrSnap,
                fullSignal = corrected,
                stEvents = classification.stEvents,
                stHistory = classification.stHistory,
                signalQuality = classification.signalQuality
            )

            val endTime = if (timestamps.isNotEmpty()) timestamps.last() else startTime + durationSec * 1000L
            val couplets = classification.events.filter {
                it.type == RhythmEventType.VEB_COUPLET ||
                    it.type == RhythmEventType.VEB_TRIPLET ||
                    it.type == RhythmEventType.NSVT ||
                    it.type == RhythmEventType.VEB_RUN
            }
            val svts = classification.events.filter {
                it.type == RhythmEventType.TACHYCARDIA || it.type == RhythmEventType.NS_SVT
            }
            val defaultFocusTime = when {
                svts.isNotEmpty() -> svts.first().startTimestampMs
                couplets.isNotEmpty() -> couplets.first().startTimestampMs
                snapshots.isNotEmpty() -> snapshots.first().eventTimestampMs
                else -> startTime
            }
            val defaultDesc = when {
                svts.isNotEmpty() -> "${svts.first().type.title} (1/${svts.size})"
                couplets.isNotEmpty() -> "${couplets.first().type.title} (1/${couplets.size})"
                snapshots.isNotEmpty() -> snapshots.first().title
                else -> "Normal Sinus Rhythm"
            }

            _detailViewState.value = _detailViewState.value.copy(
                currentCoupletIndex = if (couplets.isNotEmpty()) 1 else 0,
                totalCouplets = couplets.size,
                sessionStartTimeMs = startTime,
                sessionEndTimeMs = endTime,
                centerTimeMs = defaultFocusTime,
                currentEventDescription = defaultDesc
            )
            updateVisibleWindow(defaultFocusTime, if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds)

            // Save beat & rhythm detection events to Room
            val beatEntities = classification.annotations.filter {
                it.beatType == BeatType.VEB || it.beatType == BeatType.SVEB
            }.map { ann ->
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = ann.timestampMs,
                    eventType = ann.beatType.name,
                    hrBpm = if (ann.rrIntervalMs > 0) (60000f / ann.rrIntervalMs).roundToInt() else 0,
                    rrIntervalMs = ann.rrIntervalMs,
                    rAmplitudeMv = ann.rAmplitudeMv,
                    description = "${ann.beatType.code} Extrasystole at ${formatTime(ann.timestampMs)}",
                    severity = if (ann.beatType == BeatType.VEB) "WARNING" else "INFO"
                )
            }
            val rhythmEntities = classification.events.filter {
                it.type == RhythmEventType.TACHYCARDIA ||
                    it.type == RhythmEventType.NS_SVT ||
                    it.type == RhythmEventType.NSVT ||
                    it.type == RhythmEventType.VEB_RUN ||
                    it.type == RhythmEventType.AIVR ||
                    it.type == RhythmEventType.AFIB_SUSPECT ||
                    it.type == RhythmEventType.PAUSE
            }.map { ev ->
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = ev.startTimestampMs,
                    eventType = ev.type.name,
                    hrBpm = 0,
                    rrIntervalMs = 0f,
                    rAmplitudeMv = 0f,
                    description = ev.details,
                    severity = "ALERT"
                )
            }
            ecgRepository.logDetectionEvents(beatEntities + rhythmEntities)

            // Save complete session metadata to Room database
            val validHrs = classification.annotations.mapNotNull {
                if (it.rrIntervalMs > 0) (60000f / it.rrIntervalMs).roundToInt() else null
            }
            val meanHr = if (hrv.averageHrBpm > 0) hrv.averageHrBpm.toInt() else (if (validHrs.isNotEmpty()) validHrs.average().toInt() else 0)
            val minHr = validHrs.minOrNull() ?: meanHr
            val maxHr = validHrs.maxOrNull() ?: meanHr
            val longestPauseMs = classification.events.filter { it.type == RhythmEventType.PAUSE }
                .maxOfOrNull { it.durationSeconds * 1000f }
                ?: classification.annotations.maxOfOrNull { it.rrIntervalMs }
                ?: 0f

            val entity = RecordingSessionEntity(
                sessionId = sid,
                title = sessionTitle,
                startTimestampMs = startTime,
                durationSeconds = durationSec,
                totalBeats = classification.annotations.size,
                svebCount = sveb,
                vebCount = veb,
                coupletCount = classification.coupletCount,
                meanHr = meanHr,
                minHr = minHr,
                maxHr = maxHr,
                sdnnMs = hrv.sdnnMs,
                longestPauseMs = longestPauseMs,
                sampleRateHz = fs
            )
            ecgRepository.saveSession(entity)

            // Save 3 sortable CSV files under Holter/<YYYY-MM-DD>/ (ECG_, ACC_, HR_)
            try {
                val exportResult = HolterDataExporter.exportSession(
                    context = getApplication<Application>(),
                    sessionStartMs = startTime,
                    ecgTimestampsMs = timestamps,
                    ecgRawMicrovolts = rawUv,
                    ecgFilteredMv = corrected,
                    accSamples = accSnap,
                    hrSamples = hrLogSnap
                )
                _lastHolterExportFolder.value = exportResult.folderDisplayPath
                _pdfExportStatus.value = "Saved ECG/ACC/HR to ${exportResult.folderDisplayPath}"
            } catch (e: Exception) {
                Log.e("MainViewModel", "Holter folder CSV export failed safely: ${e.message}", e)
            }
        }
    }

    private data class SessionSnapshotData(
        val raw: FloatArray,
        val rawUv: FloatArray,
        val corrected: FloatArray,
        val timestamps: LongArray,
        val startTime: Long,
        val sessionId: String,
        val hrList: List<Pair<Long, Int>>,
        val hrLogList: List<HrLogSample>,
        val accList: List<AccSample>
    )

    fun deleteSession(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            ecgRepository.deleteSession(sessionId)
        }
    }

    fun setAnalysisSourceMode(mode: AnalysisSourceMode) {
        analysisSourceMode.value = mode
        if (mode == AnalysisSourceMode.CURRENT_SESSION) {
            analyzeFromBeginning(navigateToStrip = false)
        }
    }

    fun loadSavedSession(session: RecordingSessionEntity, targetTab: AppTab? = null) {
        analysisSourceMode.value = AnalysisSourceMode.SAVED_RECORDING
        _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(session.startTimestampMs))
        _sessionDurationText.value = formatHms(session.durationSeconds)
        targetTab?.let { _selectedTab.value = it }

        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val points = ecgRepository.getDataPointsForSession(session.sessionId)
            if (points.isNotEmpty()) {
                val corrected = points.map { it.filteredMv }.toFloatArray()
                val raw = points.map { it.rawMicrovolts / 1000f }.toFloatArray()
                fullSignalCorrected.value = corrected
                fullSignalRaw.value = raw

                val fs = session.sampleRateHz.coerceAtLeast(1f)
                val peaks = QrsDetector.detectRPeaks(corrected, fs)
                val classification = BeatClassifier.classify(peaks, corrected, fs, session.startTimestampMs)
                val snapshots = BeatClassifier.extractLeadSnapshots(
                    events = classification.events,
                    annotations = classification.annotations,
                    signal = corrected,
                    fs = fs,
                    startTimestampMs = session.startTimestampMs,
                    windowDurationSeconds = 6.0f
                )
                beatAnnotations.value = classification.annotations
                rhythmEvents.value = classification.events
                _capturedArrhythmias.value = snapshots
                _stHistory.value = classification.stHistory
                _stEvents.value = classification.stEvents
                _signalQuality.value = classification.signalQuality

                val sveb = classification.svebCount
                val veb = classification.vebCount
                val total = sveb + veb
                _svebCount.value = sveb
                _vebCount.value = veb
                _totalExtrasystoles.value = total

                val extrap = if (session.durationSeconds > 0) ((total.toDouble() / session.durationSeconds.toDouble()) * 86400.0).toInt() else 0
                _extrapolationPerDay.value = extrap

                val waveRes = WaveAnalyzer.analyze(corrected, peaks, fs)
                _waveAnalysis.value = waveRes

                val rrArray = classification.annotations.map { it.rrIntervalMs }.toFloatArray()
                val timesArray = classification.annotations.map { it.timestampMs }.toLongArray()
                val ampArray = classification.annotations.map { it.rAmplitudeMv }.toFloatArray()
                val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
                _hrvResult.value = hrv

                val act = ActivityProcessor.process(FloatArray(0), timesArray, sveb, veb)
                _activityData.value = act

                val savedHrPoints = classification.annotations.mapNotNull { ann ->
                    if (ann.rrIntervalMs in 200f..2500f) {
                        val bpm = (60000f / ann.rrIntervalMs).roundToInt().coerceIn(30, 260)
                        Pair(ann.timestampMs, bpm)
                    } else null
                }
                _hrHistory.value = savedHrPoints

                _holterReport.value = HolterReportBuilder.build(
                    sessionTitle = session.title,
                    startTimestampMs = session.startTimestampMs,
                    durationSeconds = session.durationSeconds.coerceAtLeast(1L),
                    sampleRateHz = fs,
                    annotations = classification.annotations,
                    events = classification.events,
                    snapshots = snapshots,
                    waveAnalysis = waveRes,
                    hrvResult = hrv,
                    hrHistory = savedHrPoints,
                    fullSignal = corrected,
                    stEvents = classification.stEvents,
                    stHistory = classification.stHistory,
                    signalQuality = classification.signalQuality
                )

                val endTime = session.startTimestampMs + (session.durationSeconds * 1000L).coerceAtLeast(1000L)
                _detailViewState.value = _detailViewState.value.copy(
                    sessionStartTimeMs = session.startTimestampMs,
                    sessionEndTimeMs = endTime,
                    centerTimeMs = session.startTimestampMs,
                    currentEventDescription = "Recording: ${session.title}"
                )
                val dur = if (_detailViewState.value.isSixRowMode) 60f else _detailViewState.value.windowDurationSeconds
                updateVisibleWindow(session.startTimestampMs, dur)
            }
        }
    }

    fun toggleLivePause() {
        _isLivePaused.value = !_isLivePaused.value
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

    fun updateVisibleWindow(centerMs: Long, durationSec: Float) {
        val effectiveDur = if (_detailViewState.value.isSixRowMode) 60f else durationSec
        val halfWinMs = (effectiveDur * 500f).toLong()
        val startMs = centerMs - halfWinMs
        val endMs = centerMs + halfWinMs

        val (rawSlice, correctedSlice, timeSlice) = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) {
            val rawFull = fullSignalRaw.value
            val corrFull = fullSignalCorrected.value
            val totalSamples = corrFull.size
            if (totalSamples > 0 && _detailViewState.value.sessionEndTimeMs > _detailViewState.value.sessionStartTimeMs) {
                val totalSpanMs = (_detailViewState.value.sessionEndTimeMs - _detailViewState.value.sessionStartTimeMs).coerceAtLeast(1L)
                val startFrac = (startMs - _detailViewState.value.sessionStartTimeMs).toFloat() / totalSpanMs.toFloat()
                val endFrac = (endMs - _detailViewState.value.sessionStartTimeMs).toFloat() / totalSpanMs.toFloat()

                val startIdx = (startFrac * totalSamples).toInt().coerceIn(0, totalSamples)
                val endIdx = (endFrac * totalSamples).toInt().coerceIn(startIdx, totalSamples)

                val raw = if (rawFull.size == totalSamples) rawFull.copyOfRange(startIdx, endIdx) else FloatArray(0)
                val corr = corrFull.copyOfRange(startIdx, endIdx)
                val tms = LongArray(endIdx - startIdx) { idx ->
                    startMs + (idx.toFloat() / (endIdx - startIdx).coerceAtLeast(1) * (endMs - startMs)).toLong()
                }
                Triple(raw, corr, tms)
            } else {
                Triple(FloatArray(0), FloatArray(0), LongArray(0))
            }
        } else {
            synchronized(sampleLock) {
                if (recordedTimestamps.isNotEmpty()) {
                    val times = recordedTimestamps
                    var startIdx = times.binarySearch(startMs)
                    if (startIdx < 0) startIdx = (-startIdx - 1).coerceIn(0, times.size)
                    var endIdx = times.binarySearch(endMs)
                    if (endIdx < 0) endIdx = (-endIdx - 1).coerceIn(0, times.size)
                    if (endIdx <= startIdx && times.isNotEmpty()) {
                        startIdx = (times.size - (effectiveDur * 130).toInt()).coerceAtLeast(0)
                        endIdx = times.size
                    }
                    val raw = recordedRawSamples.subList(startIdx, endIdx).toFloatArray()
                    val corr = recordedCorrectedSamples.subList(startIdx, endIdx).toFloatArray()
                    val tms = recordedTimestamps.subList(startIdx, endIdx).toLongArray()
                    Triple(raw, corr, tms)
                } else {
                    val (corr, tms) = synchronized(displayHistoryLock) {
                        val takeCount = (effectiveDur * 130f).toInt().coerceAtMost(displayHistory.size)
                        if (takeCount <= 0) {
                            Pair(FloatArray(0), LongArray(0))
                        } else {
                            val list = displayHistory.toList()
                            val tsList = displayTimestamps.toList()
                            val start = (list.size - takeCount).coerceAtLeast(0)
                            val cArr = list.subList(start, list.size).toFloatArray()
                            val tArr = if (tsList.size == list.size) {
                                tsList.subList(start, tsList.size).toLongArray()
                            } else {
                                LongArray(0)
                            }
                            Pair(cArr, tArr)
                        }
                    }
                    val raw = corr.clone()
                    Triple(raw, corr, tms)
                }
            }
        }

        windowSignal.value = if (_detailViewState.value.baselineCorrectionEnabled) correctedSlice else rawSlice
        windowTimestamps.value = timeSlice

        val allAnns = beatAnnotations.value
        windowAnnotations.value = allAnns.filter { it.timestampMs in startMs..endMs }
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
            val (snippetSamples, snippetTimes) = synchronized(sampleLock) {
                val takeCount = 780.coerceAtMost(recordedCorrectedSamples.size) // 6s @ 130Hz
                if (takeCount > 0) {
                    val start = recordedCorrectedSamples.size - takeCount
                    Pair(
                        recordedCorrectedSamples.subList(start, recordedCorrectedSamples.size).toFloatArray(),
                        recordedTimestamps.subList(start, recordedTimestamps.size).toLongArray()
                    )
                } else {
                    synchronized(displayHistoryLock) {
                        val sigList = displayHistory.toList()
                        val tsList = displayTimestamps.toList()
                        val count = 780.coerceAtMost(sigList.size)
                        val start = (sigList.size - count).coerceAtLeast(0)
                        val arr = sigList.subList(start, sigList.size).toFloatArray()
                        val tsArr = if (tsList.size >= sigList.size) {
                            tsList.subList(start, tsList.size).toLongArray()
                        } else {
                            LongArray(0)
                        }
                        Pair(arr, tsArr)
                    }
                }
            }

            val now = System.currentTimeMillis()
            val hr = currentHeartRate.value
            val log = DetectionLogEntity(
                sessionId = activeSessionId,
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
                val winStart = if (snippetTimes.isNotEmpty()) snippetTimes.first() else (now - ((snippetSamples.size / 130f) * 1000f).toLong())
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
                accumulateLiveCaptures(emptyList(), listOf(snap))
                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                    _capturedArrhythmias.value = synchronized(liveCaptureLock) {
                        ArrayList(liveSnapshotAccumulator.sortedByDescending { it.eventTimestampMs })
                    }
                }
            }
        }
    }

    fun analyzeFromBeginning(navigateToStrip: Boolean = true) {
        analysisSourceMode.value = AnalysisSourceMode.CURRENT_SESSION
        synchronized(sampleLock) {
            _hrHistory.value = ArrayList(hrAccumulator)
        }
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val (raw, corrected, times) = synchronized(sampleLock) {
                if (recordedCorrectedSamples.size >= 130) {
                    Triple(
                        recordedRawSamples.toFloatArray(),
                        recordedCorrectedSamples.toFloatArray(),
                        recordedTimestamps.toLongArray()
                    )
                } else {
                    val (arr, ts) = synchronized(displayHistoryLock) {
                        val s = displayHistory.toList().toFloatArray()
                        val t = displayTimestamps.toList().toLongArray()
                        Pair(s, t)
                    }
                    Triple(
                        arr,
                        arr.clone(),
                        if (ts.size == arr.size) ts else LongArray(0)
                    )
                }
            }

            if (corrected.size >= 130) {
                val fs = 130f
                fullSignalRaw.value = raw
                fullSignalCorrected.value = corrected

                val peaks = QrsDetector.detectRPeaks(corrected, fs)
                val startTime = if (times.isNotEmpty()) times.first() else System.currentTimeMillis()
                val classification = BeatClassifier.classify(
                    peaks = peaks,
                    signal = corrected,
                    fs = fs,
                    startTimestampMs = startTime,
                    bleContactDetected = bleSkinContactStatus.value
                )
                val snapshots = BeatClassifier.extractLeadSnapshots(
                    events = classification.events,
                    annotations = classification.annotations,
                    signal = corrected,
                    fs = fs,
                    startTimestampMs = startTime,
                    windowDurationSeconds = 6.0f
                )

                val mergedSnaps = if (_isRecording.value) {
                    snapshots.sortedByDescending { it.eventTimestampMs }
                } else {
                    synchronized(liveCaptureLock) {
                        snapshots.forEach { snap ->
                            if (liveSnapshotAccumulator.none { it.type == snap.type && isSameEpisode(it.eventTimestampMs, it.endTimestampMs, snap.eventTimestampMs, snap.endTimestampMs, snap.type) }) {
                                liveSnapshotAccumulator.add(snap)
                            }
                        }
                        liveSnapshotAccumulator.filter { it.type.isArrhythmia }.sortedByDescending { it.eventTimestampMs }
                    }
                }

                beatAnnotations.value = classification.annotations
                rhythmEvents.value = classification.events
                _capturedArrhythmias.value = mergedSnaps
                _stHistory.value = classification.stHistory
                _stEvents.value = classification.stEvents
                _signalQuality.value = classification.signalQuality

                _svebCount.value = classification.svebCount
                _vebCount.value = classification.vebCount
                val totalEctopies = classification.svebCount + classification.vebCount
                _totalExtrasystoles.value = totalEctopies

                val durationSec = (corrected.size / fs).toLong().coerceAtLeast(1L)
                _sessionDurationText.value = formatHms(durationSec)
                _sessionTimestamp.value = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(startTime))

                val extrap = if (durationSec > 0) ((totalEctopies.toDouble() / durationSec.toDouble()) * 86400.0).toInt() else 0
                _extrapolationPerDay.value = extrap

                val waveRes = WaveAnalyzer.analyze(corrected, peaks, fs)
                _waveAnalysis.value = waveRes

                val rrArray = classification.annotations.map { it.rrIntervalMs }.toFloatArray()
                val timesArray = classification.annotations.map { it.timestampMs }.toLongArray()
                val ampArray = classification.annotations.map { it.rAmplitudeMv }.toFloatArray()
                val hrv = HrvCalculator.calculate(rrArray, timesArray, ampArray)
                _hrvResult.value = hrv

                val (accMag, accTimes) = synchronized(sampleLock) {
                    val src = if (recordedAccSamples.isNotEmpty()) recordedAccSamples else liveAccWindow.toList()
                    Pair(
                        FloatArray(src.size) { src[it].magnitudeG },
                        LongArray(src.size) { src[it].timestampMs }
                    )
                }
                val act = ActivityProcessor.process(accMag, accTimes, classification.svebCount, classification.vebCount)
                _activityData.value = act

                _holterReport.value = HolterReportBuilder.build(
                    sessionTitle = if (_isRecording.value) "Active Holter Recording" else "Current ECG Session",
                    startTimestampMs = startTime,
                    durationSeconds = durationSec,
                    sampleRateHz = fs,
                    annotations = classification.annotations,
                    events = classification.events,
                    snapshots = mergedSnaps,
                    waveAnalysis = waveRes,
                    hrvResult = hrv,
                    hrHistory = _hrHistory.value,
                    fullSignal = corrected,
                    stEvents = classification.stEvents,
                    stHistory = classification.stHistory,
                    signalQuality = classification.signalQuality
                )

                val endTime = if (times.isNotEmpty()) times.last() else startTime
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
    }

    fun rebuildHolterReportFromAvailableData() {
        viewModelScope.launch(Dispatchers.Default + vmExceptionHandler) {
            val fs = 130f
            val signal = if (fullSignalCorrected.value.isNotEmpty()) {
                fullSignalCorrected.value
            } else {
                synchronized(sampleLock) {
                    if (recordedCorrectedSamples.isNotEmpty()) {
                        recordedCorrectedSamples.toFloatArray()
                    } else {
                        synchronized(displayHistoryLock) { displayHistory.toList().toFloatArray() }
                    }
                }
            }

            val startMs = when {
                _detailViewState.value.sessionStartTimeMs > 0L -> _detailViewState.value.sessionStartTimeMs
                liveStreamStartMs > 0L -> liveStreamStartMs
                else -> 0L
            }
            val durSec = if (signal.isNotEmpty()) (signal.size / fs).toLong().coerceAtLeast(1L) else _recordingDurationSeconds.value.coerceAtLeast(0L)

            val anns = beatAnnotations.value
            val evs = rhythmEvents.value
            val snaps = if (_capturedArrhythmias.value.isNotEmpty()) _capturedArrhythmias.value else _liveSnapshots.value

            _holterReport.value = HolterReportBuilder.build(
                sessionTitle = if (analysisSourceMode.value == AnalysisSourceMode.SAVED_RECORDING) "Saved Holter Recording" else "Polar H10 Holter Session",
                startTimestampMs = startMs,
                durationSeconds = durSec,
                sampleRateHz = fs,
                annotations = anns,
                events = evs,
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
                Log.e("MainViewModel", "Snapshot PDF export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "PDF export error: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    fun exportHolterReportPdf(context: Context, openOrShare: Boolean = true, prepareForSaveOnly: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                val summary = _holterReport.value ?: run {
                    val fs = 130f
                    val signal = if (fullSignalCorrected.value.isNotEmpty()) {
                        fullSignalCorrected.value
                    } else {
                        synchronized(sampleLock) {
                            if (recordedCorrectedSamples.isNotEmpty()) recordedCorrectedSamples.toFloatArray()
                            else synchronized(displayHistoryLock) { displayHistory.toList().toFloatArray() }
                        }
                    }
                    val startMs = when {
                        _detailViewState.value.sessionStartTimeMs > 0L -> _detailViewState.value.sessionStartTimeMs
                        liveStreamStartMs > 0L -> liveStreamStartMs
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
                        snapshots = if (_capturedArrhythmias.value.isNotEmpty()) _capturedArrhythmias.value else _liveSnapshots.value,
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
                Log.e("MainViewModel", "Holter PDF export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "Holter PDF error: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    fun copyPendingPdfToUri(context: Context, destinationUri: Uri) {
        val sourceFile = _pendingSavePdfFile.value ?: return
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            try {
                context.contentResolver.openOutputStream(destinationUri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                }
                _pdfExportStatus.value = "Saved PDF to device storage (${sourceFile.name})"
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed saving PDF to chosen URI: ${e.message}", e)
                _pdfExportStatus.value = "Save failed: ${e.localizedMessage ?: "Unable to write file"}"
            }
        }
    }

    fun clearPdfExportStatus() {
        _pdfExportStatus.value = null
    }

    private fun formatTime(ms: Long): String {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return sdf.format(Date(ms))
    }

    private fun formatHms(durationSeconds: Long): String {
        val h = durationSeconds / 3600
        val m = (durationSeconds % 3600) / 60
        val s = durationSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    fun onDisplayResumed() {
        isDisplayFlowSuspended = false
        emitLatestDisplayFrame()
    }

    fun onDisplayPaused() {
        isDisplayFlowSuspended = true
    }

    fun refreshHolterNotification() {
        PolarH10BleService.updateTelemetry(PolarH10BleService.telemetry.value)
    }

    private fun buildLatestDisplayFrame(): FloatArray {
        return synchronized(displayHistoryLock) {
            if (displayHistory.isEmpty()) FloatArray(0) else displayHistory.toList().toFloatArray()
        }
    }

    internal fun processIncomingSample(sample: EcgSample) {
        val filtered = if (sample.filteredMv.isFinite()) sample.filteredMv else 0f
        val uV = if (sample.microvolts.isFinite()) sample.microvolts else 0f
        val safeSample = if (filtered != sample.filteredMv || uV != sample.microvolts) {
            sample.copy(microvolts = uV, filteredMv = filtered)
        } else sample

        val hr = currentHeartRate.value
        val now = safeSample.timestampMs
        if (liveStreamStartMs == 0L) liveStreamStartMs = now

        synchronized(displayHistoryLock) {
            if (displayHistory.size >= bufferSize) {
                displayHistory.removeFirst()
            }
            displayHistory.addLast(safeSample.filteredMv)

            if (displayTimestamps.size >= bufferSize) {
                displayTimestamps.removeFirst()
            }
            displayTimestamps.addLast(now)
        }

        val wallNow = System.currentTimeMillis()
        if (!isDisplayFlowSuspended && !_isLivePaused.value && wallNow - lastDisplayFrameTimeMs >= DISPLAY_FRAME_INTERVAL_MS) {
            lastDisplayFrameTimeMs = wallNow
            emitLatestDisplayFrame()
        }

        if (wallNow - lastQualityCheckTimeMs >= 500L) {
            lastQualityCheckTimeMs = wallNow
            val recentWin = synchronized(displayHistoryLock) {
                val n = displayHistory.size
                if (n >= 130) {
                    val count = n.coerceAtMost(260)
                    displayHistory.toList().subList(n - count, n).toFloatArray()
                } else FloatArray(0)
            }
            if (recentWin.isNotEmpty()) {
                val liveQual = SignalQualityAnalyzer.assessLiveWindow(
                    recentSamplesMv = recentWin,
                    fs = 130f,
                    bleContactDetected = bleSkinContactStatus.value,
                    isConnected = connectionState.value is BleConnectionState.Connected
                )
                val prev = _signalQuality.value
                _signalQuality.value = liveQual.copy(
                    leadOffEpisodes = maxOf(prev.leadOffEpisodes, liveQual.leadOffEpisodes),
                    artifactEpisodes = maxOf(prev.artifactEpisodes, liveQual.artifactEpisodes)
                )
            }
        }

        synchronized(sampleLock) {
            if (now - lastHrRecordTimeMs >= 2000L) {
                lastHrRecordTimeMs = now
                if (hr > 0) {
                    hrAccumulator.add(Pair(now, hr))
                    if (hrAccumulator.size > 86400) {
                        hrAccumulator.removeAt(0)
                    }
                    if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                        _hrHistory.value = ArrayList(hrAccumulator)
                    }
                }
            }

            if (_isRecording.value) {
                recordedRawSamples.add(safeSample.microvolts / 1000f)
                recordedRawMicrovolts.add(safeSample.microvolts)
                recordedCorrectedSamples.add(safeSample.filteredMv)
                recordedTimestamps.add(now)
                continuousDbBuffer.add(safeSample)

                if (now - lastHrCsvTimeMs >= 1000L && hr > 0) {
                    lastHrCsvTimeMs = now
                    recordedHrSamples.add(
                        HrLogSample(
                            timestampMs = now,
                            heartRateBpm = hr,
                            skinContact = bleSkinContactStatus.value
                        )
                    )
                }

                if (analysisSourceMode.value == AnalysisSourceMode.CURRENT_SESSION) {
                    _detailViewState.value = _detailViewState.value.copy(
                        sessionEndTimeMs = now
                    )
                }

                if (continuousDbBuffer.size >= 130) {
                    flushBufferToRoomLocked()
                }
            }
        }
    }

    internal fun processIncomingAccSample(sample: AccSample) {
        synchronized(sampleLock) {
            if (liveAccWindow.size >= 1500) {
                liveAccWindow.removeFirst()
            }
            liveAccWindow.addLast(sample)
            if (_isRecording.value) {
                recordedAccSamples.add(sample)
            }
        }
    }

    fun exportCurrentHolterFolder() {
        viewModelScope.launch(Dispatchers.IO + vmExceptionHandler) {
            val (startMs, tsArr, rawUvArr, fltArr, accSnap, hrSnap) = synchronized(sampleLock) {
                if (recordedCorrectedSamples.isNotEmpty()) {
                    ExportBundle(
                        startMs = if (recordingStartTimeMs > 0L) recordingStartTimeMs else recordedTimestamps.firstOrNull() ?: System.currentTimeMillis(),
                        tsArr = recordedTimestamps.toLongArray(),
                        rawUvArr = recordedRawMicrovolts.toFloatArray(),
                        fltArr = recordedCorrectedSamples.toFloatArray(),
                        accSnap = ArrayList(recordedAccSamples),
                        hrSnap = ArrayList(recordedHrSamples)
                    )
                } else {
                    val (dFlt, dTs) = synchronized(displayHistoryLock) {
                        Pair(displayHistory.toList().toFloatArray(), displayTimestamps.toList().toLongArray())
                    }
                    ExportBundle(
                        startMs = dTs.firstOrNull() ?: System.currentTimeMillis(),
                        tsArr = dTs,
                        rawUvArr = FloatArray(dFlt.size) { dFlt[it] * 1000f },
                        fltArr = dFlt,
                        accSnap = ArrayList(liveAccWindow),
                        hrSnap = hrAccumulator.map { HrLogSample(it.first, it.second, bleSkinContactStatus.value) }
                    )
                }
            }
            if (fltArr.isEmpty() && accSnap.isEmpty() && hrSnap.isEmpty()) {
                _pdfExportStatus.value = "No Polar H10 data available to export yet"
                return@launch
            }
            try {
                val res = HolterDataExporter.exportSession(
                    context = getApplication<Application>(),
                    sessionStartMs = startMs,
                    ecgTimestampsMs = tsArr,
                    ecgRawMicrovolts = rawUvArr,
                    ecgFilteredMv = fltArr,
                    accSamples = accSnap,
                    hrSamples = hrSnap
                )
                _lastHolterExportFolder.value = res.folderDisplayPath
                _pdfExportStatus.value = "Exported ECG/ACC/HR to ${res.folderDisplayPath}"
            } catch (e: Exception) {
                Log.e("MainViewModel", "Manual Holter export failed safely: ${e.message}", e)
                _pdfExportStatus.value = "Holter export failed: ${e.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    private data class ExportBundle(
        val startMs: Long,
        val tsArr: LongArray,
        val rawUvArr: FloatArray,
        val fltArr: FloatArray,
        val accSnap: List<AccSample>,
        val hrSnap: List<HrLogSample>
    )

    private fun emitLatestDisplayFrame() {
        val frame = buildLatestDisplayFrame()
        _liveOscilloscopeBuffer.value = frame
        _liveDisplayFrames.tryEmit(LiveDisplayFrame(frame))
    }

    fun startHolterService() {
        try {
            val context = getApplication<Application>()
            val canStart = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!canStart) return

            val intent = Intent(context, PolarH10BleService::class.java)
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            Log.e("MainViewModel", "Failed to start Holter service: ${e.message}")
        }
    }

    override fun onCleared() {
        PolarH10BleService.updateTelemetry(HolterTelemetry())
        polarSdkWrapper.cleanup()
        bleManager.cleanup()
        super.onCleared()
    }
}
