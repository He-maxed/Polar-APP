package com.example.ble

import kotlin.math.abs

/**
 * Converts Polar H10 hardware timestamps (unsigned 64-bit nanoseconds since
 * Polar epoch 2000-01-01T00:00:00Z UTC, as exposed by Polar BLE SDK 5.5.0
 * PolarEcgDataSample.timeStamp, PolarAccelerometerDataSample.timeStamp,
 * and raw PMD packet header bytes 1..8) into Unix epoch milliseconds.
 *
 * Inter-sample and inter-packet deltas are ALWAYS derived from the sensor's
 * hardware clock — never from phone arrival time.
 */
object PolarTimestampConverter {

    /** Milliseconds between Unix epoch (1970-01-01T00:00:00Z) and Polar epoch (2000-01-01T00:00:00Z). */
    const val POLAR_EPOCH_OFFSET_MS: Long = 946_684_800_000L

    /** Nanoseconds per millisecond. */
    const val NS_PER_MS: Long = 1_000_000L

    /** If sensor clock differs from phone clock by <= 24 h, treat it as synced (offset = 0). */
    const val MAX_SYNC_DRIFT_MS: Long = 24L * 60L * 60L * 1000L

    /**
     * Converts an unsigned 64-bit nanosecond timestamp from Polar epoch (2000-01-01 UTC)
     * into Unix epoch milliseconds (1970-01-01 UTC).
     */
    fun polarNsToUnixMs(polarNs: Long): Long {
        val polarMs = java.lang.Long.divideUnsigned(polarNs, NS_PER_MS)
        return polarMs + POLAR_EPOCH_OFFSET_MS
    }

    /**
     * Reads a little-endian unsigned 64-bit timestamp from a raw PMD packet header at [offset].
     */
    fun readLittleEndianUInt64(data: ByteArray, offset: Int = 1): Long {
        var result = 0L
        for (i in 0 until 8) {
            result = result or ((data[offset + i].toLong() and 0xFFL) shl (8 * i))
        }
        return result
    }

    /**
     * Reconstructs per-sample Polar nanosecond timestamps for a raw PMD frame whose header
     * timestamp ([frameLastTsNs]) marks the LAST sample in the frame (matching Polar SDK's
     * PmdTimeStampUtils).
     *
     * When [prevFrameLastTsNs] is present and the delta matches a contiguous frame
     * (no dropout gap), spacing is evenly interpolated from the hardware clock delta.
     * On the first frame or after a dropout gap, nominal [nominalRateHz] spacing is used
     * backwards from [frameLastTsNs] so the dropout gap between frames is preserved intact.
     */
    fun reconstructPmdFrameSampleTimestampsNs(
        frameLastTsNs: Long,
        prevFrameLastTsNs: Long?,
        sampleCount: Int,
        nominalRateHz: Double
    ): LongArray {
        if (sampleCount <= 0) return LongArray(0)
        val nominalStepNs = 1_000_000_000.0 / nominalRateHz.coerceAtLeast(1.0)
        val nominalFrameNs = nominalStepNs * sampleCount

        val useContiguousDelta = if (prevFrameLastTsNs != null && java.lang.Long.compareUnsigned(frameLastTsNs, prevFrameLastTsNs) > 0) {
            val deltaNs = (frameLastTsNs - prevFrameLastTsNs).toDouble()
            deltaNs in (nominalFrameNs * 0.5)..(nominalFrameNs * 1.5)
        } else {
            false
        }

        val out = LongArray(sampleCount)
        if (useContiguousDelta && prevFrameLastTsNs != null) {
            val deltaNs = (frameLastTsNs - prevFrameLastTsNs).toDouble()
            val stepNs = deltaNs / sampleCount.toDouble()
            for (i in 0 until sampleCount) {
                out[i] = if (i == sampleCount - 1) {
                    frameLastTsNs
                } else {
                    prevFrameLastTsNs + ((i + 1) * stepNs).toLong()
                }
            }
        } else {
            for (i in 0 until sampleCount) {
                val samplesFromEnd = sampleCount - 1 - i
                out[i] = frameLastTsNs - (samplesFromEnd * nominalStepNs).toLong()
            }
        }
        return out
    }

    /**
     * Stateful clock aligner per sensor stream.
     * - If the sensor clock is already synced to phone wall time (within 24 h, e.g. via
     *   setLocalTime), offset is 0 and raw Polar timestamps are used directly.
     * - If the sensor clock is unsynced (e.g. H10 reset to 2019-01-01 after battery swap),
     *   anchors the wall-clock offset ONCE at the first valid sample so every subsequent
     *   inter-sample delta and gap remains strictly hardware-clocked.
     */
    class ClockAligner {
        @Volatile
        private var anchoredOffsetMs: Long? = null

        fun reset() {
            anchoredOffsetMs = null
        }

        fun toUnixMs(polarNs: Long, arrivalWallMs: Long): Long {
            val sensorUnixMs = polarNsToUnixMs(polarNs)
            val offset = anchoredOffsetMs ?: synchronized(this) {
                anchoredOffsetMs ?: run {
                    val drift = arrivalWallMs - sensorUnixMs
                    val chosen = if (abs(drift) <= MAX_SYNC_DRIFT_MS) 0L else drift
                    anchoredOffsetMs = chosen
                    chosen
                }
            }
            return sensorUnixMs + offset
        }
    }
}
