package com.example.ble

import java.util.concurrent.atomic.AtomicLong

/**
 * Result of evaluating an incoming BLE disconnect callback against the active connection session.
 */
data class DisconnectDecision(
    val shouldIgnore: Boolean,
    val shouldClearState: Boolean,
    val shouldReconnect: Boolean
)

/**
 * Thread-safe generation guard preventing stale BLE callbacks (late disconnects,
 * superseded stream errors, or post-manual-disconnect events) from looping or
 * wiping an active Polar H10 connection.
 */
class ConnectionSessionGuard {
    private val lock = Any()
    private val generationCounter = AtomicLong(0L)

    @Volatile
    var currentGeneration: Long = 0L
        private set

    @Volatile
    var userInitiatedDisconnect: Boolean = false
        private set

    @Volatile
    var pendingDeviceId: String? = null
        private set

    @Volatile
    var connectedDeviceId: String? = null
        private set

    @Volatile
    var connectedDeviceAddress: String? = null
        private set

    @Volatile
    var lastDisconnectWallMs: Long = 0L
        private set

    fun beginScan(): Long = synchronized(lock) {
        userInitiatedDisconnect = false
        pendingDeviceId = null
        connectedDeviceId = null
        connectedDeviceAddress = null
        val gen = generationCounter.incrementAndGet()
        currentGeneration = gen
        gen
    }

    fun beginConnect(deviceId: String): Long = synchronized(lock) {
        userInitiatedDisconnect = false
        pendingDeviceId = deviceId
        connectedDeviceId = null
        connectedDeviceAddress = null
        val gen = generationCounter.incrementAndGet()
        currentGeneration = gen
        gen
    }

    /**
     * Marks a device as truly connected (called only from deviceConnected callback).
     * Returns -1L if the connection arrived after an explicit user disconnect and should be closed.
     */
    fun onDeviceConnected(deviceId: String, address: String? = null): Long = synchronized(lock) {
        if (userInitiatedDisconnect) return -1L
        val normalizedAddress = address?.takeIf { it.isNotBlank() }
        val alreadySameConnected = connectedDeviceId != null &&
            (connectedDeviceId.equals(deviceId, ignoreCase = true) ||
                (normalizedAddress != null && connectedDeviceAddress.equals(normalizedAddress, ignoreCase = true)))
        connectedDeviceId = deviceId
        connectedDeviceAddress = normalizedAddress
        pendingDeviceId = null
        val gen = if (alreadySameConnected) currentGeneration else generationCounter.incrementAndGet()
        currentGeneration = gen
        gen
    }

    /**
     * Evaluates whether a disconnect callback belongs to the current session or is stale.
     */
    fun onDeviceDisconnected(
        deviceId: String,
        address: String? = null,
        callbackGeneration: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): DisconnectDecision = synchronized(lock) {
        if (callbackGeneration != null && callbackGeneration != currentGeneration) {
            return DisconnectDecision(shouldIgnore = true, shouldClearState = false, shouldReconnect = false)
        }

        val activeId = connectedDeviceId ?: pendingDeviceId
        val activeAddr = connectedDeviceAddress
        val matchesActive = activeId == null ||
            deviceId.isBlank() ||
            activeId.equals(deviceId, ignoreCase = true) ||
            (activeAddr != null && activeAddr.equals(deviceId, ignoreCase = true)) ||
            (!address.isNullOrBlank() && (
                activeId.equals(address, ignoreCase = true) ||
                    (activeAddr != null && activeAddr.equals(address, ignoreCase = true))
                ))

        if (!matchesActive) {
            return DisconnectDecision(shouldIgnore = true, shouldClearState = false, shouldReconnect = false)
        }

        connectedDeviceId = null
        connectedDeviceAddress = null
        pendingDeviceId = null
        lastDisconnectWallMs = nowMs
        currentGeneration = generationCounter.incrementAndGet()

        return if (userInitiatedDisconnect) {
            DisconnectDecision(shouldIgnore = false, shouldClearState = true, shouldReconnect = false)
        } else {
            DisconnectDecision(shouldIgnore = false, shouldClearState = true, shouldReconnect = true)
        }
    }

    fun beginUserDisconnect(nowMs: Long = System.currentTimeMillis()): String? = synchronized(lock) {
        val target = connectedDeviceId ?: pendingDeviceId
        userInitiatedDisconnect = true
        pendingDeviceId = null
        connectedDeviceId = null
        connectedDeviceAddress = null
        lastDisconnectWallMs = nowMs
        currentGeneration = generationCounter.incrementAndGet()
        target
    }

    fun clearPendingWithoutDisconnect(): Unit = synchronized(lock) {
        pendingDeviceId = null
    }

    fun isGenerationCurrent(gen: Long): Boolean = gen == currentGeneration

