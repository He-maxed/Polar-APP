package com.example.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.data.AppDatabase
import com.example.data.EcgRepository
import com.example.dsp.BeatClassifier
import com.example.dsp.QrsDetector
import com.example.dsp.SignalQualityAnalyzer
import com.example.model.AccSample
import com.example.model.ArrhythmiaSnapshot
import com.example.model.EcgSample
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SignalQualityStatus
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

data class HolterTelemetry(
    val isStreaming: Boolean = false,
    val isRecording: Boolean = false,
    val heartRateBpm: Int = 0,
    val elapsedSeconds: Long = 0L,
    val capturedAlertCount: Int = 0
) {
    val requiresWakeLock: Boolean
        get() = isStreaming || isRecording
}

/**
 * Always-on foreground Holter guardian that owns:
 * - Polar H10 BLE connection & streaming (official SDK primary + native GATT fallback)
 * - Memory-bounded 60 s live ECG/ACC ring buffers & real-time arrhythmia capture
 * - Crash-safe 24-48 h chunked Room recording (10 s BLOB chunks via HolterSessionRecorder)
 * - Process-kill recovery (resumes active RECORDING session or marks it RECOVERED)
 * - Permanent foreground notification & PARTIAL_WAKE_LOCK
 */
class PolarH10BleService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Service coroutine exception caught safely: ${throwable.message}", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false
    private var startupRecoveryChecked = false

    private lateinit var repository: EcgRepository
    private lateinit var recorder: HolterSessionRecorder
    private lateinit var polarSdkWrapper: PolarBleSdkWrapper
    private lateinit var bleManager: PolarH10BleManager

    private val liveCaptureLock = Any()
    private val liveSnapshotAccumulator = ArrayList<ArrhythmiaSnapshot>()
    private val liveEventAccumulator = ArrayList<RhythmEvent>()
    private var lastDisplayFrameTimeMs = 0L
    private var lastQualityCheckTimeMs = 0L
    private var lastWakeLockRefreshMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentService = this
        createNotificationChannel()

        val db = AppDatabase.getDatabase(applicationContext)
        repository = EcgRepository.from(db)
        recorder = HolterSessionRecorder(applicationContext, repository, scope, ownsScope = false)

        polarSdkWrapper = PolarBleSdkWrapper(applicationContext)
        bleManager = PolarH10BleManager(applicationContext)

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
                Log.i(TAG, "Polar SDK discovery timed out/failed; launching native BLE fallback")
                bleManager.startScan(autoRescan = false)
            }
        }

        // Prevent dual active connections: stop the other driver once one connects
        scope.launch {
            polarSdkWrapper.connectionState.collect { state ->
                if (state is BleConnectionState.Connected) bleManager.stopScan()
            }
        }
        scope.launch {
            bleManager.connectionState.collect { state ->
                if (state is BleConnectionState.Connected) polarSdkWrapper.stopDiscovery()
            }
        }

        // Unified connection state & telemetry relay into companion StateFlows for ViewModel observation
        scope.launch {
            combine(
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
            }.distinctUntilChanged().collect { _connectionState.value = it }
        }
        scope.launch {
            combine(polarSdkWrapper.batteryLevel, bleManager.batteryLevel) { b1, b2 ->
                if (b1 > 0) b1 else b2
            }.distinctUntilChanged().collect { _batteryLevel.value = it }
        }
        scope.launch {
            combine(polarSdkWrapper.currentHeartRate, bleManager.currentHeartRate) { h1, h2 ->
                if (h1 > 0) h1 else h2
            }.distinctUntilChanged().collect { _currentHeartRate.value = it }
        }
        scope.launch {
            combine(
                polarSdkWrapper.skinContactStatus,
                bleManager.skinContactStatus,
                _connectionState
            ) { sdkContact, nativeContact, conn ->
                if (conn is BleConnectionState.Connected) sdkContact ?: nativeContact else null
            }.distinctUntilChanged().collect { _skinContactStatus.value = it }
        }

        // Mirror recorder StateFlows into companion observable state
        scope.launch { recorder.isRecording.collect { _isRecording.value = it } }
        scope.launch { recorder.activeSessionId.collect { _activeSessionId.value = it } }
        scope.launch { recorder.recordingDurationSeconds.collect { _recordingDurationSeconds.value = it } }
        scope.launch { recorder.recordingStartTimestampMs.collect { _recordingStartTimestampMs.value = it } }
        scope.launch { recorder.lastCompletedSessionId.collect { _lastCompletedSessionId.value = it } }
        scope.launch {
            recorder.lastStatusMessage.collect { msg ->
                if (msg != null) {
                    _serviceMessage.value = msg
                    recorder.clearStatusMessage()
                }
            }
        }

        // Single unified live-sample consumer owned by the service
        scope.launch {
            merge(polarSdkWrapper.liveSampleFlow, bleManager.liveSampleFlow).collect { sample ->
                ingestEcgSample(sample)
            }
        }

        // Real Polar H10 accelerometer consumer owned by the service
        scope.launch {
            polarSdkWrapper.liveAccFlow.collect { acc ->
                ingestAccSample(acc)
            }
        }

        // Notification & WakeLock observer
        scope.launch {
            combine(
                _connectionState,
                _isRecording,
                _currentHeartRate,
                _recordingDurationSeconds,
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
                _telemetry.value = t
                updateWakeLock(t.requiresWakeLock)
                renderNotification()
            }
        }

        startLiveArrhythmiaMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP_FOREGROUND) {
            stopForegroundInternal()
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()
        RootKeepAliveManager.applyOomProtectIfEnabled(this)

        when (action) {
            null -> {
                // OS restarted service via START_STICKY after a process kill
                Log.i(TAG, "Service restarted by OS (START_STICKY); checking for active RECORDING session")
                handleRecoveryOrResume(forceMarkRecovered = false)
            }
            ACTION_ENSURE_RUNNING -> {
                if (!startupRecoveryChecked) {
                    handleRecoveryOrResume(forceMarkRecovered = false)
                }
            }
            ACTION_START_SCAN -> startScanInternal()
            ACTION_STOP_SCAN -> stopScanInternal()
            ACTION_DISCONNECT -> disconnectInternal()
            ACTION_START_RECORDING -> startRecordingInternal()
            ACTION_STOP_RECORDING -> stopRecordingInternal()
            ACTION_MARK_RECOVERED -> handleRecoveryOrResume(forceMarkRecovered = true)
            ACTION_REFRESH_NOTIFICATION -> renderNotification()
        }

        return START_STICKY
    }

    private fun handleRecoveryOrResume(forceMarkRecovered: Boolean) {
        startupRecoveryChecked = true
        scope.launch(Dispatchers.IO) {
            try {
                if (forceMarkRecovered) {
                    recorder.recoverOrphanedSessions()
                    return@launch
                }
                if (hasBluetoothPermissions()) {
                    val resumed = recorder.resumeActiveSessionIfPresent()
                    if (resumed != null) {
                        Log.i(TAG, "Auto-reconnecting Polar H10 to continue resumed session ${resumed.sessionId}")
                        startScanInternal()
                    }
                } else {
                    recorder.recoverOrphanedSessions()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Recovery check failed safely: ${e.message}", e)
            }
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startScanInternal() {
        if (!hasBluetoothPermissions()) {
            Log.w(TAG, "startScan blocked cleanly until Bluetooth permissions are granted")
            return
        }
        bleManager.stopScan()
        val sdkState = polarSdkWrapper.connectionState.value
        val nativeState = bleManager.connectionState.value
        if (sdkState is BleConnectionState.Connected || nativeState is BleConnectionState.Connected) {
            return
        }
        polarSdkWrapper.startDiscovery(autoRetryOnTimeout = true)
    }

    private fun stopScanInternal() {
        polarSdkWrapper.stopDiscovery()
        bleManager.stopScan()
    }

    private fun disconnectInternal() {
        polarSdkWrapper.disconnect()
        bleManager.disconnect()
    }

    private fun startRecordingInternal() {
        scope.launch(Dispatchers.IO) {
            recorder.startRecording()
        }
    }

    private fun stopRecordingInternal() {
        scope.launch(Dispatchers.IO) {
            recorder.stopRecording(bleContactDetected = _skinContactStatus.value)
        }
    }

    private fun ingestEcgSample(sample: EcgSample) {
        val now = sample.timestampMs
        if (_liveStreamStartMs.value == 0L) {
            _liveStreamStartMs.value = now
        }
        val hr = _currentHeartRate.value
        val contact = _skinContactStatus.value
        recorder.onEcgSample(sample, heartRateBpm = hr, skinContact = contact)

        val wallNow = System.currentTimeMillis()
        if (!_isDisplaySuspended && !_isLivePaused.value && wallNow - lastDisplayFrameTimeMs >= DISPLAY_FRAME_INTERVAL_MS) {
            lastDisplayFrameTimeMs = wallNow
            _liveEcgBuffer.value = recorder.getLiveEcgFloatArray()
            _liveHrHistory.value = recorder.getLiveHrHistory()
        }

        if (wallNow - lastQualityCheckTimeMs >= 500L) {
            lastQualityCheckTimeMs = wallNow
            val recentWin = recorder.getLiveEcgFloatArray(maxSamples = 260)
            if (recentWin.size >= 130) {
                val liveQual = SignalQualityAnalyzer.assessLiveWindow(
                    recentSamplesMv = recentWin,
                    fs = 130f,
                    bleContactDetected = contact,
                    isConnected = _connectionState.value is BleConnectionState.Connected
                )
                val prev = _signalQuality.value
                _signalQuality.value = liveQual.copy(
                    leadOffEpisodes = maxOf(prev.leadOffEpisodes, liveQual.leadOffEpisodes),
                    artifactEpisodes = maxOf(prev.artifactEpisodes, liveQual.artifactEpisodes)
                )
            }
        }
    }

    private fun ingestAccSample(sample: AccSample) {
        recorder.onAccSample(sample)
    }

    /**
     * Runs live arrhythmia detection on a bounded 20 s tail of the 60 s live ring so
     * PVCs, PACs, SVTs, and pauses are captured continuously even in the background.
     */
    private fun startLiveArrhythmiaMonitor() {
        scope.launch {
            while (isActive) {
                delay(3500L)
                try {
                    val liveSamples = recorder.getLiveEcgSnapshot(maxSamples = 2600) // <= 20 s
                    if (liveSamples.size >= 260) {
                        val fs = 130f
                        val liveSignal = FloatArray(liveSamples.size) { liveSamples[it].filteredMv }
                        val liveStart = liveSamples.first().timestampMs
                        val livePeaks = QrsDetector.detectRPeaks(liveSignal, fs)
                        if (livePeaks.size >= 2) {
                            val liveClass = BeatClassifier.classify(
                                peaks = livePeaks,
                                signal = liveSignal,
                                fs = fs,
                                startTimestampMs = liveStart,
                                bleContactDetected = _skinContactStatus.value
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
                            if (!recorder.isRecording.value) {
                                _signalQuality.value = liveClass.signalQuality
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Live arrhythmia monitor error handled safely: ${e.message}")
                }
            }
        }
    }

    internal fun accumulateLiveCaptures(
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

            _liveSnapshots.value = liveSnapshotAccumulator.sortedByDescending { it.eventTimestampMs }
            _liveRhythmEvents.value = liveEventAccumulator.sortedByDescending { it.startTimestampMs }
        }
    }

    private fun startInForeground() {
        try {
            val notification = buildNotification(_telemetry.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasBtConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (hasBtConnect) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                    isForeground = true
                } else {
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                        isForeground = true
                    } catch (sec: SecurityException) {
                        Log.w(TAG, "Missing BLUETOOTH_CONNECT for foreground service: ${sec.message}")
                        stopSelf()
                    }
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                isForeground = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground safely: ${e.message}", e)
            try {
                stopSelf()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopForegroundInternal() {
        isForeground = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed safely: ${e.message}")
        }
    }

    private fun renderNotification() {
        if (!isForeground) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(_telemetry.value))
        } catch (e: Exception) {
            Log.w(TAG, "renderNotification skipped safely: ${e.message}")
        }
    }

    private fun updateWakeLock(needed: Boolean) {
        try {
            val now = System.currentTimeMillis()
            if (needed) {
                if (wakeLock == null || now - lastWakeLockRefreshMs > 6 * 60 * 60 * 1000L) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    if (wakeLock == null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PolarEcg:H10HolterWakeLock").apply {
                            setReferenceCounted(false)
                        }
                    }
                    wakeLock?.acquire(12 * 60 * 60 * 1000L)
                    lastWakeLockRefreshMs = now
                }
            } else if (wakeLock != null) {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
                wakeLock = null
                lastWakeLockRefreshMs = 0L
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock operation failed safely: ${e.message}")
        }
    }

    private val notificationManager: NotificationManager?
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Polar ECG Holter Monitor",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Permanent Holter guardian keeping Live ECG and arrhythmia capture alive 24/7"
                    setShowBadge(false)
                }
                notificationManager?.createNotificationChannel(channel)
            } catch (e: Exception) {
                Log.w(TAG, "Notification channel creation failed safely: ${e.message}")
            }
        }
    }

    private fun buildNotification(t: HolterTelemetry): Notification {
        val hrText = if (t.heartRateBpm > 0) "${t.heartRateBpm} bpm" else "- bpm"
        val alertSuffix = if (t.capturedAlertCount > 0) " • ${t.capturedAlertCount} events captured" else ""
        val contentText = when {
            t.isRecording && t.isStreaming -> "Holter Recording Active • $hrText$alertSuffix"
            t.isStreaming -> "Live ECG Active • $hrText$alertSuffix"
            t.isRecording -> "Holter Recording (Reconnecting Sensor)$alertSuffix"
            else -> "Standby • Ready for 24/7 Polar H10 Live ECG"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Polar ECG Clinical Guard")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        // Flush any buffered samples on shutdown WITHOUT marking an interrupted session COMPLETE
        if (::recorder.isInitialized) {
            try {
                runBlocking {
                    withTimeoutOrNull(2000L) {
                        recorder.flushPendingChunks(flushAll = true)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Final chunk flush on destroy skipped safely: ${e.message}")
            }
            recorder.release()
        }
        if (::polarSdkWrapper.isInitialized) {
            polarSdkWrapper.cleanup()
        }
        if (::bleManager.isInitialized) {
            bleManager.cleanup()
        }
        try {
            scope.cancel()
        } catch (_: Exception) {
        }
        updateWakeLock(false)
        if (currentService === this) {
            currentService = null
        }
    }

    companion object {
        private const val TAG = "PolarH10BleService"
        private const val CHANNEL_ID = "polar_ecg_holter_service_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DISPLAY_FRAME_INTERVAL_MS = 66L
        private const val MAX_LIVE_SNAPSHOTS = 250

        const val ACTION_ENSURE_RUNNING = "com.example.ble.ACTION_ENSURE_RUNNING"
        const val ACTION_START_SCAN = "com.example.ble.ACTION_START_SCAN"
        const val ACTION_STOP_SCAN = "com.example.ble.ACTION_STOP_SCAN"
        const val ACTION_DISCONNECT = "com.example.ble.ACTION_DISCONNECT"
        const val ACTION_START_RECORDING = "com.example.ble.ACTION_START_RECORDING"
        const val ACTION_STOP_RECORDING = "com.example.ble.ACTION_STOP_RECORDING"
        const val ACTION_MARK_RECOVERED = "com.example.ble.ACTION_MARK_RECOVERED"
        const val ACTION_REFRESH_NOTIFICATION = "com.example.ble.ACTION_REFRESH_NOTIFICATION"
        const val ACTION_STOP_FOREGROUND = "com.example.ble.ACTION_STOP_FOREGROUND"

        @Volatile
        private var currentService: PolarH10BleService? = null

        @Volatile
        private var _isDisplaySuspended: Boolean = false

        // Shared reactive state observed by MainViewModel (zero BLE/recording ownership in ViewModel)
        private val _connectionState = MutableStateFlow<BleConnectionState>(BleConnectionState.Disconnected)
        val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

        private val _batteryLevel = MutableStateFlow(0)
        val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

        private val _currentHeartRate = MutableStateFlow(0)
        val currentHeartRate: StateFlow<Int> = _currentHeartRate.asStateFlow()

        private val _skinContactStatus = MutableStateFlow<Boolean?>(null)
        val skinContactStatus: StateFlow<Boolean?> = _skinContactStatus.asStateFlow()

        private val _isRecording = MutableStateFlow(false)
        val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

        private val _activeSessionId = MutableStateFlow<String?>(null)
        val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

        private val _recordingDurationSeconds = MutableStateFlow(0L)
        val recordingDurationSeconds: StateFlow<Long> = _recordingDurationSeconds.asStateFlow()

        private val _recordingStartTimestampMs = MutableStateFlow(0L)
        val recordingStartTimestampMs: StateFlow<Long> = _recordingStartTimestampMs.asStateFlow()

        private val _lastCompletedSessionId = MutableStateFlow<String?>(null)
        val lastCompletedSessionId: StateFlow<String?> = _lastCompletedSessionId.asStateFlow()

        private val _liveStreamStartMs = MutableStateFlow(0L)
        val liveStreamStartMs: StateFlow<Long> = _liveStreamStartMs.asStateFlow()

        private val _liveEcgBuffer = MutableStateFlow(FloatArray(0))
        val liveEcgBuffer: StateFlow<FloatArray> = _liveEcgBuffer.asStateFlow()

        private val _liveHrHistory = MutableStateFlow<List<Pair<Long, Int>>>(emptyList())
        val liveHrHistory: StateFlow<List<Pair<Long, Int>>> = _liveHrHistory.asStateFlow()

        private val _signalQuality = MutableStateFlow(SignalQualityStatus())
        val signalQuality: StateFlow<SignalQualityStatus> = _signalQuality.asStateFlow()

        private val _liveSnapshots = MutableStateFlow<List<ArrhythmiaSnapshot>>(emptyList())
        val liveSnapshots: StateFlow<List<ArrhythmiaSnapshot>> = _liveSnapshots.asStateFlow()

        private val _liveRhythmEvents = MutableStateFlow<List<RhythmEvent>>(emptyList())
        val liveRhythmEvents: StateFlow<List<RhythmEvent>> = _liveRhythmEvents.asStateFlow()

        private val _isLivePaused = MutableStateFlow(false)
        val isLivePaused: StateFlow<Boolean> = _isLivePaused.asStateFlow()

        private val _serviceMessage = MutableStateFlow<String?>(null)
        val serviceMessage: StateFlow<String?> = _serviceMessage.asStateFlow()

        private val _telemetry = MutableStateFlow(HolterTelemetry())
        val telemetry: StateFlow<HolterTelemetry> = _telemetry.asStateFlow()

        // Bounded fallback ring used strictly when unit tests feed samples without starting Android Service
        private val testRingLock = Any()
        private val testEcgRing = ArrayDeque<EcgSample>(HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES)
        private var testLastEmitMs = 0L

        fun clearServiceMessage() {
            _serviceMessage.value = null
        }

        fun setLivePaused(paused: Boolean) {
            _isLivePaused.value = paused
        }

        fun setDisplaySuspended(suspended: Boolean) {
            _isDisplaySuspended = suspended
            if (!suspended) {
                emitLiveFrameNow()
            }
        }

        fun emitLiveFrameNow() {
            val svc = currentService
            if (svc != null && svc::recorder.isInitialized) {
                _liveEcgBuffer.value = svc.recorder.getLiveEcgFloatArray()
                _liveHrHistory.value = svc.recorder.getLiveHrHistory()
            } else {
                synchronized(testRingLock) {
                    if (testEcgRing.isNotEmpty()) {
                        _liveEcgBuffer.value = FloatArray(testEcgRing.size) { testEcgRing.elementAt(it).filteredMv }
                    }
                }
            }
        }

        fun getLiveEcgSnapshot(maxSamples: Int = HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES): List<EcgSample> {
            val svc = currentService
            if (svc != null && svc::recorder.isInitialized) {
                return svc.recorder.getLiveEcgSnapshot(maxSamples)
            }
            return synchronized(testRingLock) {
                val list = testEcgRing.toList()
                if (list.size > maxSamples) list.subList(list.size - maxSamples, list.size) else list
            }
        }

        fun getLiveAccSnapshot(maxSamples: Int = HolterSessionRecorder.MAX_LIVE_ACC_SAMPLES): List<AccSample> {
            val svc = currentService
            return if (svc != null && svc::recorder.isInitialized) {
                svc.recorder.getLiveAccSnapshot(maxSamples)
            } else {
                emptyList()
            }
        }

        fun addLiveSnapshot(snapshot: ArrhythmiaSnapshot) {
            val svc = currentService
            if (svc != null) {
                svc.accumulateLiveCaptures(emptyList(), listOf(snapshot))
            } else {
                val current = _liveSnapshots.value
                val next = (listOf(snapshot) + current).take(MAX_LIVE_SNAPSHOTS)
                _liveSnapshots.value = next
            }
        }

        fun updateTelemetry(update: HolterTelemetry) {
            _telemetry.value = update
            currentService?.renderNotification()
        }

        fun sendCommand(context: Context, action: String) {
            val intent = Intent(context.applicationContext, PolarH10BleService::class.java).apply {
                this.action = action
            }
            try {
                val canForeground = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (canForeground) {
                    ContextCompat.startForegroundService(context.applicationContext, intent)
                } else {
                    // Fallback when Activity is in foreground and BT connect permission hasn't been granted yet
                    context.applicationContext.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "sendCommand($action) failed safely: ${e.message}")
            }
        }

        internal fun ingestTestSample(sample: EcgSample) {
            val svc = currentService
            if (svc != null && svc::recorder.isInitialized) {
                svc.ingestEcgSample(sample)
                return
            }
            if (_liveStreamStartMs.value == 0L) {
                _liveStreamStartMs.value = sample.timestampMs
            }
            val shouldEmit: Boolean
            val frame: FloatArray?
            synchronized(testRingLock) {
                if (testEcgRing.size >= HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES) {
                    testEcgRing.removeFirst()
                }
                testEcgRing.addLast(sample)
                val nowWall = System.currentTimeMillis()
                shouldEmit = !_isDisplaySuspended && !_isLivePaused.value && (nowWall - testLastEmitMs >= DISPLAY_FRAME_INTERVAL_MS)
                if (shouldEmit) {
                    testLastEmitMs = nowWall
                    frame = FloatArray(testEcgRing.size) { testEcgRing.elementAt(it).filteredMv }
                } else {
                    frame = null
                }
            }
            if (frame != null) {
                _liveEcgBuffer.value = frame
            }
        }

        internal fun resetTestState() {
            synchronized(testRingLock) {
                testEcgRing.clear()
                testLastEmitMs = 0L
            }
            _liveEcgBuffer.value = FloatArray(0)
            _liveStreamStartMs.value = 0L
        }

        internal fun isSameEpisode(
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
    }
}