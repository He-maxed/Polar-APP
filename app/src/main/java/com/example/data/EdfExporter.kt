package com.example.data

import com.example.model.EcgSample
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Result metadata returned after writing an EDF (European Data Format) ECG file.
 */
data class EdfExportResult(
    val samplesWritten: Int,
    val dataRecordsWritten: Int,
    val sampleRateHz: Int,
    val durationSeconds: Int
)

/**
 * Spec-compliant European Data Format (EDF) writer for single-lead Polar H10 ECG recordings.
 *
 * Streams samples in fixed 1-second data records using bounded heap memory so 24-48 h Holter
 * recordings export cleanly without loading the full waveform into RAM. External viewers
 * (EDFbrowser, PhysioNet tools, Python MNE/pyEDFlib) can open the resulting `.edf` file to
 * inspect raw waveforms and independently verify beat detection.
 *
 * Header layout (strictly US-ASCII, space-padded):
 *   - Main header:   256 bytes
 *   - Signal header: 256 bytes * numSignals (1 ECG channel)
 *   - Data records:  little-endian signed 16-bit integers, 1 second per record
 */
object EdfExporter {

    const val MAIN_HEADER_BYTES = 256
    const val SIGNAL_HEADER_BYTES = 256
    const val DEFAULT_SAMPLE_RATE_HZ = 130
    const val PHYSICAL_MIN_UV = -5000.0
    const val PHYSICAL_MAX_UV = 5000.0
    const val DIGITAL_MIN = -32768
    const val DIGITAL_MAX = 32767

    /**
     * Converts a voltage in microvolts to a clamped 16-bit signed EDF digital sample.
     */
    fun microvoltsToDigital(microvolts: Float): Short {
        if (!microvolts.isFinite()) return 0
        val clamped = microvolts.toDouble().coerceIn(PHYSICAL_MIN_UV, PHYSICAL_MAX_UV)
        val norm = (clamped - PHYSICAL_MIN_UV) / (PHYSICAL_MAX_UV - PHYSICAL_MIN_UV)
        val digital = DIGITAL_MIN + norm * (DIGITAL_MAX - DIGITAL_MIN)
        return digital.roundToInt().coerceIn(DIGITAL_MIN, DIGITAL_MAX).toShort()
    }

    /**
     * Inverse mapping from EDF digital sample back to microvolts (useful for round-trip tests).
     */
    fun digitalToMicrovolts(digital: Short): Float {
        val norm = (digital.toDouble() - DIGITAL_MIN) / (DIGITAL_MAX - DIGITAL_MIN).toDouble()
        return (PHYSICAL_MIN_UV + norm * (PHYSICAL_MAX_UV - PHYSICAL_MIN_UV)).toFloat()
    }

    /**
     * Builds the exact 512-byte EDF header (256-byte main + 256-byte single ECG signal header).
     */
    fun buildHeader(
        patientId: String,
        recordingId: String,
        startTimestampMs: Long,
        sampleRateHz: Int,
        numDataRecords: Int
    ): ByteArray {
        val safeFs = sampleRateHz.coerceAtLeast(1)
        val safeRecords = numDataRecords.coerceAtLeast(0)
        val safeTs = if (startTimestampMs > 0L) startTimestampMs else System.currentTimeMillis()
        val dateStr = SimpleDateFormat("dd.MM.yy", Locale.US).format(Date(safeTs))
        val timeStr = SimpleDateFormat("HH.mm.ss", Locale.US).format(Date(safeTs))
        val totalHeaderBytes = MAIN_HEADER_BYTES + SIGNAL_HEADER_BYTES

        val sb = StringBuilder(totalHeaderBytes)
        // Main EDF header (256 bytes total)
        sb.append(padAscii("0", 8))                          // version
        sb.append(padAscii(patientId, 80))                   // local patient identification
        sb.append(padAscii(recordingId, 80))                 // local recording identification
        sb.append(padAscii(dateStr, 8))                      // startdate dd.mm.yy
        sb.append(padAscii(timeStr, 8))                      // starttime hh.mm.ss
        sb.append(padAscii(totalHeaderBytes.toString(), 8))  // number of bytes in header record
        sb.append(padAscii("EDF", 44))                       // reserved
        sb.append(padAscii(safeRecords.toString(), 8))       // number of data records
        sb.append(padAscii("1", 8))                          // duration of a data record (seconds)
        sb.append(padAscii("1", 4))                          // number of signals (ns)

        // Single-signal header (256 bytes total for ns = 1)
        sb.append(padAscii("ECG Polar H10", 16))             // label
        sb.append(padAscii("Polar H10 chest strap", 80))     // transducer type
        sb.append(padAscii("uV", 8))                         // physical dimension
        sb.append(padAscii("-5000", 8))                      // physical minimum
        sb.append(padAscii("5000", 8))                       // physical maximum
        sb.append(padAscii(DIGITAL_MIN.toString(), 8))       // digital minimum
        sb.append(padAscii(DIGITAL_MAX.toString(), 8))       // digital maximum
        sb.append(padAscii("HP:0.5Hz LP:40Hz", 80))          // prefiltering
        sb.append(padAscii(safeFs.toString(), 8))            // nr of samples in each data record
        sb.append(padAscii("", 32))                          // reserved

        val bytes = sb.toString().toByteArray(StandardCharsets.US_ASCII)
        check(bytes.size == totalHeaderBytes) {
            "Invalid EDF header length: ${bytes.size}, expected $totalHeaderBytes"
        }
        return bytes
    }

