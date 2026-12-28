package com.example.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.example.model.AccSample
import com.example.model.HrLogSample
import kotlinx.coroutines.runBlocking
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HolterExportResult(
    val folderDisplayPath: String,
    val dateFolder: String,
    val ecgFileName: String,
    val accFileName: String,
    val hrFileName: String,
    val ecgRows: Int,
    val accRows: Int,
    val hrRows: Int,
    val usedPublicDocuments: Boolean,
    val gapsFileName: String? = null,
    val gapRows: Int = 0
)

/**
 * Exports 100% real Polar H10 session data into a sortable folder hierarchy:
 *   Holter/<YYYY-MM-DD>/
 *     ECG_<YYYY-MM-DD_HH-mm-ss>.csv
 *     ACC_<YYYY-MM-DD_HH-mm-ss>.csv
 *     HR_<YYYY-MM-DD_HH-mm-ss>.csv
 *
 * Uses zero broad storage permissions: on Android 10+ writes directly to
 * Documents/Holter/<YYYY-MM-DD>/ via MediaStore.Files so files are immediately
 * visible on both Android and PC (MTP). Falls back cleanly to app-specific
 * external Documents directory if MediaStore is unavailable.
 */
object HolterDataExporter {

    private const val TAG = "HolterDataExporter"
    const val ROOT_FOLDER_NAME = "Holter"

