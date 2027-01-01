package com.example.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.util.Log
import com.example.dsp.EcgFilter
import com.example.model.EcgSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.UUID

sealed class BleConnectionState {
    object Disconnected : BleConnectionState()
    object Scanning : BleConnectionState()
    data class Connecting(val deviceName: String) : BleConnectionState()
    data class Connected(val deviceName: String, val isStreaming: Boolean = false) : BleConnectionState()
    data class Error(val message: String) : BleConnectionState()
}

/**
 * Robust Bluetooth Low Energy Manager for Polar H10 heart rate & ECG sensor.
 * Implements the official Polar Measurement Data (PMD) protocol:
 * - PMD Service: FB005C80-02E7-F387-1CAD-8ACD2D8DF0C8
 * - PMD Control Point: FB005C81-02E7-F387-1CAD-8ACD2D8DF0C8
 * - PMD Data: FB005C82-02E7-F387-1CAD-8ACD2D8DF0C8
 * - Standard GATT HR Service & Battery Service
 * - Enforces MTU negotiation (512 bytes) and serialized GATT command queuing
 * - Accurately unpacks 24-bit signed little-endian microvolt ECG samples at 130 Hz.
 */
class PolarH10BleManager(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "PolarH10BleManager coroutine caught safely: ${t.message}", t)
    })

    private val _connectionState = MutableStateFlow<BleConnectionState>(BleConnectionState.Disconnected)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _batteryLevel = MutableStateFlow(0)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    private val _currentHeartRate = MutableStateFlow(0)
    val currentHeartRate: StateFlow<Int> = _currentHeartRate.asStateFlow()

    private val _skinContactStatus = MutableStateFlow<Boolean?>(null)
    val skinContactStatus: StateFlow<Boolean?> = _skinContactStatus.asStateFlow()

    private val _liveSampleFlow = MutableSharedFlow<EcgSample>(
        replay = 100,
        extraBufferCapacity = 8192,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val liveSampleFlow: SharedFlow<EcgSample> = _liveSampleFlow.asSharedFlow()

    private val _availableDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val availableDevices: StateFlow<List<BluetoothDevice>> = _availableDevices.asStateFlow()

    @Volatile
    private var bluetoothGatt: BluetoothGatt? = null
    private var connectedDeviceName: String = "Polar H10"
    @Volatile
    private var lastTargetAddress: String? = null
    @Volatile
    private var userInitiatedDisconnect: Boolean = false
    @Volatile
    private var keepRescanningWhenMissing: Boolean = true
    @Volatile
    private var pmdStartRetryCount: Int = 0
    @Volatile
    private var firstEcgSampleSeenThisConnection: Boolean = false
    private val connectionGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var scanWatchdogJob: Job? = null
    private var reconnectWatchdogJob: Job? = null
    private var connectSettleJob: Job? = null
    private var pmdRetryJob: Job? = null
    private var gattCloseFallbackJob: Job? = null
    private var mtuFallbackJob: Job? = null
    @Volatile
    private var lastDisconnectWallMs: Long = 0L
    private val liveFilter = EcgFilter.LiveFilter(fs = 130f, hpCutoffHz = 0.5f, lpCutoffHz = 40f)
    private val ecgClockAligner = PolarTimestampConverter.ClockAligner()
    @Volatile
    private var prevPmdFrameLastTsNs: Long? = null

    // Serialized GATT operation queue to prevent Android GATT dropping parallel requests
    private val gattQueue = ArrayDeque<() -> Unit>()
    private var isGattBusy = false

    companion object {
        private const val TAG = "PolarH10Ble"

        // Standard Bluetooth SIG UUIDs
        val HR_SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL_CHAR: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Official Polar PMD Service UUIDs
        val PMD_SERVICE_UUID: UUID = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
        val PMD_CONTROL_CHAR: UUID = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
        val PMD_DATA_CHAR: UUID = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private var currentScanCallback: ScanCallback? = null

    @SuppressLint("MissingPermission")
    fun startScan(autoRescan: Boolean = true) {
        userInitiatedDisconnect = false
        keepRescanningWhenMissing = autoRescan
        val scanGen = connectionGeneration.incrementAndGet()
        reconnectWatchdogJob?.cancel()
        scanWatchdogJob?.cancel()
        connectSettleJob?.cancel()
        pmdRetryJob?.cancel()

        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            _connectionState.value = BleConnectionState.Error("Bluetooth is disabled. Please turn on Bluetooth to connect Polar H10.")
            return
        }

        try {
            val scanner = bluetoothAdapter.bluetoothLeScanner
            if (scanner == null) {
                _connectionState.value = BleConnectionState.Error("BLE scanner unavailable on this device.")
                return
            }

            currentScanCallback?.let { oldCb ->
                try {
                    scanner.stopScan(oldCb)
                } catch (_: Exception) {
                }
            }

            _connectionState.value = BleConnectionState.Scanning
            val foundList = ArrayList<BluetoothDevice>()

            val scanCallback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    if (connectionGeneration.get() != scanGen || userInitiatedDisconnect) return
                    result?.device?.let { device ->
                        val name = try { device.name ?: "" } catch (_: SecurityException) { "" }
                        val matchesLast = lastTargetAddress != null && device.address.equals(lastTargetAddress, ignoreCase = true)
                        if (matchesLast || name.contains("Polar", ignoreCase = true) || name.contains("H10", ignoreCase = true)) {
                            if (!foundList.any { it.address == device.address }) {
                                foundList.add(device)
                                _availableDevices.value = ArrayList(foundList)
                                scanWatchdogJob?.cancel()
                                try {
                                    scanner.stopScan(this)
                                } catch (_: Exception) {
                                }
                                if (currentScanCallback === this) {
                                    currentScanCallback = null
                                }
                                // Brief settle delay after stopping scanner improves GATT connect reliability
                                connectSettleJob?.cancel()
                                connectSettleJob = scope.launch {
                                    kotlinx.coroutines.delay(250L)
                                    if (connectionGeneration.get() == scanGen && !userInitiatedDisconnect) {
                                        connectDevice(device)
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    Log.w(TAG, "Native BLE scan failed with code $errorCode")
                    if (keepRescanningWhenMissing && !userInitiatedDisconnect) {
                        scheduleRescanCycle(delayMs = 3000L)
                    } else {
                        _connectionState.value = BleConnectionState.Error("BLE scan failed with code $errorCode")
                    }
                }
            }

            currentScanCallback = scanCallback
            scanner.startScan(scanCallback)

            // Cycle scan every 12s: if nothing found yet and autoRescan is active, pause briefly and rescan for H10 returning in range
            scanWatchdogJob = scope.launch {
                kotlinx.coroutines.delay(12000L)
                try {
                    scanner.stopScan(scanCallback)
                } catch (_: Exception) {
                }
                if (currentScanCallback === scanCallback) {
                    currentScanCallback = null
                }
                if (_connectionState.value is BleConnectionState.Scanning && !userInitiatedDisconnect) {
                    if (keepRescanningWhenMissing) {
                        scheduleRescanCycle(delayMs = 2000L)
                    } else {
                        _connectionState.value = BleConnectionState.Error("No Polar H10 device found. Ensure sensor is on your chest and moisten electrodes.")
                    }
                }
            }
        } catch (se: SecurityException) {
            _connectionState.value = BleConnectionState.Error("Bluetooth permissions required to scan for Polar H10.")
        } catch (e: Exception) {
            _connectionState.value = BleConnectionState.Error("BLE scan exception: ${e.localizedMessage}")
        }
    }

    private fun scheduleRescanCycle(delayMs: Long = 2000L) {
        if (userInitiatedDisconnect || !keepRescanningWhenMissing) return
        if (reconnectWatchdogJob?.isActive == true) return
        reconnectWatchdogJob = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (!userInitiatedDisconnect && bluetoothGatt == null) {
                startScan(autoRescan = true)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectDevice(device: BluetoothDevice) {
        userInitiatedDisconnect = false
        connectionGeneration.incrementAndGet()
        reconnectWatchdogJob?.cancel()
        scanWatchdogJob?.cancel()
        pmdRetryJob?.cancel()
        gattCloseFallbackJob?.cancel()
        mtuFallbackJob?.cancel()
        pmdStartRetryCount = 0
        firstEcgSampleSeenThisConnection = false
        val connectGen = connectionGeneration.get()
        try {
            val name = try { device.name ?: "Polar H10" } catch (_: SecurityException) { "Polar H10" }
            connectedDeviceName = name
            lastTargetAddress = device.address
            _connectionState.value = BleConnectionState.Connecting(name)
            clearGattQueue()
            val oldGatt = bluetoothGatt
            bluetoothGatt = null
            if (oldGatt != null) {
                try {
                    oldGatt.disconnect()
                    oldGatt.close()
                } catch (_: Exception) {
                }
                lastDisconnectWallMs = System.currentTimeMillis()
            }
            val elapsedSinceDisconnect = System.currentTimeMillis() - lastDisconnectWallMs
            if (lastDisconnectWallMs > 0L && elapsedSinceDisconnect in 0 until 350L) {
                val waitMs = 350L - elapsedSinceDisconnect
                connectSettleJob?.cancel()
                connectSettleJob = scope.launch {
                    kotlinx.coroutines.delay(waitMs)
                    if (connectionGeneration.get() == connectGen && !userInitiatedDisconnect) {
                        openGattSafely(device)
                    }
                }
            } else {
                openGattSafely(device)
            }
        } catch (se: SecurityException) {
            _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
        } catch (e: Exception) {
            _connectionState.value = BleConnectionState.Error("BLE connection error: ${e.localizedMessage}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openGattSafely(device: BluetoothDevice) {
        try {
            BleDiagnosticsLog.append("GATT", "connectGatt(${device.address}, TRANSPORT_LE)")
            val gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                Log.e(TAG, "connectGatt returned null for ${device.address}")
                BleDiagnosticsLog.append("GATT-ERR", "connectGatt returned null for ${device.address}")
                _connectionState.value = BleConnectionState.Error("Unable to open BLE GATT connection.")
            } else {
                bluetoothGatt = gatt
            }
        } catch (se: SecurityException) {
            BleDiagnosticsLog.append("GATT-ERR", "connectGatt SecurityException: ${se.message}")
            _connectionState.value = BleConnectionState.Error("Bluetooth Connect permission required.")
        } catch (e: Exception) {
            BleDiagnosticsLog.append("GATT-ERR", "connectGatt exception: ${e.message}")
            _connectionState.value = BleConnectionState.Error("BLE connection error: ${e.localizedMessage}")
        }
    }

    @Synchronized
    private fun clearGattQueue() {
        gattQueue.clear()
        isGattBusy = false
    }

    @Synchronized
    private fun enqueueGattOp(op: () -> Unit) {
        gattQueue.add(op)
        if (!isGattBusy) {
            processNextGattOp()
        }
    }

    @Synchronized
    private fun processNextGattOp() {
        val next = gattQueue.poll()
        if (next != null) {
            isGattBusy = true
            try {
                next()
            } catch (e: Exception) {
                Log.e(TAG, "Error executing GATT operation", e)
                onGattOpCompleted()
            }
        } else {
            isGattBusy = false
        }
    }

    private fun onGattOpCompleted() {
        synchronized(this) {
            isGattBusy = false
            processNextGattOp()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (gatt != null && gatt !== bluetoothGatt) {
                Log.d(TAG, "Ignoring stale GATT callback (newState=$newState, status=$status)")
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    try { gatt.close() } catch (_: Exception) {}
                }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && gatt != null) {
                Log.d(TAG, "Connected to Polar GATT server. Requesting MTU = 512...")
                BleDiagnosticsLog.append("GATT", "STATE_CONNECTED status=$status -> requestMtu(512)")
                reconnectWatchdogJob?.cancel()
                gattCloseFallbackJob?.cancel()
                pmdStartRetryCount = 0
                firstEcgSampleSeenThisConnection = false
                _connectionState.value = BleConnectionState.Connected(connectedDeviceName, isStreaming = false)
                // PMD ECG packets are large (~229 bytes). MTU negotiation is required.
                val mtuRequested = gatt.requestMtu(512)
                if (!mtuRequested) {
                    Log.w(TAG, "requestMtu returned false, proceeding directly to service discovery")
                    BleDiagnosticsLog.append("GATT", "requestMtu returned false -> discoverServices()")
                    gatt.discoverServices()
                } else {
                    val gen = connectionGeneration.get()
                    mtuFallbackJob?.cancel()
                    mtuFallbackJob = scope.launch {
                        kotlinx.coroutines.delay(3000L)
                        if (connectionGeneration.get() == gen &&
                            bluetoothGatt === gatt &&
                            !userInitiatedDisconnect
                        ) {
                            Log.w(TAG, "onMtuChanged timed out; falling back directly to discoverServices()")
                            BleDiagnosticsLog.append("GATT", "onMtuChanged timeout -> discoverServices()")
                            try { gatt.discoverServices() } catch (_: Exception) {}
                        }
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "Disconnected from Polar GATT server (status=$status, userInitiated=$userInitiatedDisconnect, keepRescan=$keepRescanningWhenMissing).")
                BleDiagnosticsLog.append("GATT", "STATE_DISCONNECTED status=$status userInit=$userInitiatedDisconnect keepRescan=$keepRescanningWhenMissing")
                lastDisconnectWallMs = System.currentTimeMillis()
                gattCloseFallbackJob?.cancel()
                mtuFallbackJob?.cancel()
                pmdRetryJob?.cancel()
                clearGattQueue()
                try {
                    gatt?.close()
                } catch (_: Exception) {
                }
                bluetoothGatt = null
                _currentHeartRate.value = 0
                _batteryLevel.value = 0
                _skinContactStatus.value = null
                firstEcgSampleSeenThisConnection = false
                pmdStartRetryCount = 0
                liveFilter.reset()
                ecgClockAligner.reset()
                prevPmdFrameLastTsNs = null
                if (!userInitiatedDisconnect && keepRescanningWhenMissing) {
                    _connectionState.value = BleConnectionState.Connecting("$connectedDeviceName (Reconnecting)")
                    scheduleRescanCycle(delayMs = 1500L)
                } else {
                    _connectionState.value = BleConnectionState.Disconnected
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            if (gatt != null && gatt !== bluetoothGatt) return
            mtuFallbackJob?.cancel()
            Log.d(TAG, "BLE MTU negotiation completed: mtu=$mtu, status=$status. Discovering services...")
            BleDiagnosticsLog.append("GATT", "onMtuChanged mtu=$mtu status=$status")
            gatt?.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt != null && gatt !== bluetoothGatt) return
            mtuFallbackJob?.cancel()
            if (status != BluetoothGatt.GATT_SUCCESS || gatt == null) {
                Log.e(TAG, "Service discovery failed with status $status")
                BleDiagnosticsLog.append("GATT-ERR", "onServicesDiscovered failed status=$status -> closing GATT")
                try { gatt?.disconnect() } catch (_: Exception) {}
                return
            }
            Log.d(TAG, "Services discovered. Initializing Polar PMD & Standard services...")
            BleDiagnosticsLog.append("GATT", "onServicesDiscovered OK (${gatt.services.size} services)")
            setupPolarGattPipeline(gatt)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            if (gatt != null && gatt !== bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Descriptor write failed: ${descriptor?.uuid} status=$status")
            } else {
                Log.d(TAG, "Descriptor write finished: ${descriptor?.uuid}")
            }
            onGattOpCompleted()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            if (gatt != null && gatt !== bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Characteristic write failed: ${characteristic?.uuid} status=$status")
            } else {
                Log.d(TAG, "Characteristic write finished: ${characteristic?.uuid}")
            }
            onGattOpCompleted()
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            if (gatt != null && gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic != null) {
                val value = characteristic.value ?: ByteArray(0)
                handleCharacteristicRead(characteristic.uuid, value)
            }
            onGattOpCompleted()
        }

        // For Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicChanged(characteristic.uuid, value)
        }

        // For Android < 13
        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?
        ) {
            if (characteristic != null) {
                val value = characteristic.value ?: return
                handleCharacteristicChanged(characteristic.uuid, value)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupPolarGattPipeline(gatt: BluetoothGatt) {
        val pmdService = gatt.getService(PMD_SERVICE_UUID)
        val pmdControlChar = pmdService?.getCharacteristic(PMD_CONTROL_CHAR)
        val pmdDataChar = pmdService?.getCharacteristic(PMD_DATA_CHAR)

        val hrService = gatt.getService(HR_SERVICE_UUID)
        val hrChar = hrService?.getCharacteristic(HR_MEASUREMENT_CHAR)

        val batService = gatt.getService(BATTERY_SERVICE_UUID)
        val batChar = batService?.getCharacteristic(BATTERY_LEVEL_CHAR)

        if (pmdService == null || pmdControlChar == null || pmdDataChar == null) {
            Log.w(TAG, "Polar PMD service/chars missing (stale GATT cache?); disconnecting cleanly")
            BleDiagnosticsLog.append("GATT-ERR", "PMD service missing (pmd=${pmdService != null}, hr=${hrService != null}, bat=${batService != null})")
            try { gatt.disconnect() } catch (_: Exception) {}
            return
        }

        // 1. Enable Indications/Notifications on PMD Control Point (for start/stop ACK responses)
        if (pmdControlChar != null) {
            enqueueGattOp {
                gatt.setCharacteristicNotification(pmdControlChar, true)
                val descriptor = pmdControlChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (!writeDescriptorVal(gatt, descriptor, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)) {
                        Log.w(TAG, "Failed to initiate PMD CP CCCD write; advancing queue")
                        onGattOpCompleted()
                    }
                } else {
                    onGattOpCompleted()
                }
            }
        }

        // 2. Enable Notifications on PMD Data Characteristic
        if (pmdDataChar != null) {
            enqueueGattOp {
                gatt.setCharacteristicNotification(pmdDataChar, true)
                val descriptor = pmdDataChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (!writeDescriptorVal(gatt, descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                        Log.w(TAG, "Failed to initiate PMD Data CCCD write; advancing queue")
                        onGattOpCompleted()
                    }
                } else {
                    onGattOpCompleted()
                }
            }
        }

        // 3. Write Start ECG Measurement Command to PMD Control Point
        // Opcode: 0x02 (START_MEASUREMENT)
        // Type: 0x00 (ECG)
        // Setting 0: 0x00 (Sample Rate), count=1, 130 Hz (0x82, 0x00)
        // Setting 1: 0x01 (Resolution), count=1, 14-bit (0x0E, 0x00)
        if (pmdControlChar != null) {
            enqueueGattOp {
                val startEcgCmd = byteArrayOf(
                    0x02, 0x00, 0x00, 0x01, 0x82.toByte(), 0x00, 0x01, 0x01, 0x0E, 0x00
                )
                if (!writeCharacteristicVal(gatt, pmdControlChar, startEcgCmd)) {
                    Log.w(TAG, "Failed to initiate START ECG write; advancing queue")
                    onGattOpCompleted()
                }
            }
        }

        // 4. Enable Notifications on Standard Heart Rate Service
        if (hrChar != null) {
            enqueueGattOp {
                gatt.setCharacteristicNotification(hrChar, true)
                val descriptor = hrChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (!writeDescriptorVal(gatt, descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                        Log.w(TAG, "Failed to initiate HR CCCD write; advancing queue")
                        onGattOpCompleted()
                    }
                } else {
                    onGattOpCompleted()
                }
            }
        }

        // 5. Read Battery Level
        if (batChar != null) {
            enqueueGattOp {
                if (!gatt.readCharacteristic(batChar)) {
                    Log.w(TAG, "Failed to initiate battery read; advancing queue")
                    onGattOpCompleted()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorVal(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeDescriptor exception: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicVal(gatt: BluetoothGatt, char: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = value
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeCharacteristic exception: ${e.message}")
            false
        }
    }

    private fun handleCharacteristicRead(uuid: UUID, value: ByteArray) {
        if (uuid == BATTERY_LEVEL_CHAR && value.isNotEmpty()) {
            _batteryLevel.value = value[0].toInt() and 0xFF
        }
    }

    private fun handleCharacteristicChanged(uuid: UUID, value: ByteArray) {
        when (uuid) {
            PMD_DATA_CHAR -> parsePmdEcgData(value)
            HR_MEASUREMENT_CHAR -> parseHeartRateData(value)
            PMD_CONTROL_CHAR -> parsePmdControlPointResponse(value)
        }
    }

    private fun parsePmdControlPointResponse(data: ByteArray) {
        // PMD Control Point Response format:
        // Byte 0: 0xF0 (Response Code)
        // Byte 1: Opcode of request (0x02 = START_MEASUREMENT)
        // Byte 2: Status (0x00 = SUCCESS, 0x06 = ERROR_ALREADY_IN_STATE)
        if (data.size >= 3 && (data[0].toInt() and 0xFF) == 0xF0) {
            val reqOpcode = data[1].toInt() and 0xFF
            val status = data[2].toInt() and 0xFF
            if (reqOpcode == 0x02) {
                BleDiagnosticsLog.append("PMD-CP", "START_ECG response status=$status")
                when (status) {
                    0 -> {
                        Log.i(TAG, "Polar H10 PMD ECG stream confirmed active by sensor.")
                        pmdStartRetryCount = 0
                        val cur = _connectionState.value
                        if (cur is BleConnectionState.Connected) {
                            _connectionState.value = cur.copy(isStreaming = true)
                        }
                    }
                    6 -> {
                        // Already streaming (e.g., lingering state from prior launch or Dual-BLE)
                        Log.i(TAG, "Polar H10 reported PMD ECG already in active state; checking for live frames")
                        if (!firstEcgSampleSeenThisConnection && pmdStartRetryCount < 2 && !userInitiatedDisconnect) {
                            val retryNum = ++pmdStartRetryCount
                            val targetGatt = bluetoothGatt ?: return
                            val gen = connectionGeneration.get()
                            pmdRetryJob?.cancel()
                            pmdRetryJob = scope.launch {
                                kotlinx.coroutines.delay(1500L)
                                if (firstEcgSampleSeenThisConnection ||
                                    connectionGeneration.get() != gen ||
                                    bluetoothGatt !== targetGatt ||
                                    userInitiatedDisconnect
                                ) return@launch
                                Log.w(TAG, "No ECG frames arrived after ALREADY_IN_STATE; stopping stale stream and restarting (retry=$retryNum)")
                                sendStopThenStartEcg(targetGatt, gen)
                            }
                        }
                    }
                    else -> {
                        Log.w(TAG, "Polar H10 rejected ECG start command with status=$status (retry=$pmdStartRetryCount)")
                        if (pmdStartRetryCount < 2 && !userInitiatedDisconnect) {
                            val retryNum = ++pmdStartRetryCount
                            val targetGatt = bluetoothGatt ?: return
                            val gen = connectionGeneration.get()
                            pmdRetryJob?.cancel()
                            pmdRetryJob = scope.launch {
                                kotlinx.coroutines.delay(1500L * retryNum)
                                if (connectionGeneration.get() == gen &&
                                    bluetoothGatt === targetGatt &&
                                    !userInitiatedDisconnect
                                ) {
                                    sendStopThenStartEcg(targetGatt, gen)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendStopThenStartEcg(targetGatt: BluetoothGatt, expectedGen: Long) {
        val pmdControl = targetGatt
            .getService(PMD_SERVICE_UUID)
            ?.getCharacteristic(PMD_CONTROL_CHAR) ?: return
        enqueueGattOp {
            val stopEcgCmd = byteArrayOf(0x03, 0x00)
            if (!writeCharacteristicVal(targetGatt, pmdControl, stopEcgCmd)) {
                onGattOpCompleted()
            }
        }
        kotlinx.coroutines.delay(350L)
        if (connectionGeneration.get() != expectedGen ||
            bluetoothGatt !== targetGatt ||
            userInitiatedDisconnect
        ) return
        enqueueGattOp {
            val startEcgCmd = byteArrayOf(
                0x02, 0x00, 0x00, 0x01, 0x82.toByte(), 0x00, 0x01, 0x01, 0x0E, 0x00
            )
            if (!writeCharacteristicVal(targetGatt, pmdControl, startEcgCmd)) {
                onGattOpCompleted()
            }
        }
    }

    private fun parseHeartRateData(data: ByteArray) {
        if (data.isEmpty()) return
        val flags = data[0].toInt() and 0xFF
        val is16Bit = (flags and 0x01) != 0
        val contactBits = (flags shr 1) and 0x03
        _skinContactStatus.value = when (contactBits) {
            0x02 -> false // Supported, contact NOT detected
            0x03 -> true  // Supported, contact detected
            else -> null  // Sensor contact status not supported
        }
        val hr = if (is16Bit && data.size > 2) {
            (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
        } else if (data.size > 1) {
            data[1].toInt() and 0xFF
        } else 0
        _currentHeartRate.value = hr
    }

    /**
     * Parses official Polar PMD ECG packets:
     * - Byte 0: Measurement type (0x00 = ECG)
     * - Bytes 1-8: 64-bit uint timestamp in nanoseconds (little endian)
     * - Byte 9: Frame type (0x00 = uncompressed raw frame)
     * - Bytes 10+: Array of 3-byte signed 24-bit little-endian samples (microvolts µV)
     */
    private fun parsePmdEcgData(data: ByteArray) {
        if (data.size < 10) return
        if (data[0] != 0x00.toByte()) return // Ensure ECG data

        val sampleCount = (data.size - 10) / 3
        if (sampleCount <= 0) return

        firstEcgSampleSeenThisConnection = true
        pmdStartRetryCount = 0

        val arrivalWallMs = System.currentTimeMillis()
        val frameLastTsNs = PolarTimestampConverter.readLittleEndianUInt64(data, offset = 1)
        val sampleTimestampsNs = PolarTimestampConverter.reconstructPmdFrameSampleTimestampsNs(
            frameLastTsNs = frameLastTsNs,
            prevFrameLastTsNs = prevPmdFrameLastTsNs,
            sampleCount = sampleCount,
            nominalRateHz = 130.0
        )
        prevPmdFrameLastTsNs = frameLastTsNs

        val batch = ArrayList<EcgSample>(sampleCount)

        for (i in 0 until sampleCount) {
            val offset = 10 + i * 3
            val b0 = data[offset].toInt() and 0xFF
            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() // Sign-extended 8-bit to 32-bit int
            val rawMicrovolts = (b2 shl 16) or (b1 shl 8) or b0

            val uV = rawMicrovolts.toFloat()
            // Convert µV to mV (1000 µV = 1.0 mV) and pass through clinical filter
            val filteredMv = liveFilter.step(uV / 1000f)

            val sampleTimeMs = ecgClockAligner.toUnixMs(sampleTimestampsNs[i], arrivalWallMs)
            batch.add(EcgSample(sampleTimeMs, uV, filteredMv))
        }

        // Mark streaming state
        val curState = _connectionState.value
        if (curState is BleConnectionState.Connected && !curState.isStreaming) {
            _connectionState.value = curState.copy(isStreaming = true)
        }

        // Emit batch synchronously in chronological order to live subscribers
        for (sample in batch) {
            _liveSampleFlow.tryEmit(sample)
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        userInitiatedDisconnect = true
        keepRescanningWhenMissing = false
        lastDisconnectWallMs = System.currentTimeMillis()
        connectionGeneration.incrementAndGet()
        reconnectWatchdogJob?.cancel()
        scanWatchdogJob?.cancel()
        connectSettleJob?.cancel()
        pmdRetryJob?.cancel()
        mtuFallbackJob?.cancel()
        gattCloseFallbackJob?.cancel()
        stopScan()
        clearGattQueue()
        val gatt = bluetoothGatt
        if (gatt != null) {
            try {
                // Disconnect cleanly without synchronously closing before stack processes it
                // and without killing a potential shared Dual-BLE PMD session on another app.
                gatt.disconnect()
            } catch (_: Exception) {}
            gattCloseFallbackJob = scope.launch {
                kotlinx.coroutines.delay(500L)
                if (bluetoothGatt === gatt) {
                    try { gatt.close() } catch (_: Exception) {}
                    bluetoothGatt = null
                }
            }
        }
        _connectionState.value = BleConnectionState.Disconnected
        _currentHeartRate.value = 0
        _batteryLevel.value = 0
        _skinContactStatus.value = null
        firstEcgSampleSeenThisConnection = false
        pmdStartRetryCount = 0
        liveFilter.reset()
        ecgClockAligner.reset()
        prevPmdFrameLastTsNs = null
    }

    /**
     * Cancels any in-flight scan/connect attempt when the primary SDK driver takes ownership.
     */
    fun cancelForExternalDriver() {
        keepRescanningWhenMissing = false
        connectionGeneration.incrementAndGet()
        reconnectWatchdogJob?.cancel()
        scanWatchdogJob?.cancel()
        connectSettleJob?.cancel()
        pmdRetryJob?.cancel()
        mtuFallbackJob?.cancel()
        stopScan()
        if (bluetoothGatt != null && _connectionState.value !is BleConnectionState.Connected) {
            disconnect()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanWatchdogJob?.cancel()
        reconnectWatchdogJob?.cancel()
        connectSettleJob?.cancel()
        try {
            val scanner = bluetoothAdapter?.bluetoothLeScanner
            val cb = currentScanCallback
            if (cb != null) {
                scanner?.stopScan(cb)
            }
        } catch (_: Exception) {}
        currentScanCallback = null
        if (_connectionState.value is BleConnectionState.Scanning ||
            (_connectionState.value is BleConnectionState.Connecting && bluetoothGatt == null)
        ) {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    fun cleanup() {
        disconnect()
    }
}
