package com.example.ble

import android.content.Context
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.AccSample
import com.example.model.EcgSample
import com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.model.PolarAccelerometerData
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarEcgData
import com.polar.sdk.api.model.PolarHrData
import com.polar.sdk.api.model.PolarSensorSetting
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Official Polar BLE SDK Wrapper for Polar H10 heart rate & ECG sensors.
 *
 * Designed for seamless launch, relaunch, manual disconnect/reconnect, and Dual-BLE coexistence:
 * - Single-flight deterministic reconnect state machine (SDK auto-reconnect disabled so layers never fight)
 * - Generation-guarded callbacks to ignore stale disconnects/errors from superseded attempts
 * - Serialized PMD control-point ordering: ECG starts strictly first; ACC & clock sync wait for ECG data
 * - Patient watchdog that retries ECG streaming with backoff instead of forcing disconnect loops
 */
class PolarBleSdkWrapper(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "PolarBleSdkWrapper coroutine caught error safely: ${t.message}", t)
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)

    private val sessionGuard = ConnectionSessionGuard()
    private val watchdogPolicy = EcgStreamWatchdogPolicy()
    private val streamLock = Any()

    @Volatile private var ecgDisposable: Disposable? = null
    @Volatile private var accDisposable: Disposable? = null
    @Volatile private var clockDisposable: Disposable? = null
    @Volatile private var scanDisposable: Disposable? = null

    private var reconnectJob: Job? = null
    private var scanTimeoutJob: Job? = null
    private var streamWatchdogJob: Job? = null
    private var ecgRetryJob: Job? = null
    private var accStartJob: Job? = null
    private var clockSyncJob: Job? = null
    private var connectStartJob: Job? = null
    private var connectTimeoutJob: Job? = null
    @Volatile private var disconnectInFlightJob: Job? = null
    @Volatile private var disconnectCompletedDeferred: CompletableDeferred<Unit>? = null

    private val liveFilter = EcgFilter.LiveFilter(fs = 130f, hpCutoffHz = 0.5f, lpCutoffHz = 40f)
    private val ecgClockAligner = PolarTimestampConverter.ClockAligner()
    private val accClockAligner = PolarTimestampConverter.ClockAligner()

    private val _connectionState = MutableStateFlow<BleConnectionState>(BleConnectionState.Disconnected)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _batteryLevel = MutableStateFlow(0)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    private val _currentHeartRate = MutableStateFlow(0)
    val currentHeartRate: StateFlow<Int> = _currentHeartRate.asStateFlow()

    // null = unsupported or disconnected; true = strap contact OK; false = strap lifted off skin
    private val _skinContactStatus = MutableStateFlow<Boolean?>(null)
    val skinContactStatus: StateFlow<Boolean?> = _skinContactStatus.asStateFlow()

    private val _liveSampleFlow = MutableSharedFlow<EcgSample>(
        replay = 100,
        extraBufferCapacity = 8192,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val liveSampleFlow: SharedFlow<EcgSample> = _liveSampleFlow.asSharedFlow()

    private val _liveAccFlow = MutableSharedFlow<AccSample>(
        replay = 0,
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val liveAccFlow: SharedFlow<AccSample> = _liveAccFlow.asSharedFlow()

    private val _discoveredDevices = MutableStateFlow<List<PolarDeviceInfo>>(emptyList())
    val discoveredDevices: StateFlow<List<PolarDeviceInfo>> = _discoveredDevices.asStateFlow()

    @Volatile
    private var connectedDeviceName: String = "Polar H10"
    @Volatile
    private var lastDesiredDeviceId: String? = null
    @Volatile
    private var ecgTransientRetryCount: Int = 0
    @Volatile
    private var reconnectAttempt: Int = 0
    @Volatile
    private var consecutiveSilentLinkRecycles: Int = 0

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE)
    }

    /**
     * Called strictly AFTER SDK discovery/reconnect stops so the native GATT fallback
     * can run solo. Return true if the service launched the fallback driver.
     */
    var onSdkDiscoveryFallbackNeeded: (() -> Boolean)? = null

    val api: PolarBleApi by lazy {
        PolarBleApiDefaultImpl.defaultImplementation(
            context.applicationContext,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
                PolarBleApi.PolarBleSdkFeature.FEATURE_HR,
                PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO
            )
        )
    }

    init {
        lastDesiredDeviceId = prefs.getString("last_polar_device_id", null)
        connectedDeviceName = prefs.getString("last_polar_device_name", "Polar H10") ?: "Polar H10"

        try {
            api.setPolarFilter(false)
            // Single-flight reconnect state machine in this wrapper owns reconnection exclusively
            api.setAutomaticReconnection(false)
            api.setApiLogger { message ->
                Log.d("PolarSdkLogger", message)
                BleDiagnosticsLog.append("SDK", message)
            }

            api.setApiCallback(object : PolarBleApiCallback() {
                override fun blePowerStateChanged(powered: Boolean) {
                    Log.d(TAG, "Bluetooth power state changed: powered=$powered")
                    BleDiagnosticsLog.append("SDK-CB", "blePowerStateChanged(powered=$powered)")
                    if (!powered) {
                        cancelStreamAndAuxJobs()
                        stopDiscoveryInternal(keepState = true)
                        _connectionState.value = BleConnectionState.Error("Bluetooth is disabled. Turn on Bluetooth to stream Live ECG.")
                    } else if (!sessionGuard.userInitiatedDisconnect &&
                        sessionGuard.connectedDeviceId == null &&
                        lastDesiredDeviceId != null
                    ) {
                        startAutoReconnectWatchdog()
                    }
                }

                override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                    if (sessionGuard.userInitiatedDisconnect) return
                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10 (${polarDeviceInfo.deviceId})" }
                    Log.i(TAG, "Connecting to Polar device: $name [${polarDeviceInfo.deviceId}]")
                    BleDiagnosticsLog.append("SDK-CB", "deviceConnecting($name [${polarDeviceInfo.deviceId}/${polarDeviceInfo.address}])")
                    connectedDeviceName = name
                    rememberDesiredDevice(polarDeviceInfo.deviceId, name)
                    _connectionState.value = BleConnectionState.Connecting(name)
                }

                override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                    val deviceId = polarDeviceInfo.deviceId
                    val address = polarDeviceInfo.address
                    val gen = sessionGuard.onDeviceConnected(deviceId, address)
                    if (gen < 0L) {
                        Log.i(TAG, "Ignoring late deviceConnected for $deviceId [$address] after user disconnect")
                        BleDiagnosticsLog.append("SDK-CB", "Ignoring late deviceConnected($deviceId) after user disconnect")
                        safelyDisconnectSdkDevice(deviceId)
                        return
                    }

                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10" }
                    Log.i(TAG, "Connected to Polar device: $name [$deviceId / $address] (gen=$gen)")
                    BleDiagnosticsLog.append("SDK-CB", "deviceConnected($name [$deviceId/$address], gen=$gen)")
                    reconnectJob?.cancel()
                    reconnectJob = null
                    connectStartJob?.cancel()
                    connectStartJob = null
                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null
                    stopDiscoveryInternal(keepState = true)
                    cancelStreamAndAuxJobs()
                    disposeStreamDisposables()

                    reconnectAttempt = 0
                    ecgTransientRetryCount = 0
                    connectedDeviceName = name
                    rememberDesiredDevice(deviceId, name)
                    liveFilter.reset()
                    ecgClockAligner.reset()
                    accClockAligner.reset()
                    watchdogPolicy.onConnected(System.currentTimeMillis())

                    _connectionState.value = BleConnectionState.Connected(name, isStreaming = false)
                    startStreamWatchdog(deviceId, gen)
                }

                override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo) {
                    val deviceId = polarDeviceInfo.deviceId
                    val address = polarDeviceInfo.address
                    // Signal any teardown coroutine awaiting SESSION_CLOSED confirmation
                    disconnectCompletedDeferred?.complete(Unit)

                    val decision = sessionGuard.onDeviceDisconnected(deviceId, address = address)
                    Log.i(
                        TAG,
                        "deviceDisconnected($deviceId / $address): ignore=${decision.shouldIgnore}, " +
                            "reconnect=${decision.shouldReconnect}, userInit=${sessionGuard.userInitiatedDisconnect}"
                    )
                    BleDiagnosticsLog.append(
                        "SDK-CB",
                        "deviceDisconnected($deviceId/$address) ignore=${decision.shouldIgnore} reconnect=${decision.shouldReconnect} userInit=${sessionGuard.userInitiatedDisconnect}"
                    )
                    if (decision.shouldIgnore) return

                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null
                    cancelStreamAndAuxJobs()
                    disposeStreamDisposables()
                    clearTelemetryState()

                    if (decision.shouldReconnect) {
                        if (lastDesiredDeviceId == null && deviceId.isNotBlank()) {
                            lastDesiredDeviceId = deviceId
                        }
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
                        startAutoReconnectWatchdog()
                    } else {
                        _connectionState.value = BleConnectionState.Disconnected
                    }
                }

                override fun streamingFeaturesReady(
                    identifier: String,
                    features: Set<PolarBleApi.PolarDeviceDataType>
                ) {
                    val gen = sessionGuard.currentGeneration
                    if (!sessionGuard.isConnectedTo(identifier, gen)) {
                        Log.d(TAG, "Ignoring streamingFeaturesReady for non-active device $identifier")
                        return
                    }
                    val activeId = sessionGuard.connectedDeviceId ?: identifier
                    Log.i(TAG, "Streaming features ready for $identifier (active=$activeId, gen=$gen): $features")
                    BleDiagnosticsLog.append("SDK-CB", "streamingFeaturesReady($identifier): $features")
                    val now = System.currentTimeMillis()
                    watchdogPolicy.onTelemetryReceived(now)
                    if (features.contains(PolarBleApi.PolarDeviceDataType.ACC)) {
                        watchdogPolicy.onAccFeatureReady()
                    }
                    if (features.contains(PolarBleApi.PolarDeviceDataType.ECG)) {
                        watchdogPolicy.onEcgFeatureReady(now)
                        // Start ECG strictly first; ACC & clock sync wait for the first ECG packet
                        if (!watchdogPolicy.ecgStartInFlight && !watchdogPolicy.firstSampleSeen) {
                            startEcgStreaming(activeId, gen, isRetry = false)
                        }
                    }
                }

                override fun hrFeatureReady(identifier: String) {
                    if (!sessionGuard.matchesActiveDevice(identifier)) return
                    Log.i(TAG, "HR feature ready for $identifier")
                    BleDiagnosticsLog.append("SDK-CB", "hrFeatureReady($identifier)")
                    watchdogPolicy.onTelemetryReceived(System.currentTimeMillis())
                }

                override fun hrNotificationReceived(
                    identifier: String,
                    data: PolarHrData.PolarHrSample
                ) {
                    if (!sessionGuard.matchesActiveDevice(identifier)) return
                    if (_currentHeartRate.value == 0 && data.hr > 0) {
                        BleDiagnosticsLog.append("SDK-CB", "First HR=${data.hr} contact=${if (data.contactStatusSupported) data.contactStatus else "n/a"}")
                    }
                    watchdogPolicy.onTelemetryReceived(System.currentTimeMillis())
                    _currentHeartRate.value = data.hr
                    _skinContactStatus.value = if (data.contactStatusSupported) data.contactStatus else null
                }

                override fun batteryLevelReceived(identifier: String, level: Int) {
                    if (!sessionGuard.matchesActiveDevice(identifier)) return
                    Log.i(TAG, "Battery level for $identifier: $level%")
                    BleDiagnosticsLog.append("SDK-CB", "batteryLevelReceived($identifier): $level%")
                    watchdogPolicy.onTelemetryReceived(System.currentTimeMillis())
                    _batteryLevel.value = level
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Polar API initialization warning: ${e.message}", e)
            BleDiagnosticsLog.append("SDK-ERR", "init failed: ${e.message}")
        }
    }

    private fun rememberDesiredDevice(deviceId: String, deviceName: String) {
        if (deviceId.isBlank()) return
        lastDesiredDeviceId = deviceId
        prefs.edit()
            .putString("last_polar_device_id", deviceId)
            .putString("last_polar_device_name", deviceName)
            .apply()
    }

    private fun clearTelemetryState() {
        _currentHeartRate.value = 0
        _batteryLevel.value = 0
        _skinContactStatus.value = null
        liveFilter.reset()
        ecgClockAligner.reset()
        accClockAligner.reset()
    }

    private fun cancelStreamAndAuxJobs() {
        streamWatchdogJob?.cancel()
        streamWatchdogJob = null
        ecgRetryJob?.cancel()
        ecgRetryJob = null
        accStartJob?.cancel()
        accStartJob = null
        clockSyncJob?.cancel()
        clockSyncJob = null
    }

    private fun disposeStreamDisposables() {
        synchronized(streamLock) {
            try { ecgDisposable?.dispose() } catch (_: Exception) {}
            ecgDisposable = null
            try { accDisposable?.dispose() } catch (_: Exception) {}
            accDisposable = null
            try { clockDisposable?.dispose() } catch (_: Exception) {}
            clockDisposable = null
        }
    }

    private fun safelyDisconnectSdkDevice(deviceId: String) {
        try {
            api.disconnectFromDevice(deviceId)
        } catch (e: Exception) {
            Log.w(TAG, "disconnectFromDevice($deviceId) warning: ${e.message}")
        }
    }

    private suspend fun awaitPendingDisconnect() {
        val job = disconnectInFlightJob ?: return
        if (job.isActive) {
            Log.d(TAG, "Waiting for in-flight disconnect teardown to finish before starting BLE scan/connect")
            withTimeoutOrNull(DISCONNECT_JOIN_TIMEOUT_MS) {
                job.join()
            }
        }
    }

    private suspend fun stopStreamsAndDisconnectCleanly(deviceId: String, allowReconnectAfter: Boolean) {
        // Avoid sending STOP_MEASUREMENT on user disconnect or fallback handoff so a shared Dual-BLE
        // stream owned by another app is never disrupted. Only send it during active-link recycle.
        val hadActiveStreams = allowReconnectAfter &&
            synchronized(streamLock) { ecgDisposable != null || accDisposable != null }
        if (hadActiveStreams) {
            try {
                withTimeoutOrNull(STOP_STREAM_BEFORE_DISCONNECT_MS) {
                    val stopDeferred = CompletableDeferred<Unit>()
                    val stopD = api.stopOfflineRecording(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
                        .subscribeOn(Schedulers.io())
                        .timeout(STOP_STREAM_BEFORE_DISCONNECT_MS, TimeUnit.MILLISECONDS)
                        .onErrorComplete()
                        .subscribe({ stopDeferred.complete(Unit) }, { stopDeferred.complete(Unit) })
                    try {
                        stopDeferred.await()
                    } finally {
                        try { stopD.dispose() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
            delay(150L)
        }

        val disconnectAck = CompletableDeferred<Unit>()
        disconnectCompletedDeferred = disconnectAck
        safelyDisconnectSdkDevice(deviceId)
        val confirmed = withTimeoutOrNull(DISCONNECT_CONFIRM_TIMEOUT_MS) {
            disconnectAck.await()
            true
        } ?: false
        if (disconnectCompletedDeferred === disconnectAck) {
            disconnectCompletedDeferred = null
        }
        Log.i(TAG, "Disconnect teardown finished for $deviceId (confirmed=$confirmed, allowReconnect=$allowReconnectAfter)")
        BleDiagnosticsLog.append("SDK", "disconnectTeardown($deviceId) confirmed=$confirmed allowReconnect=$allowReconnectAfter")

        // Dispose after link close/timeout so Polar SDK stopPmdStreaming() won't double-send STOP
        disposeStreamDisposables()
        try {
            api.cleanup()
        } catch (_: Exception) {
        }
    }

    /**
     * Single-flight reconnect loop launched after unexpected drops or failed discovery.
     * Alternates cleanly between one bounded direct connect attempt (skipped when recycling
     * a dead/silent connected link) and active BLE scanning, stopping completely before
     * handing off to the native fallback driver.
     */
    private fun startAutoReconnectWatchdog(skipDirectConnect: Boolean = false) {
        if (sessionGuard.userInitiatedDisconnect) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            awaitPendingDisconnect()
            var allowDirectThisCycle = !skipDirectConnect
            while (isActive && !sessionGuard.userInitiatedDisconnect && sessionGuard.connectedDeviceId == null) {
                reconnectAttempt++
                val targetId = lastDesiredDeviceId

                val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
                if (settleMs > 0L) delay(settleMs)
                if (!isActive || sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId != null) break

                // Phase 1: Single direct reconnect attempt on first retry (brief RF drop only)
                if (targetId != null && reconnectAttempt == 1 && allowDirectThisCycle) {
                    val connectGen = sessionGuard.beginConnect(targetId)
                    try {
                        Log.i(TAG, "Direct reconnect to $targetId (attempt #$reconnectAttempt, gen=$connectGen)")
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
                        api.connectToDevice(targetId)
                    } catch (se: SecurityException) {
                        Log.w(TAG, "Auto-reconnect blocked by missing BT permission: ${se.message}")
                        _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to reconnect Polar H10.")
                        return@launch
                    } catch (e: Exception) {
                        Log.w(TAG, "Direct reconnect failed safely: ${e.message}")
                    }

                    var waitedDirect = 0L
                    while (waitedDirect < DIRECT_CONNECT_TIMEOUT_MS &&
                        isActive &&
                        !sessionGuard.userInitiatedDisconnect &&
                        sessionGuard.connectedDeviceId == null &&
                        sessionGuard.isGenerationCurrent(connectGen)
                    ) {
                        delay(400L)
                        waitedDirect += 400L
                    }

                    if (sessionGuard.connectedDeviceId != null || sessionGuard.userInitiatedDisconnect) break

                    // Clear hung direct-connect attempt and prune closed session cleanly before scanning
                    if (sessionGuard.isGenerationCurrent(connectGen) && sessionGuard.connectedDeviceId == null) {
                        sessionGuard.clearPendingWithoutDisconnect()
                        stopStreamsAndDisconnectCleanly(targetId, allowReconnectAfter = true)
                        delay(350L)
                    }
                    if (!isActive || sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId != null) break
                }
                allowDirectThisCycle = false

                // Prune any SESSION_CLOSED stale session before active BLE discovery
                try {
                    api.cleanup()
                } catch (_: Exception) {
                }

                // Phase 2: Active BLE scan for Polar H10
                val scanGen = sessionGuard.beginScan()
                Log.i(TAG, "Starting BLE rescan cycle #$reconnectAttempt (gen=$scanGen)")
                _connectionState.value = BleConnectionState.Scanning

                val matchedId = AtomicBoolean(false)
                var foundDevice: PolarDeviceInfo? = null
                stopDiscoveryInternal(keepState = true)

                try {
                    scanDisposable = api.searchForDevice()
                        .subscribeOn(Schedulers.io())
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(
                            { deviceInfo ->
                                if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@subscribe
                                val matchesTarget = targetId != null && deviceInfo.deviceId.equals(targetId, ignoreCase = true)
                                val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                    deviceInfo.name.contains("H10", ignoreCase = true)
                                if ((matchesTarget || isPolar) && matchedId.compareAndSet(false, true)) {
                                    foundDevice = deviceInfo
                                    Log.i(TAG, "H10 found during rescan: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                }
                            },
                            { error ->
                                Log.w(TAG, "Auto-rescan cycle error: ${error.localizedMessage}")
                            }
                        )
                } catch (se: SecurityException) {
                    _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
                    return@launch
                } catch (e: Exception) {
                    Log.w(TAG, "Auto-rescan failed to start: ${e.message}")
                }

                var waitedScan = 0L
                while (waitedScan < SCAN_WINDOW_MS &&
                    isActive &&
                    !sessionGuard.userInitiatedDisconnect &&
                    sessionGuard.connectedDeviceId == null &&
                    !matchedId.get()
                ) {
                    delay(300L)
                    waitedScan += 300L
                }

                // Always stop scanner BEFORE calling connectToDevice to avoid Android BLE contention
                stopDiscoveryInternal(keepState = true)

                if (!isActive || sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId != null) break

                val dev = foundDevice
                if (dev != null) {
                    delay(SCAN_TO_CONNECT_SETTLE_MS)
                    if (!isActive || sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId != null) break

                    val connectGen = sessionGuard.beginConnect(dev.deviceId)
                    val devName = dev.name.ifEmpty { connectedDeviceName }
                    connectedDeviceName = devName
                    rememberDesiredDevice(dev.deviceId, devName)
                    _connectionState.value = BleConnectionState.Connecting(devName)
                    try {
                        api.connectToDevice(dev.deviceId)
                    } catch (se: SecurityException) {
                        _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
                        return@launch
                    } catch (e: Exception) {
                        Log.w(TAG, "Connect after rescan failed: ${e.message}")
                        sessionGuard.clearPendingWithoutDisconnect()
                    }

                    var waitedConn = 0L
                    while (waitedConn < DIRECT_CONNECT_TIMEOUT_MS &&
                        isActive &&
                        !sessionGuard.userInitiatedDisconnect &&
                        sessionGuard.connectedDeviceId == null &&
                        sessionGuard.isGenerationCurrent(connectGen)
                    ) {
                        delay(400L)
                        waitedConn += 400L
                    }

                    if (sessionGuard.connectedDeviceId != null || sessionGuard.userInitiatedDisconnect) break

                    if (sessionGuard.isGenerationCurrent(connectGen) && sessionGuard.connectedDeviceId == null) {
                        sessionGuard.clearPendingWithoutDisconnect()
                        stopStreamsAndDisconnectCleanly(dev.deviceId, allowReconnectAfter = true)
                        delay(350L)
                    }
                }

                if (!isActive || sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId != null) break

                // After 2 failed SDK cycles, stop SDK completely, prune closed sessions, and offer exclusive slot to native fallback
                if (reconnectAttempt >= 2) {
                    try {
                        api.cleanup()
                    } catch (_: Exception) {
                    }
                    _connectionState.value = BleConnectionState.Disconnected
                    val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                    if (handedOff) {
                        Log.i(TAG, "Handed discovery exclusively to native BLE fallback driver")
                        return@launch
                    }
                }

                val backoffMs = (2000L * reconnectAttempt.coerceAtMost(3)).coerceAtMost(6000L)
                delay(backoffMs)
            }
        }
    }

    private fun startStreamWatchdog(deviceId: String, gen: Long) {
        streamWatchdogJob?.cancel()
        streamWatchdogJob = scope.launch {
            while (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                delay(WATCHDOG_TICK_MS)
                if (!sessionGuard.isConnectedTo(deviceId, gen)) break

                val now = System.currentTimeMillis()

                // Safety net: if Polar SDK missed emitting streamingFeaturesReady on warm reconnect
                if (!watchdogPolicy.ecgFeatureReady && !watchdogPolicy.firstSampleSeen) {
                    val ready = try {
                        api.isFeatureReady(deviceId, PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING)
                    } catch (_: Exception) {
                        false
                    }
                    if (ready) {
                        Log.i(TAG, "Online streaming feature detected via readiness probe on $deviceId")
                        watchdogPolicy.onEcgFeatureReady(now)
                        if (!watchdogPolicy.ecgStartInFlight) {
                            startEcgStreaming(deviceId, gen, isRetry = false)
                        }
                        continue
                    }
                }

                when (watchdogPolicy.evaluate(now)) {
                    EcgWatchdogAction.NONE -> Unit
                    EcgWatchdogAction.RETRY_ECG_STREAM -> {
                        Log.w(TAG, "ECG stream silent on $deviceId (gen=$gen); retrying ECG start without disconnecting")
                        BleDiagnosticsLog.append("WATCHDOG", "RETRY_ECG_STREAM on $deviceId (gen=$gen)")
                        startEcgStreaming(deviceId, gen, isRetry = true)
                    }
                    EcgWatchdogAction.RECONNECT_LINK -> {
                        Log.w(TAG, "ECG stream stayed stalled after retries on $deviceId; recycling BLE link cleanly")
                        BleDiagnosticsLog.append(
                            "WATCHDOG",
                            "RECONNECT_LINK on $deviceId (telemetry=${watchdogPolicy.anyTelemetrySeen}, ecgReady=${watchdogPolicy.ecgFeatureReady}, firstSample=${watchdogPolicy.firstSampleSeen})"
                        )
                        forceReconnect(deviceId, gen)
                        break
                    }
                }
            }
        }
    }

    private fun forceReconnect(deviceId: String, expectedGen: Long) {
        if (!sessionGuard.isConnectedTo(deviceId, expectedGen)) return
        val recycleCount = if (!watchdogPolicy.firstSampleSeen) ++consecutiveSilentLinkRecycles else 1
        BleDiagnosticsLog.append("SDK", "forceReconnect($deviceId, recycle=$recycleCount/$MAX_SILENT_LINK_RECYCLES)")
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        cancelStreamAndAuxJobs()
        clearTelemetryState()
        sessionGuard.onDeviceDisconnected(deviceId, callbackGeneration = expectedGen)

        if (recycleCount > MAX_SILENT_LINK_RECYCLES) {
            Log.w(TAG, "Silent link recycled $MAX_SILENT_LINK_RECYCLES times with no ECG on $deviceId; offering exclusive fallback")
            BleDiagnosticsLog.append("SDK", "Max silent link recycles hit; offering native fallback")
            consecutiveSilentLinkRecycles = 0
            _connectionState.value = BleConnectionState.Disconnected
            val prevTeardown = disconnectInFlightJob
            disconnectInFlightJob = scope.launch {
                prevTeardown?.join()
                stopStreamsAndDisconnectCleanly(deviceId, allowReconnectAfter = false)
                if (!sessionGuard.userInitiatedDisconnect) {
                    val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                    if (!handedOff) {
                        _connectionState.value = BleConnectionState.Error(
                            "Polar H10 connected without streaming data. Check strap contact or toggle Bluetooth."
                        )
                    }
                }
            }
            return
        }

        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
        val prevTeardown = disconnectInFlightJob
        disconnectInFlightJob = scope.launch {
            prevTeardown?.join()
            stopStreamsAndDisconnectCleanly(deviceId, allowReconnectAfter = true)
            if (isActive && !sessionGuard.userInitiatedDisconnect && sessionGuard.connectedDeviceId == null) {
                // Skip direct connect on the stale session; force a fresh BLE scan after cleanup
                startAutoReconnectWatchdog(skipDirectConnect = true)
            }
        }
    }

    /**
     * Discovers nearby Polar devices using the official Polar BLE API.
     */
    fun startDiscovery(autoRetryOnTimeout: Boolean = true) {
        val scanGen = sessionGuard.beginScan()
        reconnectAttempt = 0
        ecgTransientRetryCount = 0
        consecutiveSilentLinkRecycles = 0
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        cancelStreamAndAuxJobs()
        stopDiscoveryInternal(keepState = true)
        _connectionState.value = BleConnectionState.Scanning
        BleDiagnosticsLog.append("SDK", "startDiscovery(lastDesired=$lastDesiredDeviceId, gen=$scanGen)")

        val found = ArrayList<PolarDeviceInfo>()
        val matched = AtomicBoolean(false)

        scanTimeoutJob = scope.launch {
            // Ensure any immediately preceding disconnect completes cleanly before scanning/connecting
            awaitPendingDisconnect()
            val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
            if (settleMs > 0L) delay(settleMs)
            if (!isActive || !sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@launch

            try {
                scanDisposable = api.searchForDevice()
                    .subscribeOn(Schedulers.io())
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe(
                        { deviceInfo ->
                            if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@subscribe
                            if (!found.any { it.deviceId == deviceInfo.deviceId }) {
                                found.add(deviceInfo)
                                _discoveredDevices.value = ArrayList(found)
                                val matchesLast = lastDesiredDeviceId != null &&
                                    deviceInfo.deviceId.equals(lastDesiredDeviceId, ignoreCase = true)
                                val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                    deviceInfo.name.contains("H10", ignoreCase = true)
                                if ((matchesLast || isPolar) && matched.compareAndSet(false, true)) {
                                    Log.i(TAG, "Matched Polar H10: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                    connectAfterStoppingScan(
                                        deviceInfo.deviceId,
                                        deviceInfo.name.ifEmpty { "Polar H10" }
                                    )
                                }
                            }
                        },
                        { error ->
                            if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@subscribe
                            Log.e(TAG, "Polar BLE scan failed: ${error.localizedMessage}", error)
                            stopDiscoveryInternal(keepState = true)
                            _connectionState.value = BleConnectionState.Disconnected
                            val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                            if (!handedOff) {
                                _connectionState.value = BleConnectionState.Error(
                                    "Scan failed: ${error.localizedMessage ?: "Check Bluetooth"}"
                                )
                                if (autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect) {
                                    startAutoReconnectWatchdog()
                                }
                            }
                        }
                    )
            } catch (se: SecurityException) {
                Log.e(TAG, "Missing Bluetooth permission for scan: ${se.message}")
                _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
                return@launch
            } catch (e: Exception) {
                Log.e(TAG, "Exception starting Polar discovery: ${e.message}", e)
                stopDiscoveryInternal(keepState = true)
                _connectionState.value = BleConnectionState.Disconnected
                val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                if (!handedOff) {
                    _connectionState.value = BleConnectionState.Error("BLE error: ${e.localizedMessage ?: "Unable to scan"}")
                }
                return@launch
            }

            delay(SCAN_TIMEOUT_MS)
            if (isActive &&
                sessionGuard.isGenerationCurrent(scanGen) &&
                !sessionGuard.userInitiatedDisconnect &&
                sessionGuard.connectedDeviceId == null &&
                !matched.get()
            ) {
                stopDiscoveryInternal(keepState = true)
                _connectionState.value = BleConnectionState.Disconnected
                val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                if (!handedOff && autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect) {
                    startAutoReconnectWatchdog()
                }
            }
        }
    }

    private fun connectAfterStoppingScan(deviceId: String, deviceName: String) {
        stopDiscoveryInternal(keepState = true)
        val connectGen = sessionGuard.beginConnect(deviceId)
        connectedDeviceName = deviceName
        rememberDesiredDevice(deviceId, deviceName)
        _connectionState.value = BleConnectionState.Connecting(deviceName)

        connectStartJob?.cancel()
        connectStartJob = scope.launch {
            delay(SCAN_TO_CONNECT_SETTLE_MS)
            if (!isActive || !sessionGuard.isGenerationCurrent(connectGen) || sessionGuard.userInitiatedDisconnect) {
                return@launch
            }
            issueConnectToDevice(deviceId, deviceName, connectGen)
        }
    }

    private fun issueConnectToDevice(deviceId: String, deviceName: String, connectGen: Long) {
        try {
            api.connectToDevice(deviceId)
        } catch (se: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission for connect: ${se.message}")
            _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
            return
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect to Polar device $deviceId", e)
            sessionGuard.clearPendingWithoutDisconnect()
            _connectionState.value = BleConnectionState.Connecting("$deviceName (Retrying)")
            startAutoReconnectWatchdog()
            return
        }

        // Guard against a hung connectToDevice that never fires deviceConnected/deviceDisconnected
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(DIRECT_CONNECT_TIMEOUT_MS)
            if (isActive &&
                sessionGuard.isGenerationCurrent(connectGen) &&
                !sessionGuard.userInitiatedDisconnect &&
                sessionGuard.connectedDeviceId == null
            ) {
                Log.w(TAG, "Connect attempt to $deviceId timed out; resetting and retrying")
                sessionGuard.clearPendingWithoutDisconnect()
                val prevTeardown = disconnectInFlightJob
                disconnectInFlightJob = scope.launch {
                    prevTeardown?.join()
                    stopStreamsAndDisconnectCleanly(deviceId, allowReconnectAfter = true)
                }
                delay(350L)
                if (isActive && !sessionGuard.userInitiatedDisconnect && sessionGuard.connectedDeviceId == null) {
                    startAutoReconnectWatchdog()
                }
            }
        }
    }

    private fun stopDiscoveryInternal(keepState: Boolean) {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        try {
            scanDisposable?.dispose()
        } catch (_: Exception) {
        }
        scanDisposable = null
        if (!keepState && _connectionState.value is BleConnectionState.Scanning) {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    /**
     * Stops active scanning/reconnect loops without disconnecting an already connected device.
     */
    fun stopDiscovery() {
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        stopDiscoveryInternal(keepState = sessionGuard.connectedDeviceId != null)
        if (sessionGuard.connectedDeviceId == null && _connectionState.value !is BleConnectionState.Error) {
            sessionGuard.clearPendingWithoutDisconnect()
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    /**
     * Cancels any in-flight scan/connect/reconnect attempt when another BLE driver takes over.
     */
    fun cancelForExternalDriver() {
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        cancelStreamAndAuxJobs()
        stopDiscoveryInternal(keepState = true)
        val pending = sessionGuard.pendingDeviceId
        if (pending != null && sessionGuard.connectedDeviceId == null) {
            sessionGuard.clearPendingWithoutDisconnect()
            val prevTeardown = disconnectInFlightJob
            disconnectInFlightJob = scope.launch {
                prevTeardown?.join()
                stopStreamsAndDisconnectCleanly(pending, allowReconnectAfter = false)
            }
        }
        if (sessionGuard.connectedDeviceId == null) {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    fun connect(deviceId: String, deviceName: String = "Polar H10") {
        stopDiscoveryInternal(keepState = true)
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        consecutiveSilentLinkRecycles = 0
        val connectGen = sessionGuard.beginConnect(deviceId)
        connectedDeviceName = deviceName
        rememberDesiredDevice(deviceId, deviceName)
        _connectionState.value = BleConnectionState.Connecting(deviceName)

        connectStartJob = scope.launch {
            awaitPendingDisconnect()
            val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
            if (settleMs > 0L) delay(settleMs)
            if (!isActive || !sessionGuard.isGenerationCurrent(connectGen) || sessionGuard.userInitiatedDisconnect) {
                return@launch
            }
            issueConnectToDevice(deviceId, deviceName, connectGen)
        }
    }

    fun disconnect() {
        val deviceId = sessionGuard.beginUserDisconnect()
        BleDiagnosticsLog.append("SDK", "user disconnect(target=${deviceId ?: lastDesiredDeviceId})")
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        consecutiveSilentLinkRecycles = 0
        cancelStreamAndAuxJobs()
        stopDiscoveryInternal(keepState = true)
        clearTelemetryState()
        _connectionState.value = BleConnectionState.Disconnected

        val targetId = deviceId ?: lastDesiredDeviceId
        val hadSession = deviceId != null
        val prevTeardown = disconnectInFlightJob
        disconnectInFlightJob = scope.launch {
            prevTeardown?.join()
            if (hadSession && targetId != null) {
                stopStreamsAndDisconnectCleanly(targetId, allowReconnectAfter = false)
            } else {
                disposeStreamDisposables()
                try {
                    api.cleanup()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun forgetSavedDeviceAndReset() {
        BleDiagnosticsLog.append("SDK", "forgetSavedDeviceAndReset(prev=$lastDesiredDeviceId)")
        lastDesiredDeviceId = null
        connectedDeviceName = "Polar H10"
        prefs.edit()
            .remove("last_polar_device_id")
            .remove("last_polar_device_name")
            .apply()
        disconnect()
    }

    private fun scheduleDeviceClockSync(deviceId: String, gen: Long) {
        if (clockSyncJob?.isActive == true) return
        clockSyncJob = scope.launch {
            delay(1500L)
            if (!isActive || !sessionGuard.isConnectedTo(deviceId, gen)) return@launch
            syncDeviceClockSafely(deviceId, gen)
        }
    }

    private fun syncDeviceClockSafely(deviceId: String, gen: Long) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        try {
            val d = api.setLocalTime(deviceId, Calendar.getInstance())
                .subscribeOn(Schedulers.io())
                .subscribe(
                    { Log.i(TAG, "Synchronized Polar H10 hardware clock for $deviceId") },
                    { err -> Log.w(TAG, "setLocalTime unavailable on $deviceId (will anchor clock offset): ${err.localizedMessage}") }
                )
            synchronized(streamLock) {
                try { clockDisposable?.dispose() } catch (_: Exception) {}
                clockDisposable = d
            }
        } catch (e: Exception) {
            Log.w(TAG, "setLocalTime skipped safely: ${e.message}")
        }
    }

    /**
     * Requests Polar H10 ECG stream settings and starts 130 Hz microvolt stream.
     */
    fun startEcgStreaming(deviceId: String) {
        val gen = sessionGuard.currentGeneration
        startEcgStreaming(deviceId, gen, isRetry = false)
    }

    /**
     * Clears any orphaned/active ECG measurement directly on the Polar H10 PMD control point.
     * In Polar BLE SDK 5.5.0, BDBleApiImpl.startStreaming() only calls stopPmdStreaming() inside
     * doFinally AFTER startMeasurement() succeeds, so if startMeasurement() fails with
     * ERROR_ALREADY_IN_STATE the stale stream is never stopped unless we explicitly send
     * STOP_MEASUREMENT. Verified in SDK 5.5.0 bytecode that stopOfflineRecording(id, ECG)
     * directly invokes BlePMDClient.stopMeasurement(PmdMeasurementType.ECG) with no extra gate.
     */
    private fun stopStaleEcgStreamCompletable(deviceId: String): Completable =
        Completable.defer {
            Log.i(TAG, "Sending PMD STOP_MEASUREMENT(ECG) to clear stale stream on $deviceId")
            api.stopOfflineRecording(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
        }
            .subscribeOn(Schedulers.io())
            .timeout(PMD_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .onErrorComplete { err ->
                Log.d(TAG, "PMD stop ECG ignored safely on $deviceId: ${err.localizedMessage}")
                true
            }
            .andThen(Completable.timer(PMD_STOP_TO_START_SETTLE_MS, TimeUnit.MILLISECONDS))

    private fun startEcgStreaming(deviceId: String, gen: Long, isRetry: Boolean) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) {
            Log.d(TAG, "Skipping startEcgStreaming for non-active device $deviceId (gen=$gen)")
            return
        }

        ecgRetryJob?.cancel()
        ecgRetryJob = null
        synchronized(streamLock) {
            try { ecgDisposable?.dispose() } catch (_: Exception) {}
            ecgDisposable = null
        }

        val now = System.currentTimeMillis()
        watchdogPolicy.onEcgStartAttempted(now, isRetry = isRetry)

        try {
            val preClean = if (isRetry) stopStaleEcgStreamCompletable(deviceId) else Completable.complete()
            val disposable = preClean
                .andThen(
                    api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
                        .subscribeOn(Schedulers.io())
                        .timeout(PMD_SETTINGS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                )
                .observeOn(Schedulers.computation())
                .flatMapPublisher { available ->
                    val chosen = selectEcgSetting(available)
                    Log.i(TAG, "Starting ECG stream on $deviceId (gen=$gen, retry=$isRetry) with settings: ${chosen.settings}")
                    BleDiagnosticsLog.append("PMD", "startEcgStreaming($deviceId, retry=$isRetry, ${chosen.settings})")
                    api.startEcgStreaming(deviceId, chosen)
                }
                .subscribe(
                    { polarEcgData -> handlePolarEcgData(polarEcgData, gen) },
                    { error ->
                        if (!sessionGuard.isConnectedTo(deviceId, gen)) return@subscribe
                        val stalePmd = isStalePmdStreamError(error)
                        val msg = "${error::class.java.simpleName}: ${error.localizedMessage}"
                        Log.w(TAG, "Polar ECG stream attempt error on $deviceId (stalePmd=$stalePmd): $msg")
                        BleDiagnosticsLog.append("PMD-ERR", "ECG start err (stale=$stalePmd): $msg")
                        startEcgWithDefaultSettings(deviceId, gen, stopStaleFirst = stalePmd)
                    }
                )

            synchronized(streamLock) {
                if (sessionGuard.isConnectedTo(deviceId, gen)) {
                    ecgDisposable = disposable
                } else {
                    disposable.dispose()
                }
            }
        } catch (e: Exception) {
            val stalePmd = isStalePmdStreamError(e)
            Log.w(TAG, "startEcgStreaming threw exception (stalePmd=$stalePmd), trying defaults: ${e.message}")
            startEcgWithDefaultSettings(deviceId, gen, stopStaleFirst = stalePmd)
        }
    }

    private fun startEcgWithDefaultSettings(deviceId: String, gen: Long, stopStaleFirst: Boolean) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        synchronized(streamLock) {
            try { ecgDisposable?.dispose() } catch (_: Exception) {}
            ecgDisposable = null
        }

        try {
            val defaultSetting = PolarSensorSetting(buildDefaultEcgSettingsMap())
            val preClean = if (stopStaleFirst) stopStaleEcgStreamCompletable(deviceId) else Completable.complete()
            val disposable = preClean
                .andThen(api.startEcgStreaming(deviceId, defaultSetting))
                .subscribeOn(Schedulers.io())
                .observeOn(Schedulers.computation())
                .subscribe(
                    { polarEcgData -> handlePolarEcgData(polarEcgData, gen) },
                    { error ->
                        if (!sessionGuard.isConnectedTo(deviceId, gen)) return@subscribe
                        val stalePmd = isStalePmdStreamError(error)
                        Log.w(
                            TAG,
                            "Default ECG stream start failed on $deviceId (stalePmd=$stalePmd): " +
                                "${error::class.java.simpleName}: ${error.localizedMessage}"
                        )
                        watchdogPolicy.onEcgStartFailed(System.currentTimeMillis())
                        scheduleEcgStartRetry(deviceId, gen)
                    }
                )
            synchronized(streamLock) {
                if (sessionGuard.isConnectedTo(deviceId, gen)) {
                    ecgDisposable = disposable
                } else {
                    disposable.dispose()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start ECG stream with default settings: ${e.message}")
            watchdogPolicy.onEcgStartFailed(System.currentTimeMillis())
            scheduleEcgStartRetry(deviceId, gen)
        }
    }

    private fun scheduleEcgStartRetry(deviceId: String, gen: Long) {
        if (!sessionGuard.isConnectedTo(deviceId, gen) || watchdogPolicy.firstSampleSeen) return
        if (ecgTransientRetryCount >= MAX_TRANSIENT_START_RETRIES) return
        ecgTransientRetryCount++
        val delayMs = watchdogPolicy.nextRetryDelayMs(ecgTransientRetryCount)
        ecgRetryJob?.cancel()
        ecgRetryJob = scope.launch {
            Log.i(TAG, "Scheduling ECG start retry #$ecgTransientRetryCount in ${delayMs}ms for $deviceId")
            delay(delayMs)
            if (isActive && sessionGuard.isConnectedTo(deviceId, gen) && !watchdogPolicy.firstSampleSeen) {
                startEcgStreaming(deviceId, gen, isRetry = true)
            }
        }
    }

    private fun selectEcgSetting(available: PolarSensorSetting): PolarSensorSetting {
        val map = mutableMapOf<PolarSensorSetting.SettingType, Int>()
        available.settings[PolarSensorSetting.SettingType.SAMPLE_RATE]?.let { rates ->
            val target = rates.firstOrNull { it == 130 } ?: rates.maxOrNull()
            if (target != null) map[PolarSensorSetting.SettingType.SAMPLE_RATE] = target
        }
        available.settings[PolarSensorSetting.SettingType.RESOLUTION]?.let { res ->
            val target = res.firstOrNull { it == 14 } ?: res.maxOrNull()
            if (target != null) map[PolarSensorSetting.SettingType.RESOLUTION] = target
        }
        available.settings[PolarSensorSetting.SettingType.CHANNELS]?.let { ch ->
            val target = ch.firstOrNull { it == 1 } ?: ch.minOrNull()
            if (target != null) map[PolarSensorSetting.SettingType.CHANNELS] = target
        }
        return if (map.isNotEmpty()) PolarSensorSetting(map) else PolarSensorSetting(buildDefaultEcgSettingsMap())
    }

    private fun scheduleAccStartAfterEcg(deviceId: String, gen: Long) {
        if (accStartJob?.isActive == true) return
        accStartJob = scope.launch {
            delay(300L)
            if (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                startAccStreaming(deviceId, gen)
            }
        }
    }

    /**
     * Starts real Polar H10 accelerometer streaming (defaulting to 50 Hz / 16-bit / +-8g
     * to minimize BLE contention alongside 130 Hz ECG).
     */
    fun startAccStreaming(deviceId: String) {
        startAccStreaming(deviceId, sessionGuard.currentGeneration)
    }

    private fun startAccStreaming(deviceId: String, gen: Long) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        synchronized(streamLock) {
            try { accDisposable?.dispose() } catch (_: Exception) {}
            accDisposable = null
        }

        try {
            val disposable = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
                .subscribeOn(Schedulers.io())
                .timeout(PMD_SETTINGS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .observeOn(Schedulers.computation())
                .flatMapPublisher { available ->
                    val chosen = selectConservativeAccSetting(available)
                    Log.i(TAG, "Starting ACC stream on $deviceId with settings: ${chosen.settings}")
                    api.startAccStreaming(deviceId, chosen)
                }
                .subscribe(
                    { accData -> handlePolarAccData(accData, gen) },
                    { error ->
                        Log.w(TAG, "Polar ACC streaming unavailable: ${error.localizedMessage}")
                    }
                )
            synchronized(streamLock) {
                if (sessionGuard.isConnectedTo(deviceId, gen)) {
                    accDisposable = disposable
                } else {
                    disposable.dispose()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "startAccStreaming skipped safely: ${e.message}")
        }
    }

    private fun selectConservativeAccSetting(available: PolarSensorSetting): PolarSensorSetting {
        val map = mutableMapOf<PolarSensorSetting.SettingType, Int>()
        available.settings[PolarSensorSetting.SettingType.SAMPLE_RATE]?.let { rates ->
            val target = rates.firstOrNull { it == 50 } ?: rates.firstOrNull { it == 25 } ?: rates.minOrNull()
            if (target != null) map[PolarSensorSetting.SettingType.SAMPLE_RATE] = target
        }
        available.settings[PolarSensorSetting.SettingType.RESOLUTION]?.let { res ->
            res.maxOrNull()?.let { map[PolarSensorSetting.SettingType.RESOLUTION] = it }
        }
        available.settings[PolarSensorSetting.SettingType.RANGE]?.let { ranges ->
            val target = ranges.firstOrNull { it == 8 } ?: ranges.maxOrNull()
            if (target != null) map[PolarSensorSetting.SettingType.RANGE] = target
        }
        available.settings[PolarSensorSetting.SettingType.CHANNELS]?.let { ch ->
            ch.maxOrNull()?.let { map[PolarSensorSetting.SettingType.CHANNELS] = it }
        }
        return if (map.isNotEmpty()) PolarSensorSetting(map) else available.maxSettings()
    }

    private fun handlePolarAccData(data: PolarAccelerometerData, gen: Long) {
        if (!sessionGuard.isGenerationCurrent(gen) || sessionGuard.userInitiatedDisconnect) return
        try {
            val samples = data.samples
            if (samples.isEmpty()) return
            val arrivalWallMs = System.currentTimeMillis()
            for (s in samples) {
                val ts = if (s.timeStamp != 0L) {
                    accClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                } else {
                    accClockAligner.toUnixMs(data.timeStamp, arrivalWallMs)
                }
                _liveAccFlow.tryEmit(AccSample(timestampMs = ts, xMg = s.x, yMg = s.y, zMg = s.z))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Safely skipped malformed ACC packet: ${e.message}")
        }
    }

    fun stopAccStreaming() {
        accStartJob?.cancel()
        accStartJob = null
        synchronized(streamLock) {
            try { accDisposable?.dispose() } catch (_: Exception) {}
            accDisposable = null
        }
    }

    private fun handlePolarEcgData(polarEcgData: PolarEcgData, gen: Long) {
        if (!sessionGuard.isGenerationCurrent(gen) || sessionGuard.userInitiatedDisconnect) return
        try {
            val samples = polarEcgData.samples
            if (samples.isEmpty()) return

            val arrivalWallMs = System.currentTimeMillis()
            watchdogPolicy.onEcgSampleReceived(arrivalWallMs)
            ecgTransientRetryCount = 0
            consecutiveSilentLinkRecycles = 0

            val count = samples.size
            val batch = ArrayList<EcgSample>(count)

            for (s in samples) {
                val uV = s.voltage.toFloat()
                if (!uV.isFinite()) continue
                val filteredMv = liveFilter.step(uV / 1000f)
                val sampleTimeMs = if (s.timeStamp != 0L) {
                    ecgClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                } else {
                    ecgClockAligner.toUnixMs(polarEcgData.timeStamp, arrivalWallMs)
                }
                batch.add(EcgSample(sampleTimeMs, uV, filteredMv))
            }

            if (batch.isEmpty()) return

            val cur = _connectionState.value
            if (cur is BleConnectionState.Connected && !cur.isStreaming) {
                BleDiagnosticsLog.append("PMD", "First live ECG frame received (${batch.size} samples)")
                _connectionState.value = cur.copy(isStreaming = true)
            }

            // Defer ACC and clock sync strictly until after real ECG data is flowing
            val activeId = sessionGuard.connectedDeviceId
            if (activeId != null) {
                if (watchdogPolicy.shouldStartAccNow()) {
                    watchdogPolicy.markAccStarted()
                    scheduleAccStartAfterEcg(activeId, gen)
                }
                if (watchdogPolicy.shouldSyncClockNow()) {
                    watchdogPolicy.markClockSynced()
                    scheduleDeviceClockSync(activeId, gen)
                }
            }

            for (sample in batch) {
                _liveSampleFlow.tryEmit(sample)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Safely skipped malformed ECG packet: ${e.message}")
        }
    }

    fun stopEcgStreaming() {
        ecgRetryJob?.cancel()
        ecgRetryJob = null
        synchronized(streamLock) {
            try { ecgDisposable?.dispose() } catch (_: Exception) {}
            ecgDisposable = null
        }
        val cur = _connectionState.value
        if (cur is BleConnectionState.Connected && cur.isStreaming) {
            _connectionState.value = cur.copy(isStreaming = false)
        }
    }

    fun cleanup() {
        sessionGuard.beginUserDisconnect()
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        disconnectInFlightJob?.cancel()
        disconnectInFlightJob = null
        disconnectCompletedDeferred?.cancel()
        disconnectCompletedDeferred = null
        cancelStreamAndAuxJobs()
        stopDiscoveryInternal(keepState = true)
        disposeStreamDisposables()
        try {
            api.cleanup()
            api.shutDown()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "PolarBleSdkWrapper"
        private const val DIRECT_CONNECT_TIMEOUT_MS = 10_000L
        private const val SCAN_WINDOW_MS = 10_000L
        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val SCAN_TO_CONNECT_SETTLE_MS = 250L
        private const val WATCHDOG_TICK_MS = 3_000L
        private const val MAX_TRANSIENT_START_RETRIES = 3
        private const val MAX_SILENT_LINK_RECYCLES = 2
        private const val PMD_SETTINGS_TIMEOUT_SECONDS = 8L
        private const val PMD_STOP_TIMEOUT_SECONDS = 5L
        private const val PMD_STOP_TO_START_SETTLE_MS = 350L
        private const val STOP_STREAM_BEFORE_DISCONNECT_MS = 700L
        private const val DISCONNECT_CONFIRM_TIMEOUT_MS = 1_800L
        private const val DISCONNECT_JOIN_TIMEOUT_MS = 2_800L

        internal fun isStalePmdStreamError(error: Throwable?): Boolean {
            var cursor = error
            var depth = 0
            while (cursor != null && depth < 6) {
                if (cursor is BleControlPointCommandError) {
                    val code = cursor.error
                    if (code == PmdControlPointResponse.PmdControlPointResponseCode.ERROR_ALREADY_IN_STATE ||
                        code == PmdControlPointResponse.PmdControlPointResponseCode.ERROR_INVALID_STATE
                    ) {
                        return true
                    }
                }
                val msg = cursor.message?.uppercase() ?: ""
                if (msg.contains("ALREADY_IN_STATE") ||
                    msg.contains("ALREADY IN STATE") ||
                    msg.contains("INVALID_STATE") ||
                    msg.contains("INVALID STATE")
                ) {
                    return true
                }
                cursor = cursor.cause
                depth++
            }
            return false
        }

        internal fun buildDefaultEcgSettingsMap(): Map<PolarSensorSetting.SettingType, Int> = mapOf(
            PolarSensorSetting.SettingType.SAMPLE_RATE to 130,
            PolarSensorSetting.SettingType.RESOLUTION to 14,
            PolarSensorSetting.SettingType.CHANNELS to 1
        )
    }
}