    internal fun buildDateFolder(timestampMs: Long): String {
        val safeTs = if (timestampMs > 0L) timestampMs else System.currentTimeMillis()
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(safeTs))
    }

    internal fun buildFileTimestamp(timestampMs: Long): String {
        val safeTs = if (timestampMs > 0L) timestampMs else System.currentTimeMillis()
        return SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(safeTs))
    }

    /**
     * Streams a persisted session directly from Room chunks (or legacy v2 ecg_data_points)
     * into ECG_, ACC_, and HR_ CSV files without loading the entire 24-48 h recording into RAM.
     */
    suspend fun exportSessionFromRepository(
        context: Context,
        repository: EcgRepository,
        session: RecordingSessionEntity
    ): HolterExportResult {
        val dateFolder = buildDateFolder(session.startTimestampMs)
        val fileTs = buildFileTimestamp(session.startTimestampMs)
        val ecgName = "ECG_${fileTs}.csv"
        val accName = "ACC_${fileTs}.csv"
        val hrName = "HR_${fileTs}.csv"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val res = tryExportStreamingViaMediaStore(context, repository, session.sessionId, dateFolder, ecgName, accName, hrName)
            if (res != null) return res
        }

        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        return exportSessionFromRepositoryToDirectory(baseDir, repository, session)
    }

    internal suspend fun exportSessionFromRepositoryToDirectory(
        rootParentDir: File,
        repository: EcgRepository,
        session: RecordingSessionEntity
    ): HolterExportResult {
        val dateFolder = buildDateFolder(session.startTimestampMs)
        val fileTs = buildFileTimestamp(session.startTimestampMs)
        val ecgName = "ECG_${fileTs}.csv"
        val accName = "ACC_${fileTs}.csv"
        val hrName = "HR_${fileTs}.csv"

        val sessionDir = File(File(rootParentDir, ROOT_FOLDER_NAME), dateFolder)
        if (!sessionDir.exists()) sessionDir.mkdirs()

        val ecgRows = FileOutputStream(File(sessionDir, ecgName)).use { out ->
            streamEcgCsv(out, repository, session.sessionId)
        }
        val accRows = FileOutputStream(File(sessionDir, accName)).use { out ->
            streamAccCsv(out, repository, session.sessionId)
        }
        val hrRows = FileOutputStream(File(sessionDir, hrName)).use { out ->
            streamHrCsv(out, repository, session.sessionId)
        }
        val gapCount = repository.getGapCount(session.sessionId)
        var gapsFileName: String? = null
        var gapRows = 0
        if (gapCount > 0) {
            val gName = "GAPS_${fileTs}.csv"
            gapRows = FileOutputStream(File(sessionDir, gName)).use { out ->
                streamGapsCsv(out, repository, session.sessionId)
            }
            gapsFileName = gName
        }

        return HolterExportResult(
            folderDisplayPath = sessionDir.absolutePath,
            dateFolder = dateFolder,
            ecgFileName = ecgName,
            accFileName = accName,
            hrFileName = hrName,
            ecgRows = ecgRows,
            accRows = accRows,
            hrRows = hrRows,
            usedPublicDocuments = false,
            gapsFileName = gapsFileName,
            gapRows = gapRows
        )
    }

    private suspend fun tryExportStreamingViaMediaStore(
        context: Context,
        repository: EcgRepository,
        sessionId: String,
        dateFolder: String,
        ecgName: String,
        accName: String,
        hrName: String
    ): HolterExportResult? {
        val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER_NAME/$dateFolder/"
        return try {
            var ecgRows = 0
            var accRows = 0
            var hrRows = 0
            val ecgOk = writeMediaStoreCsv(context, relPath, ecgName) { out ->
                ecgRows = runBlocking { streamEcgCsv(out, repository, sessionId) }
            }
            val accOk = writeMediaStoreCsv(context, relPath, accName) { out ->
                accRows = runBlocking { streamAccCsv(out, repository, sessionId) }
            }
            val hrOk = writeMediaStoreCsv(context, relPath, hrName) { out ->
                hrRows = runBlocking { streamHrCsv(out, repository, sessionId) }
            }
            var gapsFileName: String? = null
            var gapRows = 0
            if (repository.getGapCount(sessionId) > 0) {
                val gName = ecgName.replaceFirst("ECG_", "GAPS_")
                val gapsOk = writeMediaStoreCsv(context, relPath, gName) { out ->
                    gapRows = runBlocking { streamGapsCsv(out, repository, sessionId) }
                }
                if (gapsOk) gapsFileName = gName
            }
            if (ecgOk && accOk && hrOk) {
                HolterExportResult(
                    folderDisplayPath = "Documents/$ROOT_FOLDER_NAME/$dateFolder/",
                    dateFolder = dateFolder,
                    ecgFileName = ecgName,
                    accFileName = accName,
                    hrFileName = hrName,
                    ecgRows = ecgRows,
                    accRows = accRows,
                    hrRows = hrRows,
                    usedPublicDocuments = true,
                    gapsFileName = gapsFileName,
                    gapRows = gapRows
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore streaming export unavailable, falling back to app Documents dir: ${e.message}")
            null
        }
    }

    private suspend fun streamEcgCsv(
        out: OutputStream,
        repository: EcgRepository,
        sessionId: String
    ): Int {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        var rowCount = 0
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,raw_uv,filtered_mv\n")
            if (repository.hasChunkedEcg(sessionId)) {
                repository.forEachEcgChunk(sessionId) { _, samples ->
                    for (s in samples) {
                        val raw = if (s.microvolts.isFinite()) s.microvolts else 0f
                        val flt = if (s.filteredMv.isFinite()) s.filteredMv else 0f
                        w.write(
                            String.format(
                                Locale.US,
                                "%d,%s,%.2f,%.4f\n",
                                s.timestampMs,
                                isoFmt.format(Date(s.timestampMs)),
                                raw,
                                flt
                            )
                        )
                        rowCount++
                    }
                }
            } else {
                repository.forEachLegacyDataPointPage(sessionId, pageSize = 2000) { page ->
                    for (p in page) {
                        val raw = if (p.rawMicrovolts.isFinite()) p.rawMicrovolts else 0f
                        val flt = if (p.filteredMv.isFinite()) p.filteredMv else 0f
                        w.write(
                            String.format(
                                Locale.US,
                                "%d,%s,%.2f,%.4f\n",
                                p.timestampMs,
                                isoFmt.format(Date(p.timestampMs)),
                                raw,
                                flt
                            )
                        )
                        rowCount++
                    }
                }
            }
        }
        return rowCount
    }

    private suspend fun streamAccCsv(
        out: OutputStream,
        repository: EcgRepository,
        sessionId: String
    ): Int {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        var rowCount = 0
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,x_mg,y_mg,z_mg,magnitude_g\n")
            repository.forEachAccChunk(sessionId) { _, samples ->
                for (s in samples) {
                    val mag = if (s.magnitudeG.isFinite()) s.magnitudeG else 0f
                    w.write(
                        String.format(
                            Locale.US,
                            "%d,%s,%d,%d,%d,%.4f\n",
                            s.timestampMs,
                            isoFmt.format(Date(s.timestampMs)),
                            s.xMg,
                            s.yMg,
                            s.zMg,
                            mag
                        )
                    )
                    rowCount++
                }
            }
        }
        return rowCount
    }

    private suspend fun streamHrCsv(
        out: OutputStream,
        repository: EcgRepository,
        sessionId: String
    ): Int {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        var rowCount = 0
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,heart_rate_bpm,skin_contact\n")
            repository.forEachHrChunk(sessionId) { _, samples ->
                for (s in samples) {
                    val contactText = when (s.skinContact) {
                        true -> "true"
                        false -> "false"
                        null -> "N/A"
                    }
                    w.write(
                        String.format(
                            Locale.US,
                            "%d,%s,%d,%s\n",
                            s.timestampMs,
                            isoFmt.format(Date(s.timestampMs)),
                            s.heartRateBpm,
                            contactText
                        )
                    )
                    rowCount++
                }
            }
        }
        return rowCount
    }

    private suspend fun streamGapsCsv(
        out: OutputStream,
        repository: EcgRepository,
        sessionId: String
    ): Int {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        var rowCount = 0
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("start_timestamp_ms,start_iso,end_timestamp_ms,end_iso,duration_ms,reason\n")
            repository.forEachGapPage(sessionId, pageSize = 500) { page ->
                for (g in page) {
                    w.write(
                        String.format(
                            Locale.US,
                            "%d,%s,%d,%s,%d,%s\n",
                            g.startTimestampMs,
                            isoFmt.format(Date(g.startTimestampMs)),
                            g.endTimestampMs,
                            isoFmt.format(Date(g.endTimestampMs)),
                            g.durationMs,
                            g.reason
                        )
                    )
                    rowCount++
                }
            }
        }
        return rowCount
    }

    fun exportSession(
        context: Context,
        sessionStartMs: Long,
        ecgTimestampsMs: LongArray,
        ecgRawMicrovolts: FloatArray,
        ecgFilteredMv: FloatArray,
        accSamples: List<AccSample>,
        hrSamples: List<HrLogSample>
    ): HolterExportResult {
        val dateFolder = buildDateFolder(sessionStartMs)
        val fileTs = buildFileTimestamp(sessionStartMs)
        val ecgName = "ECG_${fileTs}.csv"
        val accName = "ACC_${fileTs}.csv"
        val hrName = "HR_${fileTs}.csv"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val wrotePublic = tryExportViaMediaStore(
                context = context,
                dateFolder = dateFolder,
                ecgName = ecgName,
                accName = accName,
                hrName = hrName,
                ecgTimestampsMs = ecgTimestampsMs,
                ecgRawMicrovolts = ecgRawMicrovolts,
                ecgFilteredMv = ecgFilteredMv,
                accSamples = accSamples,
                hrSamples = hrSamples
            )
            if (wrotePublic) {
                return HolterExportResult(
                    folderDisplayPath = "Documents/$ROOT_FOLDER_NAME/$dateFolder/",
                    dateFolder = dateFolder,
                    ecgFileName = ecgName,
                    accFileName = accName,
                    hrFileName = hrName,
                    ecgRows = minOf(ecgTimestampsMs.size, ecgRawMicrovolts.size, ecgFilteredMv.size),
                    accRows = accSamples.size,
                    hrRows = hrSamples.size,
                    usedPublicDocuments = true
                )
            }
        }

        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        return exportSessionToDirectory(
            rootParentDir = baseDir,
            sessionStartMs = sessionStartMs,
            ecgTimestampsMs = ecgTimestampsMs,
            ecgRawMicrovolts = ecgRawMicrovolts,
            ecgFilteredMv = ecgFilteredMv,
            accSamples = accSamples,
            hrSamples = hrSamples
        )
    }

    internal fun exportSessionToDirectory(
        rootParentDir: File,
        sessionStartMs: Long,
        ecgTimestampsMs: LongArray,
        ecgRawMicrovolts: FloatArray,
        ecgFilteredMv: FloatArray,
        accSamples: List<AccSample>,
        hrSamples: List<HrLogSample>
    ): HolterExportResult {
        val dateFolder = buildDateFolder(sessionStartMs)
        val fileTs = buildFileTimestamp(sessionStartMs)
        val ecgName = "ECG_${fileTs}.csv"
        val accName = "ACC_${fileTs}.csv"
        val hrName = "HR_${fileTs}.csv"

        val sessionDir = File(File(rootParentDir, ROOT_FOLDER_NAME), dateFolder)
        if (!sessionDir.exists()) {
            sessionDir.mkdirs()
        }

        val ecgCount = minOf(ecgTimestampsMs.size, ecgRawMicrovolts.size, ecgFilteredMv.size)
        FileOutputStream(File(sessionDir, ecgName)).use { out ->
            writeEcgCsv(out, ecgTimestampsMs, ecgRawMicrovolts, ecgFilteredMv, ecgCount)
        }
        FileOutputStream(File(sessionDir, accName)).use { out ->
            writeAccCsv(out, accSamples)
        }
        FileOutputStream(File(sessionDir, hrName)).use { out ->
            writeHrCsv(out, hrSamples)
        }

        return HolterExportResult(
            folderDisplayPath = sessionDir.absolutePath,
            dateFolder = dateFolder,
            ecgFileName = ecgName,
            accFileName = accName,
            hrFileName = hrName,
            ecgRows = ecgCount,
            accRows = accSamples.size,
            hrRows = hrSamples.size,
            usedPublicDocuments = false
        )
    }

    private fun tryExportViaMediaStore(
        context: Context,
        dateFolder: String,
        ecgName: String,
        accName: String,
        hrName: String,
        ecgTimestampsMs: LongArray,
        ecgRawMicrovolts: FloatArray,
        ecgFilteredMv: FloatArray,
        accSamples: List<AccSample>,
        hrSamples: List<HrLogSample>
    ): Boolean {
        val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER_NAME/$dateFolder/"
        val ecgCount = minOf(ecgTimestampsMs.size, ecgRawMicrovolts.size, ecgFilteredMv.size)
        return try {
            val ecgOk = writeMediaStoreCsv(context, relPath, ecgName) { out ->
                writeEcgCsv(out, ecgTimestampsMs, ecgRawMicrovolts, ecgFilteredMv, ecgCount)
            }
            val accOk = writeMediaStoreCsv(context, relPath, accName) { out ->
                writeAccCsv(out, accSamples)
            }
            val hrOk = writeMediaStoreCsv(context, relPath, hrName) { out ->
                writeHrCsv(out, hrSamples)
            }
            ecgOk && accOk && hrOk
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore export unavailable, falling back to app Documents dir: ${e.message}")
            false
        }
    }

    private fun writeMediaStoreCsv(
        context: Context,
        relativePath: String,
        displayName: String,
        writer: (OutputStream) -> Unit
    ): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Files.getContentUri("external")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            val out = resolver.openOutputStream(uri) ?: run {
                resolver.delete(uri, null, null)
                return false
            }
            out.use { writer(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publish = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing $displayName to MediaStore: ${e.message}")
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun writeEcgCsv(
        out: OutputStream,
        timestampsMs: LongArray,
        rawUv: FloatArray,
        filteredMv: FloatArray,
        count: Int
    ) {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,raw_uv,filtered_mv\n")
            for (i in 0 until count) {
                val ts = timestampsMs[i]
                val raw = if (rawUv[i].isFinite()) rawUv[i] else 0f
                val flt = if (filteredMv[i].isFinite()) filteredMv[i] else 0f
                w.write(
                    String.format(
                        Locale.US,
                        "%d,%s,%.2f,%.4f\n",
                        ts,
                        isoFmt.format(Date(ts)),
                        raw,
                        flt
                    )
                )
            }
        }
    }

    private fun writeAccCsv(out: OutputStream, samples: List<AccSample>) {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,x_mg,y_mg,z_mg,magnitude_g\n")
            for (s in samples) {
                val mag = if (s.magnitudeG.isFinite()) s.magnitudeG else 0f
                w.write(
                    String.format(
                        Locale.US,
                        "%d,%s,%d,%d,%d,%.4f\n",
                        s.timestampMs,
                        isoFmt.format(Date(s.timestampMs)),
                        s.xMg,
                        s.yMg,
                        s.zMg,
                        mag
                    )
                )
            }
        }
    }

    private fun writeHrCsv(out: OutputStream, samples: List<HrLogSample>) {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8)).use { w ->
            w.write("timestamp_ms,iso_time,heart_rate_bpm,skin_contact\n")
            for (s in samples) {
                val contactText = when (s.skinContact) {
                    true -> "true"
                    false -> "false"
                    null -> "N/A"
                }
                w.write(
                    String.format(
                        Locale.US,
                        "%d,%s,%d,%s\n",
                        s.timestampMs,
                        isoFmt.format(Date(s.timestampMs)),
                        s.heartRateBpm,
                        contactText
                    )
                )
            }
        }
    }
}
