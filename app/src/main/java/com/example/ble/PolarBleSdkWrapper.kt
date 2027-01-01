package com.example.ble

import android.content.Context
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.AccSample
import com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdMeasurementType
import com.example.model.EcgSample
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.PolarBleDisconnectInfo
import com.polar.sdk.api.PolarBleRecoveryAction
import com.polar.sdk.api.model.PolarAccelerometerData
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarEcgData
import com.polar.sdk.api.model.PolarHrData
import com.polar.sdk.api.model.PolarSensorSetting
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
import java.util.Locale

/**
 * Official Polar BLE SDK Wrapper for Polar H10 heart rate & ECG sensors.
 *
 * Uses Polar BLE SDK 9.x coroutine/Flow APIs with strict single-owner connection control:
 * - ConnectionSessionGuard rejects stale BLE callbacks from superseded sessions/generations
 *   so a late disconnect can never wipe a newer live connection or trigger a reconnect loop.
 * - The SDK's own automatic reconnection owns brief RF drops (parks session until the H10
 *   advertises again). Our watchdog runs only after a closed session or failed discovery.
 * - ECG is started strictly before ACC (H10 PMD allows one streaming master at a time),
 *   using one concrete selected setting from requestStreamSettings().
 * - The stream watchdog never severs a healthy BLE link; it retries ECG with backoff and
 *   surfaces an actionable diagnostic when pairing/2-device BLE is at fault.
 */
