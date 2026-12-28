package com.example.data

import com.example.model.AccSample
import com.example.model.EcgSample
import com.example.model.HrLogSample
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compact, versioned binary BLOB codec for 10-second ECG, ACC, and HR chunks.
 * All multi-byte values are stored in LITTLE_ENDIAN byte order.
 *
 * Format:
 *   Header (8 bytes): [version: Int32][sampleCount: Int32]
 *   ECG sample (16 bytes): [timestampMs: Int64][rawMicrovolts: Float32][filteredMv: Float32]
 *   ACC sample (20 bytes): [timestampMs: Int64][xMg: Int32][yMg: Int32][zMg: Int32]
 *   HR  sample (13 bytes): [timestampMs: Int64][heartRateBpm: Int32][skinContact: Int8 (-1=null, 0=false, 1=true)]
 */
object HolterChunkCodec {

    private const val FORMAT_VERSION = 1
    private const val HEADER_BYTES = 8
    private const val ECG_RECORD_BYTES = 16
    private const val ACC_RECORD_BYTES = 20
    private const val HR_RECORD_BYTES = 13

    fun encodeEcg(samples: List<EcgSample>): ByteArray {
        val count = samples.size
        val buf = ByteBuffer.allocate(HEADER_BYTES + count * ECG_RECORD_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FORMAT_VERSION)
        buf.putInt(count)
        for (s in samples) {
            buf.putLong(s.timestampMs)
            buf.putFloat(if (s.microvolts.isFinite()) s.microvolts else 0f)
            buf.putFloat(if (s.filteredMv.isFinite()) s.filteredMv else 0f)
        }
        return buf.array()
    }

    fun decodeEcg(payload: ByteArray): List<EcgSample> {
        if (payload.size < HEADER_BYTES) return emptyList()
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.int
        if (version != FORMAT_VERSION) return emptyList()
        val declaredCount = buf.int
        if (declaredCount <= 0) return emptyList()
        val maxPossible = (payload.size - HEADER_BYTES) / ECG_RECORD_BYTES
        val count = declaredCount.coerceAtMost(maxPossible)
        val out = ArrayList<EcgSample>(count)
        for (i in 0 until count) {
            val ts = buf.long
            val rawUv = buf.float
            val fltMv = buf.float
            out.add(
                EcgSample(
                    timestampMs = ts,
                    microvolts = if (rawUv.isFinite()) rawUv else 0f,
                    filteredMv = if (fltMv.isFinite()) fltMv else 0f
                )
            )
        }
        return out
    }

    fun encodeAcc(samples: List<AccSample>): ByteArray {
        val count = samples.size
        val buf = ByteBuffer.allocate(HEADER_BYTES + count * ACC_RECORD_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FORMAT_VERSION)
        buf.putInt(count)
        for (s in samples) {
            buf.putLong(s.timestampMs)
            buf.putInt(s.xMg)
            buf.putInt(s.yMg)
            buf.putInt(s.zMg)
        }
        return buf.array()
    }

    fun decodeAcc(payload: ByteArray): List<AccSample> {
        if (payload.size < HEADER_BYTES) return emptyList()
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.int
        if (version != FORMAT_VERSION) return emptyList()
        val declaredCount = buf.int
        if (declaredCount <= 0) return emptyList()
        val maxPossible = (payload.size - HEADER_BYTES) / ACC_RECORD_BYTES
        val count = declaredCount.coerceAtMost(maxPossible)
        val out = ArrayList<AccSample>(count)
        for (i in 0 until count) {
            out.add(
                AccSample(
                    timestampMs = buf.long,
                    xMg = buf.int,
                    yMg = buf.int,
                    zMg = buf.int
                )
            )
        }
        return out
    }

    fun encodeHr(samples: List<HrLogSample>): ByteArray {
        val count = samples.size
        val buf = ByteBuffer.allocate(HEADER_BYTES + count * HR_RECORD_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FORMAT_VERSION)
        buf.putInt(count)
        for (s in samples) {
            buf.putLong(s.timestampMs)
            buf.putInt(s.heartRateBpm)
            val contactByte: Byte = when (s.skinContact) {
                true -> 1
                false -> 0
                null -> -1
            }
            buf.put(contactByte)
        }
        return buf.array()
    }

    fun decodeHr(payload: ByteArray): List<HrLogSample> {
        if (payload.size < HEADER_BYTES) return emptyList()
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.int
        if (version != FORMAT_VERSION) return emptyList()
        val declaredCount = buf.int
        if (declaredCount <= 0) return emptyList()
        val maxPossible = (payload.size - HEADER_BYTES) / HR_RECORD_BYTES
        val count = declaredCount.coerceAtMost(maxPossible)
        val out = ArrayList<HrLogSample>(count)
        for (i in 0 until count) {
            val ts = buf.long
            val bpm = buf.int
            val contact = when (buf.get().toInt()) {
                1 -> true
                0 -> false
                else -> null
            }
            out.add(
                HrLogSample(
                    timestampMs = ts,
                    heartRateBpm = bpm,
                    skinContact = contact
                )
            )
        }
        return out
    }
}