    fun matchesActiveDevice(identifier: String): Boolean = synchronized(lock) {
        if (userInitiatedDisconnect) return@synchronized false
        val id = connectedDeviceId ?: return@synchronized false
        if (identifier.isBlank()) return@synchronized true
        id.equals(identifier, ignoreCase = true) ||
            (connectedDeviceAddress != null && connectedDeviceAddress.equals(identifier, ignoreCase = true))
    }

    fun isConnectedTo(deviceId: String, gen: Long): Boolean = synchronized(lock) {
        !userInitiatedDisconnect &&
            gen == currentGeneration &&
            connectedDeviceId != null &&
            (connectedDeviceId.equals(deviceId, ignoreCase = true) ||
                (connectedDeviceAddress != null && connectedDeviceAddress.equals(deviceId, ignoreCase = true)))
    }

    fun requiredReconnectSettleDelayMs(
        nowMs: Long = System.currentTimeMillis(),
        minSettleMs: Long = DEFAULT_RECONNECT_SETTLE_MS
    ): Long = synchronized(lock) {
        if (lastDisconnectWallMs <= 0L) return 0L
        val elapsed = nowMs - lastDisconnectWallMs
        return if (elapsed in 0 until minSettleMs) minSettleMs - elapsed else 0L
    }

    companion object {
        // Android BLE + Polar H10 need ~2.5s after a GATT disconnect before the next
        // connect succeeds reliably; faster reconnect attempts trigger status 257/133 drops.
        const val DEFAULT_RECONNECT_SETTLE_MS = 2_500L
    }
}

enum class EcgWatchdogAction {
    NONE,
    RETRY_ECG_STREAM,
    RECONNECT_LINK
}

/**
 * Pure-Kotlin watchdog policy for Polar H10 PMD ECG streaming.
 * Tolerates slow PMD negotiation (especially on relaunch or when another app shares
 * the H10 via Dual BLE), retries ECG stream start with backoff before escalating,
 * and serializes ACC + clock sync strictly after the first real ECG frame arrives.
 */