class PolarBleSdkWrapper(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "PolarBleSdkWrapper coroutine caught error safely: ${t.message}", t)
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)

    private val sessionGuard = ConnectionSessionGuard()
    private val watchdogPolicy = EcgStreamWatchdogPolicy()

    private var scanJob: Job? = null
    private var ecgJob: Job? = null
    private var accJob: Job? = null
    private var accStartJob: Job? = null
    private var reconnectJob: Job? = null
    private var scanTimeoutJob: Job? = null
    private var streamWatchdogJob: Job? = null
    private var disconnectJob: Job? = null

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
    private var lastEcgSampleWallMs: Long = 0L
    @Volatile
    private var connectedWallMs: Long = 0L
    @Volatile
    private var sdkConnectingWallMs: Long = 0L
    @Volatile
    private var autoReconnectEnabled: Boolean = true
    @Volatile
    private var streamingStartedForDevice: String? = null
    @Volatile
    private var accStartedForDevice: String? = null
    @Volatile
    private var lastNativeFallbackWallMs: Long = 0L
    @Volatile
    private var lastStalePmdCleanupWallMs: Long = 0L
    private var reconnectAttempt: Int = 0

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE)
    }

    /** True after an explicit user Disconnect or service cleanup. */
    val isUserDisconnected: Boolean
        get() = sessionGuard.userInitiatedDisconnect

    var onSdkDiscoveryFallbackNeeded: (() -> Unit)? = null

    /** Suspends SDK auto-reconnect while the native fallback driver owns the connection. */
    fun setAutoReconnectEnabled(enabled: Boolean) {
        autoReconnectEnabled = enabled
        try {
            api.setAutomaticReconnection(enabled)
        } catch (e: Exception) {
            Log.w(TAG, "setAutomaticReconnection($enabled) skipped safely: ${e.message}")
        }
        if (!enabled) {
            reconnectJob?.cancel()
            scanTimeoutJob?.cancel()
            streamWatchdogJob?.cancel()
            stopDiscoveryInternal(keepReconnect = false)
        }
    }

    val api: PolarBleApi by lazy {
        PolarBleApiDefaultImpl.defaultImplementation(
            context.applicationContext,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
                PolarBleApi.PolarBleSdkFeature.FEATURE_HR,
                PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO,
                PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO
            )
        )
    }

    init {
        lastDesiredDeviceId = prefs.getString("last_polar_device_id", null)
        connectedDeviceName = prefs.getString("last_polar_device_name", "Polar H10") ?: "Polar H10"

        try {
            // Matches the official Polar sample: allow discovery of all advertising Polar sensors.
            api.setPolarFilter(false)
            // SDK own automatic reconnection owns brief RF drops; our guard-gated watchdog
            // handles closed sessions only, so the two never issue concurrent connect calls.
            api.setAutomaticReconnection(true)
            api.setApiLogger { message -> Log.d("PolarSdkLogger", message) }

            api.setApiCallback(object : PolarBleApiCallback() {
                override fun blePowerStateChanged(powered: Boolean) {
                    Log.d(TAG, "Bluetooth power state changed: powered=$powered")
                    if (!powered) {
                        stopDiscoveryInternal(keepReconnect = true)
                        _connectionState.value = BleConnectionState.Error("Bluetooth is disabled. Turn on Bluetooth to stream Live ECG.")
                    } else if (!sessionGuard.userInitiatedDisconnect && autoReconnectEnabled && lastDesiredDeviceId != null) {
                        startAutoReconnectWatchdog()
                    }
                }

                override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                    if (sessionGuard.userInitiatedDisconnect) return
                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10 (${polarDeviceInfo.deviceId})" }
                    Log.i(TAG, "Connecting to Polar device: $name [${polarDeviceInfo.deviceId}]")
                    sdkConnectingWallMs = System.currentTimeMillis()
                    connectedDeviceName = name
                    rememberDesiredDevice(polarDeviceInfo.deviceId, name)
                    _connectionState.value = BleConnectionState.Connecting(name)
                }

                override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                    val deviceId = polarDeviceInfo.deviceId
                    val gen = sessionGuard.onDeviceConnected(deviceId)
                    if (gen < 0L) {
                        Log.i(TAG, "Ignoring late deviceConnected for $deviceId after user disconnect")
                        try {
                            api.disconnectFromDevice(deviceId)
                        } catch (_: Exception) {
                        }
                        return
                    }

                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10" }
                    Log.i(TAG, "Connected to Polar device: $name [$deviceId] (gen=$gen)")
                    reconnectJob?.cancel()
                    scanTimeoutJob?.cancel()
                    stopDiscoveryInternal(keepReconnect = false)
                    reconnectAttempt = 0
                    sdkConnectingWallMs = 0L
                    connectedDeviceName = name
                    connectedWallMs = System.currentTimeMillis()
                    lastEcgSampleWallMs = 0L
                    streamingStartedForDevice = null
                    accStartedForDevice = null
                    rememberDesiredDevice(deviceId, name)
                    ecgClockAligner.reset()
                    accClockAligner.reset()
                    _connectionState.value = BleConnectionState.Connected(name, isStreaming = false)
                    startStreamWatchdog(deviceId, gen)
                }

                override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo, info: PolarBleDisconnectInfo) {
                    val deviceId = polarDeviceInfo.deviceId
                    val decision = sessionGuard.onDeviceDisconnected(deviceId)
                    Log.i(
                        TAG,
                        "Disconnected from Polar device: $deviceId " +
                            "(reason=${info.reason}, recovery=${info.recoveryAction}, gatt=${info.gattStatus}, " +
                            "ignore=${decision.shouldIgnore}, reconnect=${decision.shouldReconnect}, " +
                            "userInit=${sessionGuard.userInitiatedDisconnect})"
                    )
                    if (decision.shouldIgnore) return

                    streamWatchdogJob?.cancel()
                    stopEcgStreaming()
                    stopAccStreaming()
                    streamingStartedForDevice = null
                    accStartedForDevice = null
                    sdkConnectingWallMs = 0L
                    _currentHeartRate.value = 0
                    _batteryLevel.value = 0
                    _skinContactStatus.value = null
                    liveFilter.reset()
                    ecgClockAligner.reset()
                    accClockAligner.reset()

                    if (!decision.shouldReconnect || !autoReconnectEnabled) {
                        _connectionState.value = BleConnectionState.Disconnected
                        return
                    }

                    when (info.recoveryAction) {
                        PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN,
                        PolarBleRecoveryAction.RETRY_PAIRING -> {
                            _connectionState.value = BleConnectionState.Error(
                                "Polar H10 pairing/encryption failed (${info.reason.name.lowercase(Locale.ROOT).replace('_', ' ')}). " +
                                    "Forget the H10 in Android Bluetooth settings, wear the strap, and pair again."
                            )
                        }
                        else -> {
                            // SDK parks its session and retries internally when auto-reconnect is on.
                            // Start our recovery watchdog only as a bounded fallback; it respects
                            // the settle delay and never calls connectToDevice while SDK is connecting.
                            _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
                            startAutoReconnectWatchdog()
                        }
                    }
                }

                override fun bleSdkFeatureReady(
                    identifier: String,
                    feature: PolarBleApi.PolarBleSdkFeature
                ) {
                    Log.i(TAG, "Feature ready for $identifier: $feature")
                    if (feature == PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING) {
                        ensureStreamsStarted(identifier, sessionGuard.currentGeneration)
                    }
                }

                override fun bleSdkFeaturesReadiness(
                    identifier: String,
                    ready: List<PolarBleApi.PolarBleSdkFeature>,
                    unavailable: List<PolarBleApi.PolarBleSdkFeature>
                ) {
                    Log.i(TAG, "Features readiness for $identifier: ready=$ready unavailable=$unavailable")
                    if (PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING in ready) {
                        ensureStreamsStarted(identifier, sessionGuard.currentGeneration)
                    }
                }

                override fun disInformationReceived(
                    identifier: String,
                    disInfo: com.polar.androidcommunications.api.ble.model.DisInfo
                ) {
                    Log.d(TAG, "DIS info for $identifier: $disInfo")
                }

                override fun htsNotificationReceived(
                    identifier: String,
                    data: com.polar.sdk.api.model.PolarHealthThermometerData
                ) {
                    // Health Thermometer Service unused by Polar H10 ECG
                }

                override fun hrNotificationReceived(
                    identifier: String,
                    data: PolarHrData.PolarHrSample
                ) {
                    if (sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId == null) return
                    _currentHeartRate.value = data.hr
                    _skinContactStatus.value = if (data.contactStatusSupported) data.contactStatus else null
                }

                override fun batteryLevelReceived(identifier: String, level: Int) {
                    if (sessionGuard.userInitiatedDisconnect || sessionGuard.connectedDeviceId == null) return
                    Log.i(TAG, "Battery level for $identifier: $level%")
                    _batteryLevel.value = level
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Polar API initialization warning: ${e.message}", e)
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

    /**
     * Idempotent stream startup: starts ECG exactly once per active connection generation.
     * ACC is deliberately deferred until the first real ECG frame arrives.
     */
    private fun ensureStreamsStarted(deviceId: String, gen: Long, isRetry: Boolean = false) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        if (!isRetry && streamingStartedForDevice == deviceId && ecgJob?.isActive == true) return
        streamingStartedForDevice = deviceId
        watchdogPolicy.onEcgStartAttempted(System.currentTimeMillis(), isRetry = isRetry)
        startEcgStreaming(deviceId, gen)
    }

    private fun scheduleAccStartAfterEcg(deviceId: String, gen: Long) {
        if (accStartedForDevice == deviceId || accStartJob?.isActive == true) return
        accStartedForDevice = deviceId
        accStartJob = scope.launch {
            delay(300L)
            if (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                startAccStreaming(deviceId, gen)
            }
        }
    }

    /**
     * Bounded fallback recovery after the SDK has closed its session or discovery failed.
     * Single-flight and generation-guarded; never runs concurrently with an SDK connect.
     */
    private fun startAutoReconnectWatchdog() {
        if (sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            while (isActive && !sessionGuard.userInitiatedDisconnect && autoReconnectEnabled &&
                sessionGuard.connectedDeviceId == null
            ) {
                val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
                if (settleMs > 0L) delay(settleMs)
                // Give the SDK's own parked-session auto-reconnect time to succeed first.
                delay(5000L)
                if (sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled ||
                    sessionGuard.connectedDeviceId != null
                ) break
                if (System.currentTimeMillis() - sdkConnectingWallMs < 12000L) continue

                reconnectAttempt++
                val targetId = lastDesiredDeviceId

                // Phase 1: one direct connect for a known device whose session was closed.
                if (targetId != null && reconnectAttempt == 1) {
                    val connectGen = sessionGuard.beginConnect(targetId)
                    try {
                        Log.i(TAG, "Direct recovery connect to $targetId (attempt #$reconnectAttempt, gen=$connectGen)")
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Retry #$reconnectAttempt)")
                        stopDiscoveryInternal(keepReconnect = true)
                        api.connectToDevice(targetId)
                    } catch (e: Exception) {
                        Log.w(TAG, "Direct recovery connect failed safely: ${e.message}")
                        sessionGuard.clearPendingWithoutDisconnect()
                    }
                    delay(6000L)
                    if (sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled ||
                        sessionGuard.connectedDeviceId != null
                    ) break
                    if (sessionGuard.isGenerationCurrent(connectGen)) {
                        sessionGuard.clearPendingWithoutDisconnect()
                    }
                    if (System.currentTimeMillis() - sdkConnectingWallMs < 12000L) continue
                }

                // Phase 2: active BLE rescanning for the H10 returning in range.
                Log.i(TAG, "Starting active BLE rescan cycle #$reconnectAttempt for Polar H10...")
                val scanGen = sessionGuard.beginScan()
                _connectionState.value = BleConnectionState.Scanning
                var foundMatch = false
                stopDiscoveryInternal(keepReconnect = true)

                try {
                    scanJob = scope.launch {
                        api.searchForDevice().collect { deviceInfo ->
                            if (!sessionGuard.isGenerationCurrent(scanGen) ||
                                sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled
                            ) return@collect
                            val matchesTarget = targetId != null &&
                                deviceInfo.deviceId.equals(targetId, ignoreCase = true)
                            val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                deviceInfo.name.contains("H10", ignoreCase = true)
                            if ((matchesTarget || isPolar) && !foundMatch) {
                                foundMatch = true
                                Log.i(TAG, "H10 back in signal during rescan: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                // Stop scanner before connectToDevice to avoid Android BLE scan/connect contention.
                                stopDiscoveryInternal(keepReconnect = true)
                                connect(deviceInfo.deviceId, deviceInfo.name.ifEmpty { connectedDeviceName })
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Auto-rescan failed to start: ${e.message}")
                }

                var waitedMs = 0L
                while (waitedMs < 10000L && !sessionGuard.userInitiatedDisconnect && autoReconnectEnabled &&
                    sessionGuard.connectedDeviceId == null && !foundMatch && scanJob?.isActive == true
                ) {
                    delay(500L)
                    waitedMs += 500L
                }

                if (!foundMatch && sessionGuard.connectedDeviceId == null &&
                    sessionGuard.isGenerationCurrent(scanGen)
                ) {
                    stopDiscoveryInternal(keepReconnect = true)
                }
                if (sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled ||
                    sessionGuard.connectedDeviceId != null
                ) break

                // Native GATT fallback only after repeated SDK discovery cycles fail, with a cooldown
                // so the two drivers never ping-pong connection ownership.
                if (reconnectAttempt % 3 == 0 &&
                    System.currentTimeMillis() - lastNativeFallbackWallMs > 20_000L
                ) {
                    lastNativeFallbackWallMs = System.currentTimeMillis()
                    onSdkDiscoveryFallbackNeeded?.invoke()
                }
                delay(2000L)
            }
        }
    }

    /**
     * Watches for silent ECG without ever severing the BLE link. Tolerates slow PMD
     * negotiation (important when another app/phone shares the H10), retries ECG with
     * backoff, and surfaces an actionable message if no samples arrive.
     */
    private fun startStreamWatchdog(deviceId: String, gen: Long) {
        streamWatchdogJob?.cancel()
        watchdogPolicy.onConnected(System.currentTimeMillis())
        streamWatchdogJob = scope.launch {
            while (isActive && sessionGuard.isConnectedTo(deviceId, gen)) {
                delay(2000L)
                if (!sessionGuard.isConnectedTo(deviceId, gen)) break
                val now = System.currentTimeMillis()

                if (!watchdogPolicy.ecgFeatureReady) {
                    try {
                        if (api.isFeatureReady(
                                deviceId,
                                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING
                            )
                        ) {
                            watchdogPolicy.onEcgFeatureReady(now)
                            ensureStreamsStarted(deviceId, gen)
                        }
                    } catch (_: Exception) {
                    }
                }

                when (watchdogPolicy.evaluate(now)) {
                    EcgWatchdogAction.RETRY_ECG_STREAM -> {
                        Log.w(TAG, "ECG stream silent on $deviceId; retrying ECG stream gently (gen=$gen)")
                        ensureStreamsStarted(deviceId, gen, isRetry = true)
                    }
                    EcgWatchdogAction.RECONNECT_LINK -> {
                        Log.w(TAG, "ECG still silent on $deviceId; reporting diagnostic without disconnecting BLE")
                        _connectionState.value = BleConnectionState.Error(
                            "Polar H10 connected but no ECG data. Moisten electrodes, wear the strap firmly, " +
                                "close Polar Flow/Beat on this phone, or disable 2-device BLE mode in Polar Flow " +
                                "if another phone is connected."
                        )
                        break
                    }
                    EcgWatchdogAction.NONE -> Unit
                }
            }
        }
    }

    /**
     * Discovers nearby Polar devices using the official Polar BLE API.
     */
    fun startDiscovery(autoRetryOnTimeout: Boolean = true) {
        val scanGen = sessionGuard.beginScan()
        autoReconnectEnabled = true
        reconnectAttempt = 0
        try {
            api.setAutomaticReconnection(true)
        } catch (e: Exception) {
            Log.w(TAG, "setAutomaticReconnection(true) skipped safely: ${e.message}")
        }
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        stopDiscoveryInternal(keepReconnect = true)
        _connectionState.value = BleConnectionState.Scanning
        val found = ArrayList<PolarDeviceInfo>()

        try {
            scanJob = scope.launch {
                val settleMs = sessionGuard.requiredReconnectSettleDelayMs()
                if (settleMs > 0L) delay(settleMs)
                try {
                    api.searchForDevice().collect { deviceInfo ->
                        if (!sessionGuard.isGenerationCurrent(scanGen) ||
                            sessionGuard.userInitiatedDisconnect || !autoReconnectEnabled
                        ) return@collect
                        if (!found.any { it.deviceId == deviceInfo.deviceId }) {
                            found.add(deviceInfo)
                            _discoveredDevices.value = ArrayList(found)
                            val matchesLast = lastDesiredDeviceId != null &&
                                deviceInfo.deviceId.equals(lastDesiredDeviceId, ignoreCase = true)
                            if (matchesLast ||
                                deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                deviceInfo.name.contains("H10", ignoreCase = true)
                            ) {
                                // Stop scanner before connectToDevice to avoid BLE contention.
                                stopDiscoveryInternal(keepReconnect = true)
                                connect(deviceInfo.deviceId, deviceInfo.name.ifEmpty { "Polar H10" })
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!sessionGuard.isGenerationCurrent(scanGen)) return@launch
                    Log.e(TAG, "Polar BLE scan failed: ${e.localizedMessage}", e)
                    _connectionState.value = BleConnectionState.Error("Scan failed: ${e.localizedMessage ?: "Check Bluetooth"}")
                    onSdkDiscoveryFallbackNeeded?.invoke()
                    if (autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect) {
                        startAutoReconnectWatchdog()
                    }
                }
            }

            // Watchdog timeout: if nothing connects within 12s, hand off to native BLE fallback and keep rescanning
            scanTimeoutJob = scope.launch {
                delay(12000L)
                if (sessionGuard.isGenerationCurrent(scanGen) &&
                    _connectionState.value is BleConnectionState.Scanning &&
                    !sessionGuard.userInitiatedDisconnect
                ) {
                    stopDiscoveryInternal(keepReconnect = true)
                    onSdkDiscoveryFallbackNeeded?.invoke()
                    if (autoRetryOnTimeout && !sessionGuard.userInitiatedDisconnect) {
                        startAutoReconnectWatchdog()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception starting Polar discovery: ${e.message}", e)
            _connectionState.value = BleConnectionState.Error("BLE error: ${e.localizedMessage ?: "Unable to scan"}")
            onSdkDiscoveryFallbackNeeded?.invoke()
        }
    }

    private fun stopDiscoveryInternal(keepReconnect: Boolean) {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        scanJob?.cancel()
        scanJob = null
        if (!keepReconnect && _connectionState.value is BleConnectionState.Scanning) {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    fun stopDiscovery() {
        reconnectJob?.cancel()
        sessionGuard.clearPendingWithoutDisconnect()
        stopDiscoveryInternal(keepReconnect = false)
    }

    fun connect(deviceId: String, deviceName: String = "Polar H10") {
        sessionGuard.beginConnect(deviceId)
        autoReconnectEnabled = true
        reconnectJob?.cancel()
        try {
            api.setAutomaticReconnection(true)
            stopDiscoveryInternal(keepReconnect = true)
            connectedDeviceName = deviceName
            rememberDesiredDevice(deviceId, deviceName)
            _connectionState.value = BleConnectionState.Connecting(deviceName)
            api.connectToDevice(deviceId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect to Polar device $deviceId", e)
            sessionGuard.clearPendingWithoutDisconnect()
            _connectionState.value = BleConnectionState.Connecting("$deviceName (Retrying)")
            startAutoReconnectWatchdog()
        }
    }

    fun disconnect() {
        val deviceId = sessionGuard.beginUserDisconnect()
        autoReconnectEnabled = false
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        streamWatchdogJob?.cancel()
        accStartJob?.cancel()
        stopDiscoveryInternal(keepReconnect = false)
        stopEcgStreaming()
        stopAccStreaming()
        streamingStartedForDevice = null
        accStartedForDevice = null
        val target = deviceId ?: lastDesiredDeviceId
        disconnectJob?.cancel()
        if (target != null) {
            // Stop any active PMD measurements before closing GATT so the H10 does not keep
            // a stale ECG/ACC stream (ERROR_ALREADY_IN_STATE) and notifications tear down cleanly.
            disconnectJob = scope.launch {
                try {
                    api.stopStreaming(target, PmdMeasurementType.ECG)
                } catch (e: Exception) {
                    Log.d(TAG, "PMD stop ECG before disconnect skipped: ${e.message}")
                }
                try {
                    api.stopStreaming(target, PmdMeasurementType.ACC)
                } catch (e: Exception) {
                    Log.d(TAG, "PMD stop ACC before disconnect skipped: ${e.message}")
                }
                delay(300L)
                try {
                    api.disconnectFromDevice(target)
                } catch (e: Exception) {
                    Log.e(TAG, "Error disconnecting device $target", e)
                }
            }
        }
        _connectionState.value = BleConnectionState.Disconnected
        _currentHeartRate.value = 0
        _batteryLevel.value = 0
        _skinContactStatus.value = null
        liveFilter.reset()
        ecgClockAligner.reset()
        accClockAligner.reset()
    }

    /**
     * Selects concrete ECG stream settings and starts 130 Hz microvolt stream.
     */
    fun startEcgStreaming(deviceId: String) {
        startEcgStreaming(deviceId, sessionGuard.currentGeneration, isRetry = false)
    }

    private fun startEcgStreaming(deviceId: String, gen: Long, isRetry: Boolean = false) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        ecgJob?.cancel()
        ecgJob = scope.launch {
            collectEcgStream(deviceId, gen)
        }
    }

    private suspend fun collectEcgStream(deviceId: String, gen: Long) {
        try {
            val available = try {
                api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
            } catch (e: Exception) {
                Log.w(TAG, "requestStreamSettings(ECG) unavailable, using defaults: ${e.message}")
                null
            }
            val sensorSetting = selectEcgSetting(available)
            Log.i(TAG, "Starting ECG stream with settings: ${sensorSetting.settings}")
            api.startEcgStreaming(deviceId, sensorSetting).collect { polarEcgData ->
                if (!sessionGuard.isConnectedTo(deviceId, gen)) return@collect
                handlePolarEcgData(polarEcgData, deviceId, gen)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Polar ECG streaming error: ${e.localizedMessage}", e)
            val now = System.currentTimeMillis()
            if (isStalePmdStreamError(e)) {
                // H10 PMD still has an active measurement (previous session or another
                // connected phone). Explicitly send STOP_MEASUREMENT, settle, then retry once
                // inside this same job instead of waiting for a 10s watchdog cycle.
                if (now - lastStalePmdCleanupWallMs > 4_000L) {
                    lastStalePmdCleanupWallMs = now
                    try {
                        Log.w(TAG, "Clearing stale PMD ECG measurement on $deviceId before retry")
                        api.stopStreaming(deviceId, PmdMeasurementType.ECG)
                        delay(350L)
                    } catch (stopError: Exception) {
                        Log.w(TAG, "PMD stop ECG ignored safely: ${stopError.message}")
                    }
                    if (sessionGuard.isConnectedTo(deviceId, gen)) {
                        collectEcgStream(deviceId, gen)
                    }
                } else {
                    watchdogPolicy.onEcgStartFailed(now)
                }
                return
            }
            if (sessionGuard.isConnectedTo(deviceId, gen)) {
                try {
                    val defaultSetting = PolarSensorSetting(buildDefaultEcgSettingsMap())
                    api.startEcgStreaming(deviceId, defaultSetting).collect { polarEcgData ->
                        if (!sessionGuard.isConnectedTo(deviceId, gen)) return@collect
                        handlePolarEcgData(polarEcgData, deviceId, gen)
                    }
                } catch (fallbackError: Exception) {
                    Log.e(TAG, "Fallback ECG streaming failed: ${fallbackError.localizedMessage}", fallbackError)
                    watchdogPolicy.onEcgStartFailed(System.currentTimeMillis())
                }
            }
        }
    }

    /**
     * Starts real Polar H10 accelerometer streaming strictly after ECG is flowing,
     * at conservative settings to minimize PMD/BLE contention.
     */
    fun startAccStreaming(deviceId: String) {
        startAccStreaming(deviceId, sessionGuard.currentGeneration)
    }

    private fun startAccStreaming(deviceId: String, gen: Long) {
        if (!sessionGuard.isConnectedTo(deviceId, gen)) return
        accJob?.cancel()
        accJob = scope.launch {
            try {
                val available = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
                val chosen = selectConservativeAccSetting(available)
                Log.i(TAG, "Starting ACC stream with settings: ${chosen.settings}")
                api.startAccStreaming(deviceId, chosen).collect { accData ->
                    if (!sessionGuard.isConnectedTo(deviceId, gen)) return@collect
                    handlePolarAccData(accData, gen)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Polar ACC streaming unavailable: ${e.localizedMessage}")
            }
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
        try {
            val samples = data.samples
            if (samples.isEmpty()) return
            if (!sessionGuard.isGenerationCurrent(gen) || sessionGuard.userInitiatedDisconnect) return
            val arrivalWallMs = System.currentTimeMillis()
            for (s in samples) {
                val ts = accClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                _liveAccFlow.tryEmit(AccSample(timestampMs = ts, xMg = s.x, yMg = s.y, zMg = s.z))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Safely skipped malformed ACC packet: ${e.message}")
        }
    }

    fun stopAccStreaming() {
        accJob?.cancel()
        accJob = null
        accStartJob?.cancel()
        accStartJob = null
    }

    private fun handlePolarEcgData(polarEcgData: PolarEcgData, deviceId: String, gen: Long) {
        try {
            val samples = polarEcgData.samples
            if (samples.isEmpty()) return
            if (!sessionGuard.isConnectedTo(deviceId, gen)) return

            val arrivalWallMs = System.currentTimeMillis()
            lastEcgSampleWallMs = arrivalWallMs
            val batch = ArrayList<EcgSample>(samples.size)

            for (s in samples) {
                if (s !is com.polar.sdk.api.model.EcgSample) continue
                val uV = s.voltage.toFloat()
                if (!uV.isFinite()) continue
                val filteredMv = liveFilter.step(uV / 1000f)
                val sampleTimeMs = ecgClockAligner.toUnixMs(s.timeStamp, arrivalWallMs)
                batch.add(EcgSample(sampleTimeMs, uV, filteredMv))
            }

            if (batch.isEmpty()) return

            watchdogPolicy.onEcgSampleReceived(arrivalWallMs)
            scheduleAccStartAfterEcg(deviceId, gen)

            val cur = _connectionState.value
            if (cur is BleConnectionState.Connected && !cur.isStreaming) {
                _connectionState.value = cur.copy(isStreaming = true)
            }

            for (sample in batch) {
                _liveSampleFlow.tryEmit(sample)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Safely skipped malformed ECG packet: ${e.message}")
        }
    }

    fun stopEcgStreaming() {
        ecgJob?.cancel()
        ecgJob = null
        val cur = _connectionState.value
        if (cur is BleConnectionState.Connected && cur.isStreaming) {
            _connectionState.value = cur.copy(isStreaming = false)
        }
    }

    fun cleanup() {
        disconnect()
        disconnectJob?.cancel()
        disconnectJob = null
        try {
            val target = lastDesiredDeviceId
            if (target != null) api.disconnectFromDevice(target)
            api.cleanup()
            api.shutDown()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "PolarBleSdkWrapper"

        /**
         * requestStreamSettings() returns available value SETS per setting type; startEcgStreaming()
         * requires one concrete value per key.
         */
        fun selectEcgSetting(available: PolarSensorSetting?): PolarSensorSetting {
            if (available == null || available.settings.isEmpty()) {
                return PolarSensorSetting(buildDefaultEcgSettingsMap())
            }
            val selected = LinkedHashMap<PolarSensorSetting.SettingType, Int>()
            available.settings[PolarSensorSetting.SettingType.SAMPLE_RATE]?.let { rates ->
                selected[PolarSensorSetting.SettingType.SAMPLE_RATE] = rates.firstOrNull { it == 130 }
                    ?: rates.maxOrNull() ?: 130
            }
            available.settings[PolarSensorSetting.SettingType.RESOLUTION]?.let { res ->
                selected[PolarSensorSetting.SettingType.RESOLUTION] = res.firstOrNull { it == 14 }
                    ?: res.maxOrNull() ?: 14
            }
            available.settings[PolarSensorSetting.SettingType.CHANNELS]?.let { ch ->
                selected[PolarSensorSetting.SettingType.CHANNELS] = ch.minOrNull() ?: 1
            }
            // Intentionally omit RANGE: H10 ECG reports samples in microvolts without a range setting.
            return PolarSensorSetting(selected)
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