    /**
     * Writes an EDF file from an in-memory list of [EcgSample]s (useful for live ring export & tests).
     * Trailing partial seconds are zero-padded to keep the final data record EDF-compliant.
     */
    fun writeSamples(
        out: OutputStream,
        samples: List<EcgSample>,
        sessionTitle: String = "PolarH10",
        startTimestampMs: Long = samples.firstOrNull()?.timestampMs ?: System.currentTimeMillis(),
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
    ): EdfExportResult {
        val safeFs = sampleRateHz.coerceAtLeast(1)
        val numRecords = if (samples.isEmpty()) 0 else (samples.size + safeFs - 1) / safeFs
        val recId = sanitizeAscii("Startdate PolarH10 $sessionTitle")
        val header = buildHeader(
            patientId = "X X X X",
            recordingId = recId,
            startTimestampMs = startTimestampMs,
            sampleRateHz = safeFs,
            numDataRecords = numRecords
        )
        val buffered = BufferedOutputStream(out)
        buffered.write(header)

        if (samples.isNotEmpty()) {
            val recordBytes = ByteArray(safeFs * 2)
            val recordBuf = ByteBuffer.wrap(recordBytes).order(ByteOrder.LITTLE_ENDIAN)
            var idx = 0
            for (r in 0 until numRecords) {
                recordBuf.clear()
                for (s in 0 until safeFs) {
                    val value = if (idx < samples.size) {
                        microvoltsToDigital(samples[idx].microvolts)
                    } else {
                        0
                    }
                    recordBuf.putShort(value)
                    idx++
                }
                buffered.write(recordBytes)
            }
        }
        buffered.flush()
        return EdfExportResult(
            samplesWritten = samples.size,
            dataRecordsWritten = numRecords,
            sampleRateHz = safeFs,
            durationSeconds = numRecords
        )
    }

    /**
     * Streams a persisted Room session chunk-by-chunk into an EDF [OutputStream] with O(1) memory.
     * Pre-calculates total sample count via SQL metadata so the EDF header record count is exact
     * without seeking on SAF streams.
     */
    suspend fun exportSessionFromRepository(
        out: OutputStream,
        repository: EcgRepository,
        session: RecordingSessionEntity
    ): EdfExportResult {
        val safeFs = session.sampleRateHz.roundToInt().coerceIn(50, 1000)
        val totalSamples = repository.getTotalEcgSampleCount(session.sessionId)
            .coerceAtLeast(0L)
            .toInt()
        val expectedRecords = if (totalSamples == 0) 0 else (totalSamples + safeFs - 1) / safeFs

        val recId = sanitizeAscii("Startdate PolarH10 ${session.title}")
        val header = buildHeader(
            patientId = "X X X X",
            recordingId = recId,
            startTimestampMs = session.startTimestampMs,
            sampleRateHz = safeFs,
            numDataRecords = expectedRecords
        )

        val buffered = BufferedOutputStream(out)
        buffered.write(header)

        val recordBytes = ByteArray(safeFs * 2)
        val recordBuf = ByteBuffer.wrap(recordBytes).order(ByteOrder.LITTLE_ENDIAN)
        var inRecord = 0
        var writtenSamples = 0
        var writtenRecords = 0

        fun pushSample(uv: Float) {
            if (writtenRecords >= expectedRecords) return
            recordBuf.putShort(microvoltsToDigital(uv))
            inRecord++
            writtenSamples++
            if (inRecord == safeFs) {
                buffered.write(recordBytes)
                recordBuf.clear()
                inRecord = 0
                writtenRecords++
            }
        }

        if (repository.hasChunkedEcg(session.sessionId)) {
            repository.forEachEcgChunk(session.sessionId) { _, chunk ->
                for (sample in chunk) {
                    pushSample(sample.microvolts)
                }
            }
        } else {
            repository.forEachLegacyDataPointPage(session.sessionId, pageSize = 2000) { page ->
                for (point in page) {
                    pushSample(point.rawMicrovolts)
                }
            }
        }

        // Pad final partial record or any shortfall to match header numDataRecords strictly.
        if (inRecord > 0 && writtenRecords < expectedRecords) {
            while (inRecord < safeFs) {
                recordBuf.putShort(0)
                inRecord++
            }
            buffered.write(recordBytes)
            writtenRecords++
        }
        if (writtenRecords < expectedRecords) {
            recordBytes.fill(0)
            while (writtenRecords < expectedRecords) {
                buffered.write(recordBytes)
                writtenRecords++
            }
        }
        buffered.flush()

        return EdfExportResult(
            samplesWritten = writtenSamples,
            dataRecordsWritten = writtenRecords,
            sampleRateHz = safeFs,
            durationSeconds = writtenRecords
        )
    }

    private fun padAscii(raw: String, width: Int): String {
        val clean = sanitizeAscii(raw)
        return when {
            clean.length >= width -> clean.substring(0, width)
            else -> clean + " ".repeat(width - clean.length)
        }
    }

    private fun sanitizeAscii(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code in 32..126) sb.append(ch) else sb.append(' ')
        }
        return sb.toString().trim()
    }
}
