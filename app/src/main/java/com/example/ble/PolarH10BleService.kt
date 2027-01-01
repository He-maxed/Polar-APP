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
import com.example.model.SignalQualityState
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

enum class WakeLockAction {
    NONE,
    ACQUIRE,
    RENEW,
    RELEASE
}

/**
 * Pure-Kotlin state tracker for 12 h PARTIAL_WAKE_LOCK leasing across 24-48 h recordings.
 * Renews proactively every 6 h (or immediately if the system reports the lock dropped)
 * and releases deterministically on Stop.
 */
class WakeLockRenewalTracker(
    val leaseDurationMs: Long = LEASE_DURATION_MS,
    val renewIntervalMs: Long = RENEW_INTERVAL_MS
) {
    var isActive: Boolean = false
        private set
    var lastAcquireMs: Long = 0L
        private set
    var renewCount: Int = 0
        private set
    var releaseCount: Int = 0
        private set

    fun evaluate(shouldHold: Boolean, nowMs: Long, isSystemLockHeld: Boolean): WakeLockAction {
        return if (shouldHold) {
            if (!isActive || !isSystemLockHeld) {
                isActive = true
                lastAcquireMs = nowMs
                WakeLockAction.ACQUIRE
            } else if ((nowMs - lastAcquireMs) >= renewIntervalMs) {
                lastAcquireMs = nowMs
                renewCount++
                WakeLockAction.RENEW
            } else {
                WakeLockAction.NONE
            }
        } else {
            if (isActive || isSystemLockHeld) {
                isActive = false
                lastAcquireMs = 0L
                releaseCount++
                WakeLockAction.RELEASE
            } else {
                WakeLockAction.NONE
            }
        }
    }

    companion object {
        const val LEASE_DURATION_MS = 12L * 60L * 60L * 1000L
        const val RENEW_INTERVAL_MS = 6L * 60L * 60L * 1000L
        const val CHECK_INTERVAL_MS = 5L * 60L * 1000L
    }
}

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
    private var recordingWakeLock: PowerManager.WakeLock? = null
    private val recordingWakeLockTracker = WakeLockRenewalTracker()
    private var wakeLockRenewalJob: Job? = null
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
    @Volatile private var lastEcgSampleWallMs = 0L

    private val healthAlertTracker = HealthAlertTracker()
    private var everConnectedThisSession = false
    @Volatile private var wantConnection = false
    @Volatile private var nativeFallbackActive = false
    @Volatile private var lastDriverHandoffWallMs = 0L
    private var driverHandoffJob: Job? = null
    private var healthAlertJob: Job? = null
    private var ecgLivenessJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentService = this
        createNotificationChannel()
        DeviceHealthAlertManager.ensureAlertChannel(this)

        val db = AppDatabase.getDatabase(applicationContext)
        repository = EcgRepository.from(db)
        recorder = HolterSessionRecorder(applicationContext, repository, scope, ownsScope = false)

        polarSdkWrapper = PolarBleSdkWrapper(applicationContext)
        bleManager = PolarH10BleManager(applicationContext)

        polarSdkWrapper.onSdkDiscoveryFallbackNeeded = {
            val sdkState = polarSdkWrapper.connectionState.value
            val nativeState = bleManager.connectionState.value
            val now = System.currentTimeMillis()
            if (wantConnection &&
                BleDriverCoordinator.shouldLaunchNativeFallback(sdkState, nativeState) &&
                now - lastDriverHandoffWallMs > 15_000L
            ) {
                Log.i(TAG, "Polar SDK discovery exhausted; handing off exclusively to native BLE fallback")
                BleDiagnosticsLog.append("SVC", "Handoff SDK -> Native GATT fallback")
                lastDriverHandoffWallMs = now
                nativeFallbackActive = true
                polarSdkWrapper.setAutoReconnectEnabled(false)
                bleManager.startScan(autoRescan = false)
                true
            } else {
                Log.d(TAG, "Skipping native BLE fallback (sdk=$sdkState native=$nativeState)")
                BleDiagnosticsLog.append("SVC", "Fallback skipped (want=$wantConnection sdk=$sdkState native=$nativeState)")
                false
            }
        }

        // Strict mutual exclusion: cancel the other driver as soon as one starts connecting or connects.
        // Running SDK + native GATT against the same Polar H10 causes PMD/notification contention and disconnects.
        scope.launch {
            polarSdkWrapper.connectionState.collect { state ->
                if (BleDriverCoordinator.shouldCancelNative(state)) {
                    nativeFallbackActive = false
                    driverHandoffJob?.cancel()
                    bleManager.cancelForExternalDriver()
                    val nativeState = bleManager.connectionState.value
                    if (nativeState !is BleConnectionState.Disconnected) {
                        Log.i(TAG, "SDK ${state::class.simpleName}; stopping native fallback driver")
                        bleManager.stopScan()
                        bleManager.disconnect()
                    }
                }
            }
        }
        scope.launch {
            bleManager.connectionState.collect { state ->
                when (state) {
                    is BleConnectionState.Connected -> {
                        val sdkState = polarSdkWrapper.connectionState.value
                        if (sdkState is BleConnectionState.Connected || sdkState is BleConnectionState.Connecting) {
                            Log.w(TAG, "Native connected while SDK is ${sdkState::class.simpleName}; dropping native to prevent conflict")
                            nativeFallbackActive = false
                            bleManager.disconnect()
                        } else {
                            Log.i(TAG, "Native connected; stopping the SDK driver to prevent dual-connection conflict")
                            polarSdkWrapper.cancelForExternalDriver()
                        }
                    }
                    is BleConnectionState.Disconnected, is BleConnectionState.Error -> {
                        // Hand ownership back to the official SDK only after a settle delay so the
                        // two drivers never ping-pong connection ownership.
                        if (nativeFallbackActive) {
                            nativeFallbackActive = false
                            driverHandoffJob?.cancel()
                            driverHandoffJob = scope.launch {
                                delay(2_500L)
                                if (wantConnection &&
                                    BleDriverCoordinator.shouldLaunchNativeFallback(
                                        polarSdkWrapper.connectionState.value,
                                        bleManager.connectionState.value
                                    ) &&
                                    !polarSdkWrapper.isUserDisconnected &&
                                    hasBluetoothPermissions()
                                ) {
                                    Log.i(TAG, "Native fallback ended; handing connection ownership back to Polar SDK")
                                    BleDiagnosticsLog.append("SVC", "Handoff Native -> Polar SDK")
                                    lastDriverHandoffWallMs = System.currentTimeMillis()
                                    bleManager.stopScan()
                                    polarSdkWrapper.startDiscovery(autoRetryOnTimeout = true)
                                }
                            }
                        }
                    }
                    is BleConnectionState.Connecting -> {
                        driverHandoffJob?.cancel()
                        polarSdkWrapper.cancelForExternalDriver()
                    }
                    else -> Unit
                }
            }
        }

        // Unified connection state & telemetry relay into companion StateFlows for ViewModel observation
        scope.launch {
            combine(
                polarSdkWrapper.connectionState,
                bleManager.connectionState
            ) { sdkState, nativeState ->
                BleDriverCoordinator.resolveConnectionState(sdkState, nativeState)
            }.distinctUntilChanged().collect { state ->
                if (state is BleConnectionState.Connected) {
                    everConnectedThisSession = true
                }
                _connectionState.value = state
            }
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
                updateWakeLock(t.isStreaming)
                updateRecordingWakeLock(t.isRecording)
                renderNotification()
            }
        }

        startLiveArrhythmiaMonitor()
        startHealthAlertWatchdog()
        startEcgLivenessMonitor()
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

        if (action != null && action != ACTION_REFRESH_NOTIFICATION) {
            BleDiagnosticsLog.append("SVC", "onStartCommand($action)")
        }

        when (action) {
            null -> {
                // OS restarted service via START_STICKY after a process kill
                Log.i(TAG, "Service restarted by OS (START_STICKY); checking for active RECORDING session")
                BleDiagnosticsLog.append("SVC", "onStartCommand(null / START_STICKY)")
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
            ACTION_RESET_BLE -> resetBleInternal()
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
                        BleDiagnosticsLog.append("SVC", "Resumed active session ${resumed.sessionId}; auto-scanning")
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
        wantConnection = true
        driverHandoffJob?.cancel()
        val sdkState = polarSdkWrapper.connectionState.value
        val nativeState = bleManager.connectionState.value
        if (sdkState is BleConnectionState.Connected ||
            nativeState is BleConnectionState.Connected ||
            sdkState is BleConnectionState.Connecting ||
            nativeState is BleConnectionState.Connecting ||
            sdkState is BleConnectionState.Scanning
        ) {
            return
        }
        nativeFallbackActive = false
        bleManager.cancelForExternalDriver()
        polarSdkWrapper.startDiscovery(autoRetryOnTimeout = true)
    }

    private fun stopScanInternal() {
        wantConnection = false
        nativeFallbackActive = false
        driverHandoffJob?.cancel()
        polarSdkWrapper.stopDiscovery()
        bleManager.stopScan()
        bleManager.disconnect()
    }

    private fun disconnectInternal() {
        wantConnection = false
        nativeFallbackActive = false
        driverHandoffJob?.cancel()
        everConnectedThisSession = false
        DeviceHealthAlertManager.clearAlert(this, HealthAlertType.SENSOR_DISCONNECTED)
        DeviceHealthAlertManager.clearAlert(this, HealthAlertType.POOR_SKIN_CONTACT)
        polarSdkWrapper.disconnect()
        bleManager.disconnect()
        _isEcgDataFlowing.value = false
        if (!recorder.isRecording.value) {
            _signalQuality.value = SignalQualityStatus()
        }
    }

    private fun resetBleInternal() {
        wantConnection = false
        nativeFallbackActive = false
        driverHandoffJob?.cancel()
        everConnectedThisSession = false
        DeviceHealthAlertManager.clearAlert(this, HealthAlertType.SENSOR_DISCONNECTED)
        DeviceHealthAlertManager.clearAlert(this, HealthAlertType.POOR_SKIN_CONTACT)
        polarSdkWrapper.forgetSavedDeviceAndReset()
        bleManager.disconnect()
        _isEcgDataFlowing.value = false
        _secondsSinceLastEcgSample.value = 0L
        if (!recorder.isRecording.value) {
            _signalQuality.value = SignalQualityStatus()
        }
        _serviceMessage.value = "BLE session reset and saved Polar H10 cleared."
    }

    private fun startRecordingInternal() {
        updateRecordingWakeLock(true)
        scope.launch(Dispatchers.IO) {
            recorder.startRecording()
        }
    }

    private fun stopRecordingInternal() {
        scope.launch(Dispatchers.IO) {
            try {
                recorder.stopRecording(bleContactDetected = _skinContactStatus.value)
            } finally {
                updateRecordingWakeLock(false)
            }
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
        lastEcgSampleWallMs = wallNow
        if (!_isEcgDataFlowing.value) {
            _isEcgDataFlowing.value = true
            _secondsSinceLastEcgSample.value = 0L
        }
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
                            val liveTs = LongArray(liveSamples.size) { liveSamples[it].timestampMs }
                            val liveClass = BeatClassifier.classify(
                                peaks = livePeaks,
                                signal = liveSignal,
                                fs = fs,
                                startTimestampMs = liveStart,
                                bleContactDetected = _skinContactStatus.value,
                                sampleTimestampsMs = liveTs
                            )
                            val arrhythmiaOnlyEvents = liveClass.events.filter { it.type.isArrhythmia }
                            val newSnapshots = BeatClassifier.extractLeadSnapshots(
                                events = arrhythmiaOnlyEvents,
                                annotations = liveClass.annotations,
                                signal = liveSignal,
                                fs = fs,
                                startTimestampMs = liveStart,
                                windowDurationSeconds = 6.0f,
                                sampleTimestampsMs = liveTs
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

    /**
     * Monitors whether real ECG frames are actively arriving. Marks signal stale after 5 s
     * of silence and clears stale OK (100%) contact status so the UI never pretends a frozen
     * trace is live.
     */
    private fun startEcgLivenessMonitor() {
        ecgLivenessJob?.cancel()
        ecgLivenessJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val now = System.currentTimeMillis()
                val lastMs = lastEcgSampleWallMs
                val connected = _connectionState.value is BleConnectionState.Connected
                val flowing = connected && lastMs > 0L && (now - lastMs) <= ECG_STALE_THRESHOLD_MS
                _isEcgDataFlowing.value = flowing
                if (flowing) {
                    _secondsSinceLastEcgSample.value = 0L
                } else {
                    if (lastMs > 0L) {
                        _secondsSinceLastEcgSample.value = ((now - lastMs) / 1000L).coerceAtLeast(0L)
                    }
                    val prev = _signalQuality.value
                    if (prev.state != SignalQualityState.UNKNOWN) {
                        _signalQuality.value = SignalQualityStatus(
                            state = SignalQualityState.UNKNOWN,
                            leadOffEpisodes = prev.leadOffEpisodes,
                            artifactEpisodes = prev.artifactEpisodes
                        )
                    }
                }
            }
        }
    }

    /**
     * Evaluates sensor disconnect (>30 s), sustained poor skin contact (>=30 s),
     * low Polar H10 battery, and low phone storage every 5 s. Alerts fire on the
     * high-priority vibrating channel strictly once per cooldown window.
     */
    private fun startHealthAlertWatchdog() {
        healthAlertJob?.cancel()
        healthAlertJob = scope.launch {
            while (isActive) {
                delay(5_000L)
                try {
                    val now = System.currentTimeMillis()
                    val isConnected = _connectionState.value is BleConnectionState.Connected
                    val monitorDisconnect = recorder.isRecording.value || everConnectedThisSession

                    val shouldAlertDisconnect = healthAlertTracker.evaluateDisconnect(
                        monitorDisconnect = monitorDisconnect,
                        isConnected = isConnected,
                        nowMs = now
                    )
                    if (shouldAlertDisconnect) {
                        val downSec = ((now - healthAlertTracker.disconnectedSinceMs) / 1000L).coerceAtLeast(30L)
                        DeviceHealthAlertManager.postAlert(
                            applicationContext,
                            HealthAlertType.SENSOR_DISCONNECTED,
                            "No Polar H10 connection for ${downSec}s. Check chest strap and Bluetooth."
                        )
                    } else if (isConnected || !monitorDisconnect) {
                        DeviceHealthAlertManager.clearAlert(applicationContext, HealthAlertType.SENSOR_DISCONNECTED)
                    }

                    val hasPoorContact = _skinContactStatus.value == false ||
                        _signalQuality.value.state == SignalQualityState.POOR_SKIN_CONTACT
                    val shouldAlertContact = healthAlertTracker.evaluatePoorContact(
                        isConnected = isConnected,
                        hasPoorContact = hasPoorContact,
                        nowMs = now
                    )
                    if (shouldAlertContact) {
                        DeviceHealthAlertManager.postAlert(
                            applicationContext,
                            HealthAlertType.POOR_SKIN_CONTACT,
                            "Sustained poor chest strap contact detected. Moisten electrodes and adjust strap."
                        )
                    } else if (!isConnected || !hasPoorContact) {
                        DeviceHealthAlertManager.clearAlert(applicationContext, HealthAlertType.POOR_SKIN_CONTACT)
                    }

                    val batteryPct = _batteryLevel.value
                    if (healthAlertTracker.evaluateSensorBattery(isConnected, batteryPct, now)) {
                        DeviceHealthAlertManager.postAlert(
                            applicationContext,
                            HealthAlertType.LOW_SENSOR_BATTERY,
                            "Polar H10 battery is at $batteryPct%. Replace CR2025 battery soon to avoid recording loss."
                        )
                    } else if (batteryPct >= HealthAlertTracker.BATTERY_RECOVER_THRESHOLD_PERCENT) {
                        DeviceHealthAlertManager.clearAlert(applicationContext, HealthAlertType.LOW_SENSOR_BATTERY)
                    }

                    val availBytes = DeviceHealthAlertManager.getAvailableStorageBytes(applicationContext)
                    if (healthAlertTracker.evaluatePhoneStorage(availBytes, now)) {
                        val availMb = availBytes / (1024L * 1024L)
                        DeviceHealthAlertManager.postAlert(
                            applicationContext,
                            HealthAlertType.LOW_PHONE_STORAGE,
                            "Only $availMb MB of free phone storage remaining. Free space to keep Holter recording safe."
                        )
                    } else if (availBytes >= HealthAlertTracker.STORAGE_RECOVER_THRESHOLD_BYTES) {
                        DeviceHealthAlertManager.clearAlert(applicationContext, HealthAlertType.LOW_PHONE_STORAGE)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Health alert watchdog tick failed safely: ${e.message}")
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
                if (wakeLock == null || wakeLock?.isHeld != true || now - lastWakeLockRefreshMs > WakeLockRenewalTracker.RENEW_INTERVAL_MS) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    if (wakeLock == null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PolarEcg:H10StreamWakeLock").apply {
                            setReferenceCounted(false)
                        }
                    }
                    wakeLock?.acquire(WakeLockRenewalTracker.LEASE_DURATION_MS)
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

    /**
     * Manages the dedicated recording wake lock with a periodic 5-minute watchdog loop
     * that renews the 12 h lease every 6 h so 24-48 h recordings never lose CPU wakefulness,
     * and releases the lock immediately on Stop or service teardown.
     */
    private fun updateRecordingWakeLock(recording: Boolean) {
        try {
            val now = System.currentTimeMillis()
            val held = recordingWakeLock?.isHeld == true
            val action = recordingWakeLockTracker.evaluate(recording, now, held)
            when (action) {
                WakeLockAction.ACQUIRE, WakeLockAction.RENEW -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    if (recordingWakeLock == null) {
                        recordingWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PolarEcg:H10HolterWakeLock").apply {
                            setReferenceCounted(false)
                        }
                    }
                    recordingWakeLock?.acquire(WakeLockRenewalTracker.LEASE_DURATION_MS)
                    Log.i(TAG, "Recording WakeLock ${action.name} (renewCount=${recordingWakeLockTracker.renewCount})")
                }
                WakeLockAction.RELEASE -> {
                    if (recordingWakeLock?.isHeld == true) {
                        recordingWakeLock?.release()
                    }
                    recordingWakeLock = null
                    Log.i(TAG, "Recording WakeLock RELEASED")
                }
                WakeLockAction.NONE -> Unit
            }

            if (recording) {
                if (wakeLockRenewalJob?.isActive != true) {
                    wakeLockRenewalJob = scope.launch {
                        while (isActive && recorder.isRecording.value) {
                            delay(WakeLockRenewalTracker.CHECK_INTERVAL_MS)
                            if (recorder.isRecording.value) {
                                updateRecordingWakeLock(true)
                            }
                        }
                    }
                }
            } else {
                wakeLockRenewalJob?.cancel()
                wakeLockRenewalJob = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Recording WakeLock operation failed safely: ${e.message}")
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
        driverHandoffJob?.cancel()
        driverHandoffJob = null
        healthAlertJob?.cancel()
        healthAlertJob = null
        ecgLivenessJob?.cancel()
        ecgLivenessJob = null
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        try {
            scope.cancel()
        } catch (_: Exception) {
        }
        updateRecordingWakeLock(false)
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
        private const val ECG_STALE_THRESHOLD_MS = 5_000L

        const val ACTION_ENSURE_RUNNING = "com.example.ble.ACTION_ENSURE_RUNNING"
        const val ACTION_START_SCAN = "com.example.ble.ACTION_START_SCAN"
        const val ACTION_STOP_SCAN = "com.example.ble.ACTION_STOP_SCAN"
        const val ACTION_DISCONNECT = "com.example.ble.ACTION_DISCONNECT"
        const val ACTION_RESET_BLE = "com.example.ble.ACTION_RESET_BLE"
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

        private val _isEcgDataFlowing = MutableStateFlow(false)
        val isEcgDataFlowing: StateFlow<Boolean> = _isEcgDataFlowing.asStateFlow()

        private val _secondsSinceLastEcgSample = MutableStateFlow(0L)
        val secondsSinceLastEcgSample: StateFlow<Long> = _secondsSinceLastEcgSample.asStateFlow()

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