class EcgStreamWatchdogPolicy(
    private val waitForFeatureMs: Long = WAIT_FOR_FEATURE_MS,
    private val noTelemetryReconnectMs: Long = NO_TELEMETRY_RECONNECT_MS,
    private val initialAfterReadyMs: Long = INITIAL_AFTER_READY_MS,
    private val midStreamSilenceMs: Long = MID_STREAM_SILENCE_MS,
    private val retryBackoffBaseMs: Long = RETRY_BACKOFF_BASE_MS,
    private val finalGraceAfterLastRetryMs: Long = FINAL_GRACE_AFTER_LAST_RETRY_MS,
    private val minTotalInitialWaitBeforeReconnectMs: Long = MIN_TOTAL_INITIAL_WAIT_MS,
    private val maxRestartAttempts: Int = MAX_RESTART_ATTEMPTS,
    private val accFallbackDelayMs: Long = ACC_FALLBACK_DELAY_MS
) {
    private var isConnected: Boolean = false
    private var connectedWallMs: Long = 0L
    private var ecgFeatureReadyWallMs: Long = 0L
    private var lastEcgSampleWallMs: Long = 0L
    private var lastRestartWallMs: Long = 0L
    private var restartAttempts: Int = 0

    var anyTelemetrySeen: Boolean = false
        private set
    var ecgFeatureReady: Boolean = false
        private set
    var accFeatureReady: Boolean = false
        private set
    var ecgStartInFlight: Boolean = false
        private set
    var firstSampleSeen: Boolean = false
        private set
    var accStarted: Boolean = false
        private set
    var clockSynced: Boolean = false
        private set

    fun onConnected(nowMs: Long) {
        isConnected = true
        connectedWallMs = nowMs
        anyTelemetrySeen = false
        ecgFeatureReady = false
        ecgFeatureReadyWallMs = 0L
        accFeatureReady = false
        ecgStartInFlight = false
        lastEcgSampleWallMs = 0L
        lastRestartWallMs = 0L
        restartAttempts = 0
        firstSampleSeen = false
        accStarted = false
        clockSynced = false
    }

    fun onTelemetryReceived(nowMs: Long) {
        if (!isConnected) return
        anyTelemetrySeen = true
    }

    fun onEcgFeatureReady(nowMs: Long) {
        anyTelemetrySeen = true
        if (!ecgFeatureReady) {
            ecgFeatureReady = true
            ecgFeatureReadyWallMs = nowMs
        }
    }

    fun onAccFeatureReady() {
        anyTelemetrySeen = true
        accFeatureReady = true
    }

    fun onEcgStartAttempted(nowMs: Long, isRetry: Boolean) {
        ecgStartInFlight = true
        lastRestartWallMs = nowMs
        if (isRetry) {
            restartAttempts++
        }
    }

    fun onEcgStartFailed(nowMs: Long) {
        ecgStartInFlight = false
        if (lastRestartWallMs == 0L) {
            lastRestartWallMs = nowMs
        }
    }

    fun onEcgSampleReceived(nowMs: Long) {
        anyTelemetrySeen = true
        firstSampleSeen = true
        lastEcgSampleWallMs = nowMs
        ecgStartInFlight = false
        restartAttempts = 0
    }

    fun markAccStarted() {
        accStarted = true
    }

    fun markClockSynced() {
        clockSynced = true
    }

    fun shouldStartAccNow(): Boolean = accFeatureReady && !accStarted && firstSampleSeen

    fun shouldSyncClockNow(): Boolean = firstSampleSeen && !clockSynced

    fun nextRetryDelayMs(attempt: Int = restartAttempts): Long {
        val shift = (attempt - 1).coerceIn(0, 4)
        return (2_000L * (1L shl shift)).coerceAtMost(15_000L)
    }

    fun evaluate(nowMs: Long): EcgWatchdogAction {
        if (!isConnected) return EcgWatchdogAction.NONE

        // Respect ongoing retry backoff window
        if (lastRestartWallMs > 0L && restartAttempts > 0) {
            val requiredCooldown = if (restartAttempts >= maxRestartAttempts) {
                finalGraceAfterLastRetryMs
            } else {
                retryBackoffBaseMs + (restartAttempts - 1) * 5_000L
            }
            if ((nowMs - lastRestartWallMs) < requiredCooldown) {
                return EcgWatchdogAction.NONE
            }
        }

        val elapsedSinceConnect = nowMs - connectedWallMs
        if (lastEcgSampleWallMs == 0L) {
            // Completely dead GATT link: connected with zero HR, battery, streaming features, or ECG
            if (!anyTelemetrySeen && !ecgFeatureReady && elapsedSinceConnect >= noTelemetryReconnectMs) {
                return EcgWatchdogAction.RECONNECT_LINK
            }

            // Initial ECG negotiation phase
            if (!ecgFeatureReady) {
                if (elapsedSinceConnect < waitForFeatureMs) {
                    return EcgWatchdogAction.NONE
                }
            } else {
                val elapsedSinceReady = if (ecgFeatureReadyWallMs > 0L) {
                    nowMs - ecgFeatureReadyWallMs
                } else {
                    elapsedSinceConnect
                }
                if (elapsedSinceReady < initialAfterReadyMs) {
                    return EcgWatchdogAction.NONE
                }
            }

            if (restartAttempts < maxRestartAttempts) {
                return EcgWatchdogAction.RETRY_ECG_STREAM
            }
            return if (elapsedSinceConnect >= minTotalInitialWaitBeforeReconnectMs) {
                EcgWatchdogAction.RECONNECT_LINK
            } else {
                EcgWatchdogAction.NONE
            }
        }

        // Mid-stream stall phase
        val silenceMs = nowMs - lastEcgSampleWallMs
        if (silenceMs < midStreamSilenceMs) {
            return EcgWatchdogAction.NONE
        }
        return if (restartAttempts < maxRestartAttempts) {
            EcgWatchdogAction.RETRY_ECG_STREAM
        } else {
            EcgWatchdogAction.RECONNECT_LINK
        }
    }

    companion object {
        const val WAIT_FOR_FEATURE_MS = 25_000L
        const val NO_TELEMETRY_RECONNECT_MS = 15_000L
        const val INITIAL_AFTER_READY_MS = 12_000L
        const val MID_STREAM_SILENCE_MS = 15_000L
        const val RETRY_BACKOFF_BASE_MS = 10_000L
        const val FINAL_GRACE_AFTER_LAST_RETRY_MS = 15_000L
        const val MIN_TOTAL_INITIAL_WAIT_MS = 45_000L
        const val MAX_RESTART_ATTEMPTS = 3
        const val ACC_FALLBACK_DELAY_MS = 12_000L
    }
}

/**
 * Enforces strict mutual exclusion between the primary Polar BLE SDK driver
 * and the native GATT fallback driver so both never compete for the Polar H10's
 * limited BLE connection slots.
 */
object BleDriverCoordinator {

    private fun isBusy(state: BleConnectionState): Boolean =
        state is BleConnectionState.Connected ||
            state is BleConnectionState.Connecting ||
            state is BleConnectionState.Scanning

    fun shouldLaunchNativeFallback(
        sdkState: BleConnectionState,
        nativeState: BleConnectionState
    ): Boolean = !isBusy(sdkState) && !isBusy(nativeState)

    fun shouldCancelNative(sdkState: BleConnectionState): Boolean =
        sdkState is BleConnectionState.Connected || sdkState is BleConnectionState.Connecting

    fun shouldCancelSdk(nativeState: BleConnectionState): Boolean =
        nativeState is BleConnectionState.Connected || nativeState is BleConnectionState.Connecting

    fun resolveConnectionState(
        sdkState: BleConnectionState,
        nativeState: BleConnectionState
    ): BleConnectionState = when {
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
}
