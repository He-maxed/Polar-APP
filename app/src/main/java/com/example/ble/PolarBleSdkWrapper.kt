package com.example.ble

import android.content.Context
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.AccSample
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
 * Uses Polar BLE SDK 9.x coroutine/Flow APIs with a single reconnect owner:
 * - The SDK's own automatic reconnection handles brief RF drops (its session parks
 *   until the H10 advertises again). Our watchdog only runs after the SDK reports
 *   a closed session or a failed/expired discovery, so the two never issue
 *   concurrent connectToDevice()/searchForDevice() calls.
 * - Streaming is started once per connection via feature readiness and is idempotent.
 * - Typed disconnect diagnostics are logged and surfaced when pairing/encryption fails.
 * - No forced disconnect from the stream watchdog; silent streams are retried once
 *   and reported rather than severing a healthy BLE link.
 */
class PolarBleSdkWrapper(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "PolarBleSdkWrapper coroutine caught error safely: ${t.message}", t)
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)

    private var scanJob: Job? = null
    private var ecgJob: Job? = null
    private var accJob: Job? = null
    private var reconnectJob: Job? = null
    private var scanTimeoutJob: Job? = null
    private var streamWatchdogJob: Job? = null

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
    private var connectedDeviceId: String? = null
    @Volatile
    private var connectedDeviceName: String = "Polar H10"
    @Volatile
    private var lastDesiredDeviceId: String? = null
    @Volatile
    private var userInitiatedDisconnect: Boolean = false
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
    private var lastNativeFallbackWallMs: Long = 0L
    private var reconnectAttempt: Int = 0

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE)
    }

    /** True after an explicit user Disconnect or service cleanup. */
    val isUserDisconnected: Boolean
        get() = userInitiatedDisconnect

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
            // Keep Polar filter enabled so searchForDevice() only reports genuine Polar sensors.
            api.setPolarFilter(true)
            // SDK own automatic reconnection is the sole reconnect controller for brief drops.
            api.setAutomaticReconnection(true)
            api.setApiLogger { message -> Log.d("PolarSdkLogger", message) }

            api.setApiCallback(object : PolarBleApiCallback() {
                override fun blePowerStateChanged(powered: Boolean) {
                    Log.d(TAG, "Bluetooth power state changed: powered=$powered")
                    if (!powered) {
                        stopDiscoveryInternal(keepReconnect = true)
                        _connectionState.value = BleConnectionState.Error("Bluetooth is disabled. Turn on Bluetooth to stream Live ECG.")
                    } else if (!userInitiatedDisconnect && autoReconnectEnabled && lastDesiredDeviceId != null) {
                        startAutoReconnectWatchdog()
                    }
                }

                override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10 (${polarDeviceInfo.deviceId})" }
                    Log.i(TAG, "Connecting to Polar device: $name")
                    sdkConnectingWallMs = System.currentTimeMillis()
                    connectedDeviceName = name
                    rememberDesiredDevice(polarDeviceInfo.deviceId, name)
                    _connectionState.value = BleConnectionState.Connecting(name)
                }

                override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10" }
                    Log.i(TAG, "Connected to Polar device: $name [${polarDeviceInfo.deviceId}]")
                    reconnectJob?.cancel()
                    scanTimeoutJob?.cancel()
                    stopDiscoveryInternal(keepReconnect = false)
                    reconnectAttempt = 0
                    sdkConnectingWallMs = 0L
                    connectedDeviceName = name
                    connectedDeviceId = polarDeviceInfo.deviceId
                    connectedWallMs = System.currentTimeMillis()
                    lastEcgSampleWallMs = 0L
                    streamingStartedForDevice = null
                    rememberDesiredDevice(polarDeviceInfo.deviceId, name)
                    ecgClockAligner.reset()
                    accClockAligner.reset()
                    _connectionState.value = BleConnectionState.Connected(name, isStreaming = false)
                    startStreamWatchdog(polarDeviceInfo.deviceId)
                }

                override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo, info: PolarBleDisconnectInfo) {
                    Log.i(
                        TAG,
                        "Disconnected from Polar device: ${polarDeviceInfo.deviceId} " +
                            "(reason=${info.reason}, recovery=${info.recoveryAction}, gatt=${info.gattStatus}, " +
                            "userInitiated=$userInitiatedDisconnect)"
                    )
                    streamWatchdogJob?.cancel()
                    stopEcgStreaming()
                    stopAccStreaming()
                    streamingStartedForDevice = null
                    connectedDeviceId = null
                    sdkConnectingWallMs = 0L
                    _currentHeartRate.value = 0
                    _batteryLevel.value = 0
                    _skinContactStatus.value = null
                    liveFilter.reset()
                    ecgClockAligner.reset()
                    accClockAligner.reset()

                    if (userInitiatedDisconnect || !autoReconnectEnabled) {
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
                            // Start our recovery watchdog only as a bounded fallback; it never calls
                            // connectToDevice() while the SDK is already connecting/reconnecting.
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
                        ensureStreamsStarted(identifier)
                    }
                }

                override fun bleSdkFeaturesReadiness(
                    identifier: String,
                    ready: List<PolarBleApi.PolarBleSdkFeature>,
                    unavailable: List<PolarBleApi.PolarBleSdkFeature>
                ) {
                    Log.i(TAG, "Features readiness for $identifier: ready=$ready unavailable=$unavailable")
                    if (PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING in ready) {
                        ensureStreamsStarted(identifier)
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
                    _currentHeartRate.value = data.hr
                    _skinContactStatus.value = if (data.contactStatusSupported) data.contactStatus else null
                }

                override fun batteryLevelReceived(identifier: String, level: Int) {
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
     * Idempotent stream startup: starts ECG and ACC exactly once per connected device.
     */
    private fun ensureStreamsStarted(deviceId: String) {
        if (userInitiatedDisconnect || connectedDeviceId != deviceId) return
        if (streamingStartedForDevice == deviceId && ecgJob?.isActive == true) return
        streamingStartedForDevice = deviceId
        startEcgStreaming(deviceId)
        startAccStreaming(deviceId)
    }

    /**
     * Bounded fallback recovery after the SDK has closed its session or discovery failed.
     * Never runs concurrently with an active SDK connection attempt.
     */
    private fun startAutoReconnectWatchdog() {
        if (userInitiatedDisconnect || !autoReconnectEnabled) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            while (isActive && !userInitiatedDisconnect && autoReconnectEnabled && connectedDeviceId == null) {
                // Give the SDK's own parked-session auto-reconnect time to succeed first.
                delay(5000L)
                if (userInitiatedDisconnect || !autoReconnectEnabled || connectedDeviceId != null) break
                if (System.currentTimeMillis() - sdkConnectingWallMs < 12000L) continue

                reconnectAttempt++
                val targetId = lastDesiredDeviceId

                // Phase 1: one direct connect for a known device whose session was closed.
                if (targetId != null && reconnectAttempt == 1) {
                    try {
                        Log.i(TAG, "Direct recovery connect to $targetId (attempt #$reconnectAttempt)")
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Retry #$reconnectAttempt)")
                        api.connectToDevice(targetId)
                    } catch (e: Exception) {
                        Log.w(TAG, "Direct recovery connect failed safely: ${e.message}")
                    }
                    delay(5000L)
                    if (userInitiatedDisconnect || !autoReconnectEnabled || connectedDeviceId != null) break
                    if (System.currentTimeMillis() - sdkConnectingWallMs < 12000L) continue
                }

                // Phase 2: active BLE rescanning for the H10 returning in range.
                Log.i(TAG, "Starting active BLE rescan cycle #$reconnectAttempt for Polar H10...")
                _connectionState.value = BleConnectionState.Scanning
                var foundMatch = false
                stopDiscoveryInternal(keepReconnect = true)

                try {
                    scanJob = scope.launch {
                        api.searchForDevice().collect { deviceInfo ->
                            val matchesTarget = targetId != null &&
                                deviceInfo.deviceId.equals(targetId, ignoreCase = true)
                            val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                deviceInfo.name.contains("H10", ignoreCase = true)
                            if ((matchesTarget || isPolar) && !foundMatch && !userInitiatedDisconnect && autoReconnectEnabled) {
                                foundMatch = true
                                Log.i(TAG, "H10 back in signal during rescan: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                connect(deviceInfo.deviceId, deviceInfo.name.ifEmpty { connectedDeviceName })
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Auto-rescan failed to start: ${e.message}")
                }

                var waitedMs = 0L
                while (waitedMs < 10000L && !userInitiatedDisconnect && autoReconnectEnabled &&
                    connectedDeviceId == null && !foundMatch && scanJob?.isActive == true
                ) {
                    delay(500L)
                    waitedMs += 500L
                }

                if (!foundMatch && connectedDeviceId == null) {
                    stopDiscoveryInternal(keepReconnect = true)
                }
                if (userInitiatedDisconnect || !autoReconnectEnabled || connectedDeviceId != null) break

                // Native GATT fallback only after repeated SDK discovery cycles fail, and with a
                // cooldown so the two drivers never ping-pong connection ownership.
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
     * Watches for silent ECG without ever severing the BLE link. Retries the stream once
     * and surfaces an actionable message if the H10 still produces no ECG samples.
     */
    private fun startStreamWatchdog(deviceId: String) {
        streamWatchdogJob?.cancel()
        streamWatchdogJob = scope.launch {
            var retriedStream = false
            while (isActive && !userInitiatedDisconnect && connectedDeviceId == deviceId) {
                delay(4000L)
                val now = System.currentTimeMillis()
                val stalledNoInitialData = lastEcgSampleWallMs == 0L && (now - connectedWallMs) > 15000L
                val stalledMidStream = lastEcgSampleWallMs > 0L && (now - lastEcgSampleWallMs) > 20000L
                if (stalledNoInitialData || stalledMidStream) {
                    if (!retriedStream) {
                        retriedStream = true
                        Log.w(TAG, "ECG stream silent on $deviceId; restarting ECG stream once...")
                        streamingStartedForDevice = null
                        ensureStreamsStarted(deviceId)
                        connectedWallMs = now
                    } else if (lastEcgSampleWallMs == 0L || now - lastEcgSampleWallMs > 30000L) {
                        Log.w(TAG, "ECG stream still silent on $deviceId; reporting diagnostic without disconnecting BLE")
                        _connectionState.value = BleConnectionState.Error(
                            "Polar H10 connected but no ECG data. Moisten electrodes, wear the strap firmly, " +
                                "or disable 2-device BLE mode in Polar Flow if another phone is connected."
                        )
                        break
                    }
                } else if (lastEcgSampleWallMs > 0L) {
                    retriedStream = false
                }
            }
        }
    }

    /**
     * Discovers nearby Polar devices using the official Polar BLE API.
     */
    fun startDiscovery(autoRetryOnTimeout: Boolean = true) {
        userInitiatedDisconnect = false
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
                try {
                    api.searchForDevice().collect { deviceInfo ->
                        if (!found.any { it.deviceId == deviceInfo.deviceId }) {
                            found.add(deviceInfo)
                            _discoveredDevices.value = ArrayList(found)
                            val matchesLast = lastDesiredDeviceId != null &&
                                deviceInfo.deviceId.equals(lastDesiredDeviceId, ignoreCase = true)
                            if (matchesLast ||
                                deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                deviceInfo.name.contains("H10", ignoreCase = true)
                            ) {
                                connect(deviceInfo.deviceId, deviceInfo.name.ifEmpty { "Polar H10" })
                                stopDiscoveryInternal(keepReconnect = true)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Polar BLE scan failed: ${e.localizedMessage}", e)
                    _connectionState.value = BleConnectionState.Error("Scan failed: ${e.localizedMessage ?: "Check Bluetooth"}")
                    onSdkDiscoveryFallbackNeeded?.invoke()
                    if (autoRetryOnTimeout && !userInitiatedDisconnect) {
                        startAutoReconnectWatchdog()
                    }
                }
            }

            // Watchdog timeout: if nothing connects within 12s, hand off to native BLE fallback and keep rescanning
            scanTimeoutJob = scope.launch {
                delay(12000L)
                if (_connectionState.value is BleConnectionState.Scanning && !userInitiatedDisconnect) {
                    stopDiscoveryInternal(keepReconnect = true)
                    onSdkDiscoveryFallbackNeeded?.invoke()
                    if (autoRetryOnTimeout && !userInitiatedDisconnect) {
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
        stopDiscoveryInternal(keepReconnect = false)
    }

    fun connect(deviceId: String, deviceName: String = "Polar H10") {
        userInitiatedDisconnect = false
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
            _connectionState.value = BleConnectionState.Connecting("$deviceName (Retrying)")
            startAutoReconnectWatchdog()
        }
    }

    fun disconnect() {
        userInitiatedDisconnect = true
        autoReconnectEnabled = false
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        streamWatchdogJob?.cancel()
        stopDiscoveryInternal(keepReconnect = false)
        val deviceId = connectedDeviceId
        stopEcgStreaming()
        stopAccStreaming()
        streamingStartedForDevice = null
        if (deviceId != null) {
            try {
                api.disconnectFromDevice(deviceId)
            } catch (e: Exception) {
                Log.e(TAG, "Error disconnecting device $deviceId", e)
            }
        }
        connectedDeviceId = null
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
        ecgJob?.cancel()
        ecgJob = scope.launch {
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
                    handlePolarEcgData(polarEcgData)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Polar ECG streaming error: ${e.localizedMessage}", e)
                if (connectedDeviceId == deviceId) {
                    try {
                        val defaultSetting = PolarSensorSetting(buildDefaultEcgSettingsMap())
                        api.startEcgStreaming(deviceId, defaultSetting).collect { polarEcgData ->
                            handlePolarEcgData(polarEcgData)
                        }
                    } catch (fallbackError: Exception) {
                        Log.e(TAG, "Fallback ECG streaming failed: ${fallbackError.localizedMessage}", fallbackError)
                    }
                }
            }
        }
    }

    /**
     * Starts real Polar H10 accelerometer streaming (50 Hz / 16-bit / +-8g
     * to minimize BLE contention alongside 130 Hz ECG).
     */
    fun startAccStreaming(deviceId: String) {
        accJob?.cancel()
        accJob = scope.launch {
            try {
                val available = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
                val chosen = selectConservativeAccSetting(available)
                Log.i(TAG, "Starting ACC stream with settings: ${chosen.settings}")
                api.startAccStreaming(deviceId, chosen).collect { accData ->
                    handlePolarAccData(accData)
                }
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

    private fun handlePolarAccData(data: PolarAccelerometerData) {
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

    fun stopAccStreaming() {
        accJob?.cancel()
        accJob = null
    }

    private fun handlePolarEcgData(polarEcgData: PolarEcgData) {
        try {
            val samples = polarEcgData.samples
            if (samples.isEmpty()) return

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
        try {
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

        internal fun buildDefaultEcgSettingsMap(): Map<PolarSensorSetting.SettingType, Int> = mapOf(
            PolarSensorSetting.SettingType.SAMPLE_RATE to 130,
            PolarSensorSetting.SettingType.RESOLUTION to 14,
            PolarSensorSetting.SettingType.CHANNELS to 1
        )
    }
}
