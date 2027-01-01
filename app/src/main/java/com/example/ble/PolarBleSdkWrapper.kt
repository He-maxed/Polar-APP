package com.example.ble

import android.content.Context
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.AccSample
import com.example.model.EcgSample
import com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError
import com.polar.androidcommunications.api.ble.model.DisInfo
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdMeasurementType
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.PolarBleDisconnectInfo
import com.polar.sdk.api.PolarBleDisconnectReason
import com.polar.sdk.api.PolarBleRecoveryAction
import com.polar.sdk.api.model.EcgSample as PolarRawEcgSample
import com.polar.sdk.api.model.PolarAccelerometerData
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarEcgData
import com.polar.sdk.api.model.PolarHealthThermometerData
import com.polar.sdk.api.model.PolarHrData
import com.polar.sdk.api.model.PolarSensorSetting
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Official Polar BLE SDK 9.1.0 Wrapper (Coroutines + Flow) for Polar H10 heart rate & ECG sensors.
 *
 * Key design choices from v1.3–v1.6:
 * - SDK automatic reconnection owns brief RF drops; our recovery watchdog runs only after a closed session
 *   and respects a 2.5 s post-disconnect settle delay to prevent Android GATT status 257/133 loops.
 * - Generation-guarded callbacks via [ConnectionSessionGuard] ignore stale events after disconnect/relaunch.
 * - Selects one concrete ECG setting (130 Hz, 14-bit, 1 channel — no RANGE) and starts streams idempotently.
 * - On ERROR_ALREADY_IN_STATE / ERROR_INVALID_STATE, explicitly stops the stale ECG PMD stream, settles
 *   350 ms, and retries once within the same job.
 * - Clean PMD shutdown on disconnect: stops active ECG/ACC streams with a 300 ms settle before closing GATT.
 * - Typed [PolarBleDisconnectInfo] diagnostics + [BleDiagnosticsLog] ring buffer for real-device debugging.
 */
