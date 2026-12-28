package com.example.ble

import android.content.Context
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.AccSample
import com.example.model.EcgSample
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.model.PolarAccelerometerData
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarHrData
import com.polar.sdk.api.model.PolarSensorSetting
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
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
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Official Polar BLE SDK Wrapper for Polar H10 heart rate & ECG sensors.
 * Includes automatic reconnection watchdog, permission/exception guards,
 * and drop-safe high-throughput 130 Hz microvolt ECG streaming so Live ECG
 * remains resilient under all conditions.
 */
class PolarBleSdkWrapper(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "PolarBleSdkWrapper coroutine caught error safely: ${t.message}", t)
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)
    private val disposables = CompositeDisposable()
    private var ecgDisposable: Disposable? = null
    private var accDisposable: Disposable? = null
    private var scanDisposable: Disposable? = null
    private var reconnectJob: Job? = null
    private var scanTimeoutJob: Job? = null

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
    private var reconnectAttempt: Int = 0
    private var streamWatchdogJob: Job? = null

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE)
    }

    var onSdkDiscoveryFallbackNeeded: (() -> Unit)? = null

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
            api.setPolarFilter(false)
            api.setAutomaticReconnection(true)
            api.setApiLogger { message ->
                Log.d("PolarSdkLogger", message)
            }

            api.setApiCallback(object : PolarBleApiCallback() {
                override fun blePowerStateChanged(powered: Boolean) {
                    Log.d(TAG, "Bluetooth power state changed: powered=$powered")
                    if (!powered) {
                        stopDiscoveryInternal(keepReconnect = true)
                        _connectionState.value = BleConnectionState.Error("Bluetooth is disabled. Turn on Bluetooth to stream Live ECG.")
                    } else if (!userInitiatedDisconnect && lastDesiredDeviceId != null) {
                        startAutoReconnectWatchdog()
                    }
                }

                override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                    val name = polarDeviceInfo.name.ifEmpty { "Polar H10 (${polarDeviceInfo.deviceId})" }
                    Log.i(TAG, "Connecting to Polar device: $name")
                    connectedDeviceName = name
                    connectedDeviceId = polarDeviceInfo.deviceId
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
                    connectedDeviceName = name
                    connectedDeviceId = polarDeviceInfo.deviceId
                    connectedWallMs = System.currentTimeMillis()
                    lastEcgSampleWallMs = 0L
                    rememberDesiredDevice(polarDeviceInfo.deviceId, name)
                    ecgClockAligner.reset()
                    accClockAligner.reset()
                    syncDeviceClockSafely(polarDeviceInfo.deviceId)
                    _connectionState.value = BleConnectionState.Connected(name, isStreaming = false)
                    startStreamWatchdog(polarDeviceInfo.deviceId)
                }

                override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo) {
                    Log.i(TAG, "Disconnected from Polar device: ${polarDeviceInfo.deviceId} (userInitiated=$userInitiatedDisconnect)")
                    streamWatchdogJob?.cancel()
                    stopEcgStreaming()
                    stopAccStreaming()
                    connectedDeviceId = null
                    _currentHeartRate.value = 0
                    _batteryLevel.value = 0
                    _skinContactStatus.value = null
                    liveFilter.reset()
                    ecgClockAligner.reset()
                    accClockAligner.reset()
                    if (!userInitiatedDisconnect) {
                        if (lastDesiredDeviceId == null && polarDeviceInfo.deviceId.isNotBlank()) {
                            lastDesiredDeviceId = polarDeviceInfo.deviceId
                        }
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Rescanning)")
                        startAutoReconnectWatchdog()
                    } else {
                        _connectionState.value = BleConnectionState.Disconnected
                    }
                }

                override fun streamingFeaturesReady(
                    identifier: String,
                    features: Set<PolarBleApi.PolarDeviceDataType>
                ) {
                    Log.i(TAG, "Streaming features ready for $identifier: $features")
                    if (features.contains(PolarBleApi.PolarDeviceDataType.ECG)) {
                        startEcgStreaming(identifier)
                    }
                    if (features.contains(PolarBleApi.PolarDeviceDataType.ACC)) {
                        startAccStreaming(identifier)
                    }
                }

                override fun hrFeatureReady(identifier: String) {
                    Log.i(TAG, "HR feature ready for $identifier")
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
     * Continuous watchdog launched whenever the H10 disconnects unexpectedly.
     * Cycles between quick direct reconnect (for brief RF drops) and active BLE scanning
     * so as soon as the H10 strap comes back into range and advertises, it reconnects automatically.
     */
    private fun startAutoReconnectWatchdog() {
        if (userInitiatedDisconnect) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            while (!userInitiatedDisconnect && connectedDeviceId == null) {
                reconnectAttempt++
                val targetId = lastDesiredDeviceId

                // Phase 1: Quick direct connect on initial retries (short RF glitch)
                if (targetId != null && reconnectAttempt <= 2) {
                    try {
                        Log.i(TAG, "Direct auto-reconnect to $targetId (attempt #$reconnectAttempt)")
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Retry #$reconnectAttempt)")
                        api.connectToDevice(targetId)
                    } catch (se: SecurityException) {
                        Log.w(TAG, "Auto-reconnect blocked by missing BT permission: ${se.message}")
                        _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to reconnect Polar H10.")
                        return@launch
                    } catch (e: Exception) {
                        Log.w(TAG, "Direct auto-reconnect failed safely: ${e.message}")
                    }
                    delay(3500L)
                    if (userInitiatedDisconnect || connectedDeviceId != null) break
                }

                // Phase 2: Active BLE rescanning for H10 returning in range
                Log.i(TAG, "Starting active BLE rescan cycle #$reconnectAttempt for Polar H10...")
                _connectionState.value = BleConnectionState.Scanning
                var foundMatch = false
                try {
                    scanDisposable?.dispose()
                } catch (_: Exception) {
                }

                try {
                    scanDisposable = api.searchForDevice()
                        .subscribeOn(Schedulers.io())
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(
                            { deviceInfo ->
                                val matchesTarget = targetId != null && deviceInfo.deviceId.equals(targetId, ignoreCase = true)
                                val isPolar = deviceInfo.name.contains("Polar", ignoreCase = true) ||
                                    deviceInfo.name.contains("H10", ignoreCase = true)
                                if ((matchesTarget || isPolar) && !foundMatch && !userInitiatedDisconnect) {
                                    foundMatch = true
                                    Log.i(TAG, "H10 back in signal during rescan: ${deviceInfo.name} [${deviceInfo.deviceId}]")
                                    connect(deviceInfo.deviceId, deviceInfo.name.ifEmpty { connectedDeviceName })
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

                // Wait up to 9s per scan window checking frequently if connected
                var waitedMs = 0L
                while (waitedMs < 9000L && !userInitiatedDisconnect && connectedDeviceId == null && !foundMatch) {
                    delay(500L)
                    waitedMs += 500L
                }

                if (!foundMatch && connectedDeviceId == null) {
                    try {
                        scanDisposable?.dispose()
                    } catch (_: Exception) {
                    }
                    scanDisposable = null
                }

                if (userInitiatedDisconnect || connectedDeviceId != null) break

                // Trigger native BLE fallback occasionally if SDK discovery isn't seeing anything
                if (reconnectAttempt % 2 == 0) {
                    onSdkDiscoveryFallbackNeeded?.invoke()
                }

                delay(1500L)
            }
        }
    }

    private fun startStreamWatchdog(deviceId: String) {
        streamWatchdogJob?.cancel()
        streamWatchdogJob = scope.launch {
            var retriedStream = false
            while (!userInitiatedDisconnect && connectedDeviceId == deviceId) {
                delay(4000L)
                val now = System.currentTimeMillis()
                val stalledNoInitialData = lastEcgSampleWallMs == 0L && (now - connectedWallMs) > 10000L
                val stalledMidStream = lastEcgSampleWallMs > 0L && (now - lastEcgSampleWallMs) > 12000L
                if (stalledNoInitialData || stalledMidStream) {
                    if (!retriedStream) {
                        retriedStream = true
                        Log.w(TAG, "ECG stream silent for >10s on $deviceId; restarting ECG stream...")
                        startEcgStreaming(deviceId)
                        connectedWallMs = now
                    } else {
                        Log.w(TAG, "ECG stream stalled after retry; forcing disconnect + rescan for $deviceId")
                        try {
                            api.disconnectFromDevice(deviceId)
                        } catch (_: Exception) {
                        }
                        connectedDeviceId = null
                        stopEcgStreaming()
                        _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Rescanning)")
                        startAutoReconnectWatchdog()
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
        reconnectAttempt = 0
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        try {
            scanDisposable?.dispose()
        } catch (_: Exception) {
        }
        _connectionState.value = BleConnectionState.Scanning
        val found = ArrayList<PolarDeviceInfo>()

        try {
            scanDisposable = api.searchForDevice()
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                    { deviceInfo ->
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
                    },
                    { error ->
                        Log.e(TAG, "Polar BLE scan failed: ${error.localizedMessage}", error)
                        _connectionState.value = BleConnectionState.Error("Scan failed: ${error.localizedMessage ?: "Check Bluetooth"}")
                        onSdkDiscoveryFallbackNeeded?.invoke()
                        if (autoRetryOnTimeout && !userInitiatedDisconnect) {
                            startAutoReconnectWatchdog()
                        }
                    }
                )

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
        } catch (se: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission for scan: ${se.message}")
            _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
        } catch (e: Exception) {
            Log.e(TAG, "Exception starting Polar discovery: ${e.message}", e)
            _connectionState.value = BleConnectionState.Error("BLE error: ${e.localizedMessage ?: "Unable to scan"}")
            onSdkDiscoveryFallbackNeeded?.invoke()
        }
    }

    private fun stopDiscoveryInternal(keepReconnect: Boolean) {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        try {
            scanDisposable?.dispose()
        } catch (_: Exception) {
        }
        scanDisposable = null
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
        reconnectJob?.cancel()
        try {
            stopDiscoveryInternal(keepReconnect = true)
            connectedDeviceId = deviceId
            connectedDeviceName = deviceName
            rememberDesiredDevice(deviceId, deviceName)
            _connectionState.value = BleConnectionState.Connecting(deviceName)
            api.connectToDevice(deviceId)
        } catch (se: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission for connect: ${se.message}")
            _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect to Polar device $deviceId", e)
            connectedDeviceId = null
            _connectionState.value = BleConnectionState.Connecting("$deviceName (Retrying)")
            startAutoReconnectWatchdog()
        }
    }

    fun disconnect() {
        userInitiatedDisconnect = true
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        streamWatchdogJob?.cancel()
        stopDiscoveryInternal(keepReconnect = false)
        val deviceId = connectedDeviceId
        stopEcgStreaming()
        stopAccStreaming()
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

    private fun syncDeviceClockSafely(deviceId: String) {
        try {
            val d = api.setLocalTime(deviceId, Calendar.getInstance())
                .subscribeOn(Schedulers.io())
                .subscribe(
                    { Log.i(TAG, "Synchronized Polar H10 hardware clock for $deviceId") },
                    { err -> Log.w(TAG, "setLocalTime unavailable on $deviceId (will anchor clock offset): ${err.localizedMessage}") }
                )
            disposables.add(d)
        } catch (e: Exception) {
            Log.w(TAG, "setLocalTime skipped safely: ${e.message}")
        }
    }

    /**
     * Requests Polar H10 ECG stream settings and starts 130 Hz microvolt stream.
     */
    fun startEcgStreaming(deviceId: String) {
        try {
            ecgDisposable?.dispose()
        } catch (_: Exception) {
        }

        try {
            val disposable = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
                .subscribeOn(Schedulers.io())
                .observeOn(Schedulers.computation())
                .flatMapPublisher { sensorSetting ->
                    Log.i(TAG, "Starting ECG stream with settings: ${sensorSetting.settings}")
                    api.startEcgStreaming(deviceId, sensorSetting)
                }
                .subscribe(
                    { polarEcgData ->
                        handlePolarEcgData(polarEcgData)
                    },
                    { error ->
                        Log.e(TAG, "Polar ECG streaming error: ${error.localizedMessage}", error)
                        startEcgWithDefaultSettings(deviceId)
                    }
                )

            ecgDisposable = disposable
            disposables.add(disposable)
        } catch (e: Exception) {
            Log.e(TAG, "startEcgStreaming threw exception, trying defaults: ${e.message}", e)
            startEcgWithDefaultSettings(deviceId)
        }
    }

    private fun startEcgWithDefaultSettings(deviceId: String) {
        try {
            val defaultSetting = PolarSensorSetting(buildDefaultEcgSettingsMap())

            val disposable = api.startEcgStreaming(deviceId, defaultSetting)
                .subscribeOn(Schedulers.io())
                .observeOn(Schedulers.computation())
                .subscribe(
                    { polarEcgData ->
                        handlePolarEcgData(polarEcgData)
                    },
                    { error ->
                        Log.e(TAG, "Fallback ECG streaming failed: ${error.localizedMessage}", error)
                    }
                )
            ecgDisposable = disposable
            disposables.add(disposable)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ECG stream with default settings", e)
        }
    }

    /**
     * Starts real Polar H10 accelerometer streaming (defaulting to 50 Hz / 16-bit / +-8g
     * to minimize BLE contention alongside 130 Hz ECG).
     */
    fun startAccStreaming(deviceId: String) {
        try {
            accDisposable?.dispose()
        } catch (_: Exception) {
        }

        try {
            val disposable = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
                .subscribeOn(Schedulers.io())
                .observeOn(Schedulers.computation())
                .flatMapPublisher { available ->
                    val chosen = selectConservativeAccSetting(available)
                    Log.i(TAG, "Starting ACC stream with settings: ${chosen.settings}")
                    api.startAccStreaming(deviceId, chosen)
                }
                .subscribe(
                    { accData -> handlePolarAccData(accData) },
                    { error ->
                        Log.w(TAG, "Polar ACC streaming unavailable: ${error.localizedMessage}")
                    }
                )
            accDisposable = disposable
            disposables.add(disposable)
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

    private fun handlePolarAccData(data: PolarAccelerometerData) {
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
        try {
            accDisposable?.dispose()
        } catch (_: Exception) {
        }
        accDisposable = null
    }

    private fun handlePolarEcgData(polarEcgData: com.polar.sdk.api.model.PolarEcgData) {
        try {
            val samples = polarEcgData.samples
            if (samples.isEmpty()) return

            val arrivalWallMs = System.currentTimeMillis()
            lastEcgSampleWallMs = arrivalWallMs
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
        try {
            ecgDisposable?.dispose()
        } catch (_: Exception) {
        }
        ecgDisposable = null
        val cur = _connectionState.value
        if (cur is BleConnectionState.Connected && cur.isStreaming) {
            _connectionState.value = cur.copy(isStreaming = false)
        }
    }

    fun cleanup() {
        userInitiatedDisconnect = true
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        streamWatchdogJob?.cancel()
        stopDiscoveryInternal(keepReconnect = false)
        stopEcgStreaming()
        stopAccStreaming()
        disposables.clear()
        try {
            api.cleanup()
            api.shutDown()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "PolarBleSdkWrapper"

        internal fun buildDefaultEcgSettingsMap(): Map<PolarSensorSetting.SettingType, Int> = mapOf(
            PolarSensorSetting.SettingType.SAMPLE_RATE to 130,
            PolarSensorSetting.SettingType.RESOLUTION to 14,
            PolarSensorSetting.SettingType.CHANNELS to 1
        )
    }
}