class PolarBleSdkWrapper(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        if (t is CancellationException) return@CoroutineExceptionHandler
        Log.w(TAG, "PolarBleSdkWrapper coroutine caught error safely: ${t.message}", t)
        BleDiagnosticsLog.append("SDK-ERR", "coroutine error: ${t.message}")
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)

    private val sessionGuard = ConnectionSessionGuard()
    private val watchdogPolicy = EcgStreamWatchdogPolicy()

    private var scanJob: Job? = null
    private var reconnectJob: Job? = null
    private var connectStartJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private var streamWatchdogJob: Job? = null
    private var ecgStreamJob: Job? = null
    private var accStreamJob: Job? = null
    private var clockSyncJob: Job? = null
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
    private var autoReconnectEnabled: Boolean = true
    @Volatile
    private var reconnectAttempt: Int = 0
    @Volatile
    private var ecgStartedForCurrentConnection: Boolean = false
    @Volatile
    private var accStartedForCurrentConnection: Boolean = false
    @Volatile
    private var streamRetryIssuedThisConnection: Boolean = false

    val isUserDisconnected: Boolean
        get() = sessionGuard.userInitiatedDisconnect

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
            api.setAutomaticReconnection(true)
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
                        autoReconnectEnabled &&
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

                    reconnectAttempt = 0
                    ecgStartedForCurrentConnection = false
                    accStartedForCurrentConnection = false
                    streamRetryIssuedThisConnection = false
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
                    handleDeviceDisconnected(polarDeviceInfo, disconnectInfo = null)
                }

                override fun deviceDisconnected(
                    polarDeviceInfo: PolarDeviceInfo,
                    disconnectInfo: PolarBleDisconnectInfo
                ) {
                    handleDeviceDisconnected(polarDeviceInfo, disconnectInfo = disconnectInfo)
                }

                override fun bleSdkFeatureReady(
                    identifier: String,
                    feature: PolarBleApi.PolarBleSdkFeature
                ) {
                    val gen = sessionGuard.currentGeneration
                    if (!sessionGuard.isConnectedTo(identifier, gen)) {
                        Log.d(TAG, "Ignoring bleSdkFeatureReady($feature) for non-active device $identifier")
                        return
                    }
                    val activeId = sessionGuard.connectedDeviceId ?: identifier
                    val now = System.currentTimeMillis()
                    Log.i(TAG, "SDK feature ready for $identifier (active=$activeId, gen=$gen): $feature")
                    BleDiagnosticsLog.append("SDK-CB", "bleSdkFeatureReady($identifier): $feature")
                    watchdogPolicy.onTelemetryReceived(now)

                    if (feature == PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING) {
                        watchdogPolicy.onEcgFeatureReady(now)
                        watchdogPolicy.onAccFeatureReady()
                        if (!ecgStartedForCurrentConnection && !watchdogPolicy.firstSampleSeen) {
                            startEcgStreaming(activeId, gen, isRetry = false)
                        }
                    }
                }

                override fun hrNotificationReceived(
                    identifier: String,
                    data: PolarHrData.PolarHrSample
                ) {
                    if (!sessionGuard.matchesActiveDevice(identifier)) return
                    if (_currentHeartRate.value == 0 && data.hr > 0) {
                        BleDiagnosticsLog.append(
                            "SDK-CB",
                            "First HR=${data.hr} contact=${if (data.contactStatusSupported) data.contactStatus else "n/a"}"
                        )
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

                override fun disInformationReceived(identifier: String, disInfo: DisInfo) {
                    if (!sessionGuard.matchesActiveDevice(identifier)) return
                    BleDiagnosticsLog.append("SDK-CB", "disInfo($identifier): ${disInfo.key}=${disInfo.value}")
                }

                override fun htsNotificationReceived(identifier: String, data: PolarHealthThermometerData) {
                    // Unused on Polar H10
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Polar API initialization warning: ${e.message}", e)
            BleDiagnosticsLog.append("SDK-ERR", "init failed: ${e.message}")
        }
    }

    private fun handleDeviceDisconnected(
        polarDeviceInfo: PolarDeviceInfo,
        disconnectInfo: PolarBleDisconnectInfo?
    ) {
        val deviceId = polarDeviceInfo.deviceId
        val address = polarDeviceInfo.address
        disconnectCompletedDeferred?.complete(Unit)

        val infoSummary = if (disconnectInfo != null) {
            "reason=${disconnectInfo.reason} action=${disconnectInfo.recoveryAction} " +
                "gattStatus=${disconnectInfo.gattStatus} cmd=${disconnectInfo.deviceCommand}"
        } else {
            "info=null"
        }

        val decision = sessionGuard.onDeviceDisconnected(deviceId, address = address)
        Log.i(
            TAG,
            "deviceDisconnected($deviceId / $address): $infoSummary " +
                "ignore=${decision.shouldIgnore} reconnect=${decision.shouldReconnect} " +
                "userInit=${sessionGuard.userInitiatedDisconnect}"
        )
        BleDiagnosticsLog.append(
            "SDK-CB",
            "deviceDisconnected($deviceId/$address) $infoSummary ignore=${decision.shouldIgnore} reconnect=${decision.shouldReconnect}"
        )
        if (decision.shouldIgnore) return

        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        cancelStreamAndAuxJobs()
        ecgStartedForCurrentConnection = false
        accStartedForCurrentConnection = false
        streamRetryIssuedThisConnection = false
        clearTelemetryState()

        val needsRepairing = disconnectInfo != null && (
            disconnectInfo.reason == PolarBleDisconnectReason.PAIRING_INFORMATION_REMOVED ||
                disconnectInfo.recoveryAction == PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN
            )
        if (needsRepairing && !sessionGuard.userInitiatedDisconnect) {
            _connectionState.value = BleConnectionState.Error(
                "Polar H10 pairing was removed. Forget the H10 in Android Bluetooth settings, wear the strap, and connect again."
            )
            return
        }

        if (decision.shouldReconnect && autoReconnectEnabled) {
            if (lastDesiredDeviceId == null && deviceId.isNotBlank()) {
                lastDesiredDeviceId = deviceId
            }
            _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
            startAutoReconnectWatchdog()
        } else {
            _connectionState.value = BleConnectionState.Disconnected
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
        ecgStreamJob?.cancel()
        ecgStreamJob = null
        accStreamJob?.cancel()
        accStreamJob = null
        clockSyncJob?.cancel()
        clockSyncJob = null
    }

    private fun safelyDisconnectSdkDevice(deviceId: String) {
        try {
            api.disconnectFromDevice(deviceId)
        } catch (e: Exception) {
            Log.w(TAG, "disconnectFromDevice($deviceId) warning: ${e.message}")
            BleDiagnosticsLog.append("SDK-ERR", "disconnectFromDevice($deviceId): ${e.message}")
        }
    }

    private suspend fun awaitPendingDisconnect() {
        val job = disconnectInFlightJob ?: return
        if (job.isActive) {
            Log.d(TAG, "Waiting for in-flight disconnect teardown before starting BLE scan/connect")
            withTimeoutOrNull(DISCONNECT_JOIN_TIMEOUT_MS) {
                job.join()
            }
        }
    }

    private suspend fun stopStreamsAndDisconnectCleanly(deviceId: String, allowReconnectAfter: Boolean) {
        val hadActiveStreams = ecgStartedForCurrentConnection || accStartedForCurrentConnection ||
            ecgStreamJob?.isActive == true || accStreamJob?.isActive == true
        if (hadActiveStreams && !allowReconnectAfter) {
            // v1.6: explicitly stop ECG & ACC PMD measurements before closing GATT so the H10
            // releases its streaming state cleanly and avoids GATT 257 / ALREADY_IN_STATE next connect.
            try {
                api.stopStreaming(deviceId, PmdMeasurementType.ECG)
            } catch (e: Exception) {
                Log.d(TAG, "stopStreaming(ECG) ignored on disconnect: ${e.message}")
            }
            try {
                api.stopStreaming(deviceId, PmdMeasurementType.ACC)
            } catch (e: Exception) {
                Log.d(TAG, "stopStreaming(ACC) ignored on disconnect: ${e.message}")
            }
            delay(PMD_DISCONNECT_SETTLE_MS)
        }

        cancelStreamAndAuxJobs()
        ecgStartedForCurrentConnection = false
        accStartedForCurrentConnection = false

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

        try {
            api.cleanup()
        } catch (_: Exception) {
        }
    }

    /**
     * Enables or disables SDK automatic reconnection without setting user-initiated disconnect.
     * Used by [PolarH10BleService] when handing ownership to the native fallback driver.
     */
    fun setAutoReconnectEnabled(enabled: Boolean) {
        autoReconnectEnabled = enabled
        try {
            api.setAutomaticReconnection(enabled)
        } catch (e: Exception) {
            Log.w(TAG, "setAutomaticReconnection($enabled) warning: ${e.message}")
        }
        if (!enabled) {
            stopDiscovery()
        }
    }

    /**
     * Single-flight recovery watchdog invoked after a session fully closes or discovery fails.
     * Respects [ConnectionSessionGuard.DEFAULT_RECONNECT_SETTLE_MS] (2.5 s) before connecting.
     */
    private fun startAutoReconnectWatchdog() {
        if (sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            awaitPendingDisconnect()
            while (isActive &&
                !sessionGuard.userInitiatedDisconnect &&
                autoReconnectEnabled &&
                sessionGuard.connectedDeviceId == null
            ) {
                reconnectAttempt++
                val targetId = lastDesiredDeviceId

                val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
                if (settleMs > 0L) {
                    BleDiagnosticsLog.append("SDK", "Settling ${settleMs}ms before reconnect #$reconnectAttempt")
                    delay(settleMs)
                }
                if (!isActive || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled || sessionGuard.connectedDeviceId != null) break

                // Phase 1: One direct connect attempt for brief RF drops
                if (targetId != null && reconnectAttempt == 1) {
                    val connectGen = sessionGuard.beginConnect(targetId)
                    try {
                        Log.i(TAG, "Direct reconnect to $targetId (attempt #$reconnectAttempt, gen=$connectGen)")
                        BleDiagnosticsLog.append("SDK", "Direct reconnect -> $targetId (attempt #$reconnectAttempt)")
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
                        api.connectToDevice(targetId)
                    } catch (se: SecurityException) {
                        _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to reconnect Polar H10.")
                        return@launch
                    } catch (e: Exception) {
                        Log.w(TAG, "Direct reconnect failed safely: ${e.message}")
                        BleDiagnosticsLog.append("SDK-ERR", "Direct reconnect error: ${e.message}")
                    }

                    var waitedDirect = 0L
                    while (waitedDirect < DIRECT_CONNECT_TIMEOUT_MS &&
                        isActive &&
                        !sessionGuard.userInitiatedDisconnect &&
                        autoReconnectEnabled &&
                        sessionGuard.connectedDeviceId == null &&
                        sessionGuard.isGenerationCurrent(connectGen)
                    ) {
                        delay(400L)
                        waitedDirect += 400L
                    }

                    if (sessionGuard.connectedDeviceId != null || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled) break

                    if (sessionGuard.isGenerationCurrent(connectGen) && sessionGuard.connectedDeviceId == null) {
                        sessionGuard.clearPendingWithoutDisconnect()
                        stopStreamsAndDisconnectCleanly(targetId, allowReconnectAfter = true)
                        delay(350L)
                    }
                    if (!isActive || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled || sessionGuard.connectedDeviceId != null) break
                }

                // Prune closed sessions before active BLE scan
                try {
                    api.cleanup()
                } catch (_: Exception) {
                }

                // Phase 2: Active BLE scan using SDK 9 Flow
                val scanGen = sessionGuard.beginScan()
                Log.i(TAG, "Starting BLE rescan cycle #$reconnectAttempt (gen=$scanGen)")
                BleDiagnosticsLog.append("SDK", "Rescan cycle #$reconnectAttempt (target=$targetId)")
                _connectionState.value = BleConnectionState.Scanning

                val matched = AtomicBoolean(false)
                var foundDevice: PolarDeviceInfo? = null
                stopDiscoveryInternal(keepState = true)

                val innerScanJob = scope.launch {
                    try {
                        api.searchForDevice()
                            .catch { error ->
                                if (error is CancellationException) throw error
                                Log.w(TAG, "Auto-rescan cycle error: ${error.localizedMessage}")
                                BleDiagnosticsLog.append("SDK-ERR", "Rescan error: ${error.localizedMessage}")
                            }
                            .collect { deviceInfo ->
                                if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled) return@collect
                                val matchesTarget = targetId != null && deviceInfo.deviceId.equals(targetId, ignoreCase = true)
                                val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                    deviceInfo.name.contains("H10", ignoreCase = true)
                                if ((matchesTarget || isPolar) && matched.compareAndSet(false, true)) {
                                    foundDevice = deviceInfo
                                    Log.i(TAG, "H10 found during rescan: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                    BleDiagnosticsLog.append("SDK", "Rescan matched ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                }
                            }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (se: SecurityException) {
                        _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
                    } catch (e: Exception) {
                        Log.w(TAG, "Auto-rescan failed to start: ${e.message}")
                    }
                }
                scanJob = innerScanJob

                var waitedScan = 0L
                while (waitedScan < SCAN_WINDOW_MS &&
                    isActive &&
                    !sessionGuard.userInitiatedDisconnect &&
                    autoReconnectEnabled &&
                    sessionGuard.connectedDeviceId == null &&
                    !matched.get()
                ) {
                    delay(300L)
                    waitedScan += 300L
                }

                innerScanJob.cancel()
                if (scanJob === innerScanJob) scanJob = null

                if (!isActive || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled || sessionGuard.connectedDeviceId != null) break

                val dev = foundDevice
                if (dev != null) {
                    delay(SCAN_TO_CONNECT_SETTLE_MS)
                    if (!isActive || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled || sessionGuard.connectedDeviceId != null) break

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
                        BleDiagnosticsLog.append("SDK-ERR", "Connect after rescan failed: ${e.message}")
                        sessionGuard.clearPendingWithoutDisconnect()
                    }

                    var waitedConn = 0L
                    while (waitedConn < DIRECT_CONNECT_TIMEOUT_MS &&
                        isActive &&
                        !sessionGuard.userInitiatedDisconnect &&
                        autoReconnectEnabled &&
                        sessionGuard.connectedDeviceId == null &&
                        sessionGuard.isGenerationCurrent(connectGen)
                    ) {
                        delay(400L)
                        waitedConn += 400L
                    }

                    if (sessionGuard.connectedDeviceId != null || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled) break

                    if (sessionGuard.isGenerationCurrent(connectGen) && sessionGuard.connectedDeviceId == null) {
                        sessionGuard.clearPendingWithoutDisconnect()
                        stopStreamsAndDisconnectCleanly(dev.deviceId, allowReconnectAfter = true)
                        delay(350L)
                    }
                }

                if (!isActive || sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled || sessionGuard.connectedDeviceId != null) break

                if (reconnectAttempt >= 2) {
                    try {
                        api.cleanup()
                    } catch (_: Exception) {
                    }
                    _connectionState.value = BleConnectionState.Disconnected
                    val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                    if (handedOff) {
                        Log.i(TAG, "Handed discovery exclusively to native BLE fallback driver")
                        BleDiagnosticsLog.append("SDK", "Handed off to native BLE fallback after $reconnectAttempt attempts")
                        return@launch
                    }
                }

                delay((2_000L * reconnectAttempt.coerceAtMost(3)).coerceAtMost(6_000L))
            }
        }
    }

    /**
     * Gentle stream monitor (v1.3): never forcibly disconnects BLE when a stream stalls.
     * Instead it retries ECG stream start once and surfaces an actionable diagnostic message.
     */
    private fun startStreamWatchdog(deviceId: String, gen: Long) {
        streamWatchdogJob?.cancel()
        streamWatchdogJob = scope.launch {
            while (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                delay(WATCHDOG_TICK_MS)
                if (!sessionGuard.isConnectedTo(deviceId, gen)) break

                val now = System.currentTimeMillis()
                if (!watchdogPolicy.ecgFeatureReady && !watchdogPolicy.firstSampleSeen) {
                    val ready = try {
                        api.isFeatureReady(deviceId, PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING)
                    } catch (_: Exception) {
                        false
                    }
                    if (ready) {
                        Log.i(TAG, "Online streaming feature ready via readiness probe on $deviceId")
                        BleDiagnosticsLog.append("WATCHDOG", "Online streaming ready via probe on $deviceId")
                        watchdogPolicy.onEcgFeatureReady(now)
                        watchdogPolicy.onAccFeatureReady()
                        if (!ecgStartedForCurrentConnection) {
                            startEcgStreaming(deviceId, gen, isRetry = false)
                        }
                        continue
                    }
                }

                val action = watchdogPolicy.evaluate(now)
                if (action == EcgWatchdogAction.RETRY_ECG_STREAM ||
                    (action == EcgWatchdogAction.RECONNECT_LINK && !streamRetryIssuedThisConnection)
                ) {
                    if (!streamRetryIssuedThisConnection) {
                        streamRetryIssuedThisConnection = true
                        Log.w(TAG, "ECG stream silent on $deviceId (gen=$gen); retrying once without disconnecting BLE")
                        BleDiagnosticsLog.append("WATCHDOG", "Single ECG stream retry on $deviceId (no disconnect)")
                        startEcgStreaming(deviceId, gen, isRetry = true)
                    }
                } else if (action == EcgWatchdogAction.RECONNECT_LINK && !watchdogPolicy.firstSampleSeen) {
                    BleDiagnosticsLog.append(
                        "WATCHDOG",
                        "ECG stream still silent on $deviceId (telemetry=${watchdogPolicy.anyTelemetrySeen}, ecgReady=${watchdogPolicy.ecgFeatureReady})"
                    )
                    // Surface status cleanly without killing the BLE link in a loop
                    break
                }
            }
        }
    }

    /**
     * Discovers nearby Polar devices using Polar BLE SDK 9.1.0 Flow API.
     */
    fun startDiscovery(autoRetryOnTimeout: Boolean = true) {
        autoReconnectEnabled = true
        try {
            api.setAutomaticReconnection(true)
        } catch (_: Exception) {
        }
        val scanGen = sessionGuard.beginScan()
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectStartJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        cancelStreamAndAuxJobs()
        stopDiscoveryInternal(keepState = true)
        _connectionState.value = BleConnectionState.Scanning
        BleDiagnosticsLog.append("SDK", "startDiscovery(lastDesired=$lastDesiredDeviceId, gen=$scanGen, autoRetry=$autoRetryOnTimeout)")

        val found = ArrayList<PolarDeviceInfo>()
        val matched = AtomicBoolean(false)

        scanJob = scope.launch {
            awaitPendingDisconnect()
            val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
            if (settleMs > 0L) {
                BleDiagnosticsLog.append("SDK", "Settling ${settleMs}ms before scan")
                delay(settleMs)
            }
            if (!isActive || !sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@launch

            val collectJob = launch {
                try {
                    api.searchForDevice()
                        .catch { error ->
                            if (error is CancellationException) throw error
                            if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@catch
                            Log.e(TAG, "Polar BLE scan failed: ${error.localizedMessage}", error)
                            BleDiagnosticsLog.append("SDK-ERR", "Scan failed: ${error.localizedMessage}")
                            _connectionState.value = BleConnectionState.Disconnected
                            val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                            if (!handedOff) {
                                _connectionState.value = BleConnectionState.Error(
                                    "Scan failed: ${error.localizedMessage ?: "Check Bluetooth"}"
                                )
                                if (autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect && autoReconnectEnabled) {
                                    startAutoReconnectWatchdog()
                                }
                            }
                        }
                        .collect { deviceInfo ->
                            if (!sessionGuard.isGenerationCurrent(scanGen) || sessionGuard.userInitiatedDisconnect) return@collect
                            if (!found.any { it.deviceId == deviceInfo.deviceId }) {
                                found.add(deviceInfo)
                                _discoveredDevices.value = ArrayList(found)
                                val matchesLast = lastDesiredDeviceId != null &&
                                    deviceInfo.deviceId.equals(lastDesiredDeviceId, ignoreCase = true)
                                val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                    deviceInfo.name.contains("H10", ignoreCase = true)
                                if ((matchesLast || isPolar) && matched.compareAndSet(false, true)) {
                                    Log.i(TAG, "Matched Polar H10: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                    BleDiagnosticsLog.append("SDK", "Matched ${deviceInfo.name} [${deviceInfo.deviceId}/${deviceInfo.address}]")
                                    connectAfterStoppingScan(
                                        deviceInfo.deviceId,
                                        deviceInfo.name.ifEmpty { "Polar H10" }
                                    )
                                }
                            }
                        }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    Log.e(TAG, "Missing Bluetooth permission for scan: ${se.message}")
                    BleDiagnosticsLog.append("SDK-ERR", "Missing BT permission for scan")
                    _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
                } catch (e: Exception) {
                    Log.e(TAG, "Exception starting Polar discovery: ${e.message}", e)
                    BleDiagnosticsLog.append("SDK-ERR", "Exception starting scan: ${e.message}")
                    _connectionState.value = BleConnectionState.Disconnected
                    val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                    if (!handedOff) {
                        _connectionState.value = BleConnectionState.Error("BLE error: ${e.localizedMessage ?: "Unable to scan"}")
                    }
                }
            }

            delay(SCAN_TIMEOUT_MS)
            collectJob.cancel()
            if (isActive &&
                sessionGuard.isGenerationCurrent(scanGen) &&
                !sessionGuard.userInitiatedDisconnect &&
                sessionGuard.connectedDeviceId == null &&
                !matched.get()
            ) {
                BleDiagnosticsLog.append("SDK", "Scan timed out after ${SCAN_TIMEOUT_MS}ms with no H10")
                _connectionState.value = BleConnectionState.Disconnected
                val handedOff = onSdkDiscoveryFallbackNeeded?.invoke() == true
                if (!handedOff && autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect && autoReconnectEnabled) {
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
            BleDiagnosticsLog.append("SDK", "api.connectToDevice($deviceId)")
            api.connectToDevice(deviceId)
        } catch (se: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission for connect: ${se.message}")
            _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
            return
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect to Polar device $deviceId", e)
            BleDiagnosticsLog.append("SDK-ERR", "connectToDevice($deviceId): ${e.message}")
            sessionGuard.clearPendingWithoutDisconnect()
            _connectionState.value = BleConnectionState.Connecting("$deviceName (Retrying)")
            if (autoReconnectEnabled) {
                startAutoReconnectWatchdog()
            }
            return
        }

        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(DIRECT_CONNECT_TIMEOUT_MS)
            if (isActive &&
                sessionGuard.isGenerationCurrent(connectGen) &&
                !sessionGuard.userInitiatedDisconnect &&
                sessionGuard.connectedDeviceId == null
            ) {
                Log.w(TAG, "Connect attempt to $deviceId timed out; resetting and retrying")
                BleDiagnosticsLog.append("SDK", "connectToDevice($deviceId) timed out after ${DIRECT_CONNECT_TIMEOUT_MS}ms")
                sessionGuard.clearPendingWithoutDisconnect()
                val prevTeardown = disconnectInFlightJob
                disconnectInFlightJob = scope.launch {
                    prevTeardown?.join()
                    stopStreamsAndDisconnectCleanly(deviceId, allowReconnectAfter = true)
                }
                delay(350L)
                if (isActive && !sessionGuard.userInitiatedDisconnect && autoReconnectEnabled && sessionGuard.connectedDeviceId == null) {
                    startAutoReconnectWatchdog()
                }
            }
        }
    }

    private fun stopDiscoveryInternal(keepState: Boolean) {
        scanJob?.cancel()
        scanJob = null
        if (!keepState && _connectionState.value is BleConnectionState.Scanning) {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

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

    fun cancelForExternalDriver() {
        autoReconnectEnabled = false
        try {
            api.setAutomaticReconnection(false)
        } catch (_: Exception) {
        }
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
        autoReconnectEnabled = true
        try {
            api.setAutomaticReconnection(true)
        } catch (_: Exception) {
        }
        stopDiscoveryInternal(keepState = true)
        reconnectJob?.cancel()
        reconnectJob = null
        connectStartJob?.cancel()
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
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
                cancelStreamAndAuxJobs()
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
            delay(1_500L)
            if (!isActive || !sessionGuard.isConnectedTo(deviceId, gen)) return@launch
            try {
                api.setLocalTime(deviceId, LocalDateTime.now())
                Log.i(TAG, "Synchronized Polar H10 hardware clock for $deviceId")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "setLocalTime unavailable on $deviceId (will anchor clock offset): ${e.localizedMessage}")
            }
        }
    }

    /**
     * Requests Polar H10 ECG stream settings and starts 130 Hz microvolt stream using SDK 9.1.0 Flow APIs.
     */
    fun startEcgStreaming(deviceId: String) {
        startEcgStreaming(deviceId, sessionGuard.currentGeneration, isRetry = false)
    }

    private fun startEcgStreaming(deviceId: String, gen: Long, isRetry: Boolean) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) {
            Log.d(TAG, "Skipping startEcgStreaming for non-active device $deviceId (gen=$gen)")
            return
        }
        ecgStartedForCurrentConnection = true
        ecgStreamJob?.cancel()
        watchdogPolicy.onEcgStartAttempted(System.currentTimeMillis(), isRetry = isRetry)

        ecgStreamJob = scope.launch {
            try {
                if (isRetry) {
                    cleanStaleEcgStream(deviceId)
                }
                val chosen = resolveEcgSetting(deviceId)
                Log.i(TAG, "Starting ECG stream on $deviceId (gen=$gen, retry=$isRetry) with settings: ${chosen.settings}")
                BleDiagnosticsLog.append("PMD", "startEcgStreaming($deviceId, retry=$isRetry, ${chosen.settings})")

                try {
                    collectEcgFlow(deviceId, chosen, gen)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    if (!sessionGuard.isConnectedTo(deviceId, gen)) return@launch
                    val stalePmd = isStalePmdStreamError(err)
                    Log.w(
                        TAG,
                        "ECG stream error on $deviceId (stalePmd=$stalePmd): ${err::class.java.simpleName}: ${err.localizedMessage}"
                    )
                    BleDiagnosticsLog.append("PMD-ERR", "ECG err (stale=$stalePmd): ${err::class.java.simpleName}: ${err.localizedMessage}")
                    if (stalePmd && !streamRetryIssuedThisConnection) {
                        // v1.5: explicitly stop stale ECG measurement, settle 350 ms, and retry once in the same job
                        streamRetryIssuedThisConnection = true
                        cleanStaleEcgStream(deviceId)
                        if (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                            BleDiagnosticsLog.append("PMD", "Retrying ECG stream after stale cleanup on $deviceId")
                            collectEcgFlow(deviceId, PolarSensorSetting(buildDefaultEcgSettingsMap()), gen)
                        }
                    } else {
                        watchdogPolicy.onEcgStartFailed(System.currentTimeMillis())
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!sessionGuard.isConnectedTo(deviceId, gen)) return@launch
                Log.w(TAG, "ECG stream setup failed on $deviceId: ${e.message}")
                BleDiagnosticsLog.append("PMD-ERR", "ECG setup failed: ${e.message}")
                watchdogPolicy.onEcgStartFailed(System.currentTimeMillis())
            }
        }
    }

    private suspend fun cleanStaleEcgStream(deviceId: String) {
        try {
            Log.i(TAG, "Sending PMD STOP_MEASUREMENT(ECG) to clear stale stream on $deviceId")
            BleDiagnosticsLog.append("PMD", "stopStreaming(ECG) to clear stale state on $deviceId")
            api.stopStreaming(deviceId, PmdMeasurementType.ECG)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.d(TAG, "PMD stop ECG ignored safely on $deviceId: ${e.localizedMessage}")
        }
        delay(PMD_STOP_TO_START_SETTLE_MS)
    }

    private suspend fun resolveEcgSetting(deviceId: String): PolarSensorSetting {
        val available = withTimeoutOrNull(PMD_SETTINGS_TIMEOUT_MS) {
            try {
                api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "requestStreamSettings(ECG) failed on $deviceId, using defaults: ${e.message}")
                null
            }
        }
        return if (available != null) {
            selectEcgSetting(available)
        } else {
            PolarSensorSetting(buildDefaultEcgSettingsMap())
        }
    }

    private suspend fun collectEcgFlow(deviceId: String, setting: PolarSensorSetting, gen: Long) {
        api.startEcgStreaming(deviceId, setting).collect { polarEcgData ->
            handlePolarEcgData(polarEcgData, gen)
        }
    }

    private fun scheduleAccStartAfterEcg(deviceId: String, gen: Long) {
        if (accStartedForCurrentConnection || accStreamJob?.isActive == true) return
        accStartedForCurrentConnection = true
        accStreamJob = scope.launch {
            delay(300L)
            if (!isActive || !sessionGuard.isConnectedTo(deviceId, gen)) return@launch
            try {
                val available = withTimeoutOrNull(PMD_SETTINGS_TIMEOUT_MS) {
                    api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
                }
                if (available == null || !isActive || !sessionGuard.isConnectedTo(deviceId, gen)) return@launch
                val chosen = selectConservativeAccSetting(available)
                Log.i(TAG, "Starting ACC stream on $deviceId with settings: ${chosen.settings}")
                BleDiagnosticsLog.append("PMD", "startAccStreaming($deviceId, ${chosen.settings})")
                api.startAccStreaming(deviceId, chosen).collect { accData ->
                    handlePolarAccData(accData, gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Polar ACC streaming unavailable: ${e.localizedMessage}")
            }
        }
    }

    fun startAccStreaming(deviceId: String) {
        scheduleAccStartAfterEcg(deviceId, sessionGuard.currentGeneration)
    }

    fun stopAccStreaming() {
        accStartedForCurrentConnection = false
        accStreamJob?.cancel()
        accStreamJob = null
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
                val ts = accClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                _liveAccFlow.tryEmit(AccSample(timestampMs = ts, xMg = s.x, yMg = s.y, zMg = s.z))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Safely skipped malformed ACC packet: ${e.message}")
        }
    }

    private fun handlePolarEcgData(polarEcgData: PolarEcgData, gen: Long) {
        if (!sessionGuard.isGenerationCurrent(gen) || sessionGuard.userInitiatedDisconnect) return
        try {
            val samples = polarEcgData.samples
            if (samples.isEmpty()) return

            val arrivalWallMs = System.currentTimeMillis()
            watchdogPolicy.onEcgSampleReceived(arrivalWallMs)

            val batch = ArrayList<EcgSample>(samples.size)
            for (s in samples) {
                if (s is PolarRawEcgSample) {
                    val uV = s.voltage.toFloat()
                    if (!uV.isFinite()) continue
                    val filteredMv = liveFilter.step(uV / 1000f)
                    val sampleTimeMs = ecgClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                    batch.add(EcgSample(sampleTimeMs, uV, filteredMv))
                }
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
        ecgStartedForCurrentConnection = false
        ecgStreamJob?.cancel()
        ecgStreamJob = null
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
        private const val PMD_SETTINGS_TIMEOUT_MS = 8_000L
        private const val PMD_STOP_TO_START_SETTLE_MS = 350L
        private const val PMD_DISCONNECT_SETTLE_MS = 300L
        private const val DISCONNECT_CONFIRM_TIMEOUT_MS = 1_800L
        private const val DISCONNECT_JOIN_TIMEOUT_MS = 2_800L

        internal fun selectEcgSetting(available: PolarSensorSetting): PolarSensorSetting {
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
            // Polar H10 ECG does not use RANGE; omit it intentionally.
            return if (map.isNotEmpty()) PolarSensorSetting(map) else PolarSensorSetting(buildDefaultEcgSettingsMap())
        }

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
