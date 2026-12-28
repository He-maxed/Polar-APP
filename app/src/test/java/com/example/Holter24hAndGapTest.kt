package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ble.HolterSessionRecorder
import com.example.ble.PolarTimestampConverter
import com.example.ble.WakeLockAction
import com.example.ble.WakeLockRenewalTracker
import com.example.data.AppDatabase
import com.example.data.BeatRecordEntity
import com.example.data.DetectionLogEntity
import com.example.data.EcgRepository
import com.example.data.GapRecordEntity
import com.example.data.HolterDataExporter
import com.example.data.RecordingSessionEntity
import com.example.data.RecordingSessionStatus
import com.example.dsp.HolterReportBuilder
import com.example.model.AccSample
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.HourlyHolterStat
import com.example.model.HrLogSample
import com.example.model.RhythmEventType
import com.example.report.HolterPdfExporter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.exp
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Holter24hAndGapTest {

    private lateinit var context: Context
    private lateinit var dbFile: File
    private lateinit var tempExportDir: File
    private var roomDb: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(HolterSessionRecorder.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        dbFile = File(context.cacheDir, "holter_v4_test_${System.nanoTime()}.db")
        tempExportDir = File(context.cacheDir, "holter_v4_export_${System.nanoTime()}")
    }

    @After
    fun tearDown() {
        roomDb?.close()
        roomDb = null
        if (dbFile.exists()) dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
        if (tempExportDir.exists()) tempExportDir.deleteRecursively()
        context.getSharedPreferences(HolterSessionRecorder.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun testMigration3To4PreservesDataAndAddsBeatsAndGapsTables() = runBlocking {
        val v3StartMs = 1766000000000L
        val rawDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `recording_sessions` (
                `sessionId` TEXT NOT NULL,
                `title` TEXT NOT NULL,
                `startTimestampMs` INTEGER NOT NULL,
                `durationSeconds` INTEGER NOT NULL,
                `totalBeats` INTEGER NOT NULL,
                `svebCount` INTEGER NOT NULL,
                `vebCount` INTEGER NOT NULL,
                `coupletCount` INTEGER NOT NULL,
                `meanHr` INTEGER NOT NULL,
                `minHr` INTEGER NOT NULL,
                `maxHr` INTEGER NOT NULL,
                `sdnnMs` REAL NOT NULL,
                `longestPauseMs` REAL NOT NULL,
                `sampleRateHz` REAL NOT NULL,
                `rawSamplesCsvPath` TEXT,
                `notes` TEXT NOT NULL,
                `status` TEXT NOT NULL DEFAULT 'COMPLETE',
                `lastUpdatedMs` INTEGER NOT NULL DEFAULT 0,
                `ecgSampleCount` INTEGER NOT NULL DEFAULT 0,
                `accSampleCount` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`sessionId`)
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `ecg_data_points` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `sequenceIndex` INTEGER NOT NULL,
                `timestampMs` INTEGER NOT NULL,
                `rawMicrovolts` REAL NOT NULL,
                `filteredMv` REAL NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ecg_data_points_sessionId_sequenceIndex` ON `ecg_data_points` (`sessionId`, `sequenceIndex`)"
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ecg_data_points_sessionId_timestampMs` ON `ecg_data_points` (`sessionId`, `timestampMs`)"
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `ecg_chunks` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `chunkIndex` INTEGER NOT NULL,
                `startTimestampMs` INTEGER NOT NULL,
                `endTimestampMs` INTEGER NOT NULL,
                `sampleCount` INTEGER NOT NULL,
                `sampleRateHz` REAL NOT NULL,
                `payload` BLOB NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_chunkIndex` ON `ecg_chunks` (`sessionId`, `chunkIndex`)"
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_startTimestampMs_endTimestampMs` ON `ecg_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `acc_chunks` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `chunkIndex` INTEGER NOT NULL,
                `startTimestampMs` INTEGER NOT NULL,
                `endTimestampMs` INTEGER NOT NULL,
                `sampleCount` INTEGER NOT NULL,
                `payload` BLOB NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_chunkIndex` ON `acc_chunks` (`sessionId`, `chunkIndex`)"
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_startTimestampMs_endTimestampMs` ON `acc_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `hr_chunks` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `chunkIndex` INTEGER NOT NULL,
                `startTimestampMs` INTEGER NOT NULL,
                `endTimestampMs` INTEGER NOT NULL,
                `sampleCount` INTEGER NOT NULL,
                `payload` BLOB NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_chunkIndex` ON `hr_chunks` (`sessionId`, `chunkIndex`)"
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_startTimestampMs_endTimestampMs` ON `hr_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `detection_logs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `timestampMs` INTEGER NOT NULL,
                `eventType` TEXT NOT NULL,
                `hrBpm` INTEGER NOT NULL,
                `rrIntervalMs` REAL NOT NULL,
                `rAmplitudeMv` REAL NOT NULL,
                `description` TEXT NOT NULL,
                `severity` TEXT NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_detection_logs_sessionId_timestampMs` ON `detection_logs` (`sessionId`, `timestampMs`)"
        )
        rawDb.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_detection_logs_eventType` ON `detection_logs` (`eventType`)"
        )

        rawDb.execSQL(
            """
            INSERT INTO `recording_sessions` VALUES (
                'v3-session', 'V3 Chunked Holter', $v3StartMs, 600,
                720, 3, 2, 1, 72, 60, 105, 45.0, 1050.0, 130.0, NULL, 'Kept from v3',
                'COMPLETE', ${v3StartMs + 600_000L}, 78000, 30000
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            INSERT INTO `detection_logs` (`sessionId`, `timestampMs`, `eventType`, `hrBpm`, `rrIntervalMs`, `rAmplitudeMv`, `description`, `severity`)
            VALUES ('v3-session', ${v3StartMs + 5000L}, 'PVC_ISOLATED', 74, 810.0, 1.4, 'V3 PVC', 'WARNING')
            """.trimIndent()
        )
        rawDb.version = 3
        rawDb.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        roomDb = db
        val repo = EcgRepository.from(db)

        val migrated = repo.getSessionById("v3-session")
        assertNotNull(migrated)
        assertEquals("V3 Chunked Holter", migrated!!.title)
        assertEquals("Kept from v3", migrated.notes)
        assertEquals(600L, migrated.recordedDurationSeconds)
        assertEquals(600L, migrated.analyzableDurationSeconds)
        assertEquals(0L, migrated.totalGapDurationMs)
        assertEquals(0, migrated.gapCount)
        assertEquals(0L, migrated.analysisCursorMs)
        assertEquals(1, repo.getDetectionLogsPage("v3-session", 10, 0).size)

        // Verify unique index deduplication on beat_records
        val beat = BeatRecordEntity(
            sessionId = "v3-session",
            timestampMs = v3StartMs + 1000L,
            beatType = BeatType.NORMAL.name,
            rrIntervalMs = 833f,
            qrsWidthMs = 90f,
            stElevationMv = 0.01f,
            rAmplitudeMv = 1.2f
        )
        repo.insertBeatsIgnore(listOf(beat, beat))
        assertEquals(1, repo.getTotalCleanBeatCount("v3-session"))

        // Verify unique index deduplication on session_gaps
        val gap = GapRecordEntity(
            sessionId = "v3-session",
            startTimestampMs = v3StartMs + 10_000L,
            endTimestampMs = v3StartMs + 20_000L,
            durationMs = 10_000L,
            reason = "BLE_DROPOUT"
        )
        repo.insertGapIgnore(gap)
        repo.insertGapIgnore(gap)
        assertEquals(1, repo.getGapCount("v3-session"))
        assertEquals(10_000L, repo.getTotalGapDurationMs("v3-session"))
    }

    @Test
    fun testPolarTimestampConverterUnsignedEpochAlignerAndPmdFrames() {
        // 2026-01-01T00:00:00Z = 1767225600000 ms Unix = 820540800000 ms after Polar epoch (2000-01-01)
        val expectedUnixMs = 1767225600000L
        val polarMs = expectedUnixMs - PolarTimestampConverter.POLAR_EPOCH_OFFSET_MS
        val polarNs = polarMs * PolarTimestampConverter.NS_PER_MS
        assertEquals(expectedUnixMs, PolarTimestampConverter.polarNsToUnixMs(polarNs))

        // Synced clock aligner uses offset = 0
        val syncedAligner = PolarTimestampConverter.ClockAligner()
        val alignedSynced = syncedAligner.toUnixMs(polarNs, expectedUnixMs + 500L)
        assertEquals(expectedUnixMs, alignedSynced)

        // Unsynced clock aligner (sensor stuck in 2019) anchors ONCE and preserves exact delta
        val unsyncedAligner = PolarTimestampConverter.ClockAligner()
        val h10BootNs = 600_000_000_000_000L // ~19 years after 2000 -> ~2019
        val arrival1 = expectedUnixMs
        val t1 = unsyncedAligner.toUnixMs(h10BootNs, arrival1)
        val t2 = unsyncedAligner.toUnixMs(h10BootNs + 10_000L * PolarTimestampConverter.NS_PER_MS, arrival1 + 50_000L)
        assertEquals(arrival1, t1)
        assertEquals("Delta must come from hardware clock, not phone arrival", 10_000L, t2 - t1)

        // Little-endian UInt64 PMD header read
        val packet = ByteArray(10)
        for (i in 0 until 8) {
            packet[1 + i] = ((polarNs ushr (8 * i)) and 0xFFL).toByte()
        }
        assertEquals(polarNs, PolarTimestampConverter.readLittleEndianUInt64(packet, 1))

        // Contiguous PMD frame interpolation
        val sampleCount = 73
        val frameStepNs = (sampleCount * 1_000_000_000.0 / 130.0).toLong()
        val f1 = PolarTimestampConverter.reconstructPmdFrameSampleTimestampsNs(polarNs, null, sampleCount, 130.0)
        val f2 = PolarTimestampConverter.reconstructPmdFrameSampleTimestampsNs(polarNs + frameStepNs, polarNs, sampleCount, 130.0)
        assertEquals(sampleCount, f1.size)
        assertEquals(polarNs, f1.last())
        assertEquals(polarNs + frameStepNs, f2.last())
        assertTrue(f2.first() > f1.last())

        // After a 10-minute dropout gap, nominal backwards spacing preserves the full gap intact
        val gapNs = 600_000L * PolarTimestampConverter.NS_PER_MS
        val fAfterGap = PolarTimestampConverter.reconstructPmdFrameSampleTimestampsNs(polarNs + gapNs, polarNs, sampleCount, 130.0)
        val actualGapMs = (fAfterGap.first() - f1.last()) / PolarTimestampConverter.NS_PER_MS
        assertTrue("Expected ~600s gap preserved, got ${actualGapMs}ms", actualGapMs in 599_000L..600_000L)
    }

    @Test
    fun testInjectedTenMinuteGapExcludedFromRrPauseAndRecordedVsAnalyzable() = runBlocking {
        val repo = createInMemoryRepository()
        val recorder = HolterSessionRecorder(context, repo)
        val startMs = 1766100000000L
        val fs = 130.0
        val hrBpm = 72.0
        val segmentSec = 360 // 6 minutes before + 6 minutes after -> spans two 5-min windows
        val gapMs = 600_000L // 10-minute injected dropout gap

        val started = recorder.startRecording(startTimeMs = startMs, customSessionId = "gap-10m-session")
        val segSamples = (segmentSec * fs).toInt()

        // Segment 1: 6 minutes of clean 72 bpm sinus rhythm
        for (i in 0 until segSamples) {
            val tSec = i / fs
            val ts = startMs + (tSec * 1000.0).toLong()
            val mv = synthesizeSinusBeatMv(tSec, hrBpm)
            val flushed = recorder.onEcgSample(EcgSample(ts, mv * 1000f, mv), heartRateBpm = 72, skinContact = true)
            if (flushed) recorder.flushPendingChunks(flushAll = false)
        }

        // Segment 2: after 10-minute dropout gap, another 6 minutes of clean 72 bpm sinus rhythm
        val seg2StartMs = startMs + segmentSec * 1000L + gapMs
        for (i in 0 until segSamples) {
            val tSec = i / fs
            val ts = seg2StartMs + (tSec * 1000.0).toLong()
            val mv = synthesizeSinusBeatMv(tSec, hrBpm)
            val flushed = recorder.onEcgSample(EcgSample(ts, mv * 1000f, mv), heartRateBpm = 72, skinContact = true)
            if (flushed) recorder.flushPendingChunks(flushAll = false)
        }

        val completed = recorder.stopRecording(bleContactDetected = true)
        assertNotNull(completed)
        assertEquals(RecordingSessionStatus.COMPLETE, completed!!.status)

        // 1. Gap persisted accurately (~10 min)
        val gaps = repo.getGapsOverlappingRange(started.sessionId, 0L, Long.MAX_VALUE)
        assertEquals("Expected exactly 1 injected 10-minute gap", 1, gaps.size)
        assertTrue("Expected ~600,000 ms gap, got ${gaps[0].durationMs}", gaps[0].durationMs in 599_000L..601_000L)

        // 2. Recorded vs analyzable time strictly from real sample timestamps
        assertTrue("Expected recorded ~1320s, got ${completed.recordedDurationSeconds}", completed.recordedDurationSeconds in 1318L..1322L)
        assertTrue("Expected analyzable ~720s, got ${completed.analyzableDurationSeconds}", completed.analyzableDurationSeconds in 718L..722L)

        // 3. Beats stored in beat_records with zero RR intervals computed across the gap and zero duplicate timestamps
        val allBeats = ArrayList<BeatRecordEntity>()
        var offset = 0
        while (true) {
            val page = repo.getBeatsPage(started.sessionId, 500, offset)
            if (page.isEmpty()) break
            allBeats.addAll(page)
            if (page.size < 500) break
            offset += page.size
        }
        assertTrue("Expected > 600 detected beats across 12 analyzable minutes, got ${allBeats.size}", allBeats.size > 600)
        assertEquals("Duplicate beat timestamps found at 5-min window boundary", allBeats.map { it.timestampMs }.distinct().size, allBeats.size)
        assertTrue(
            "RR interval must never be computed across a dropout gap",
            allBeats.none { it.rrIntervalMs > 2500f }
        )

        // 4. Never report the 10-minute gap as a clinical PAUSE
        val eventCounts = repo.getEventCountsByType(started.sessionId)
        assertEquals("Gap must not generate a false PAUSE event", 0, eventCounts[RhythmEventType.PAUSE.name] ?: 0)

        // 5. Streaming CSV export emits ECG, ACC, HR, and GAPS files
        val exportRes = HolterDataExporter.exportSessionFromRepositoryToDirectory(tempExportDir, repo, completed)
        assertNotNull(exportRes.gapsFileName)
        assertEquals(1, exportRes.gapRows)
        val gapsCsvLines = File(File(exportRes.folderDisplayPath), exportRes.gapsFileName!!).readLines()
        assertEquals(2, gapsCsvLines.size)

        // 6. Paged PDF export succeeds
        val summary = HolterReportBuilder.build(
            sessionTitle = "10m Gap Test",
            startTimestampMs = startMs,
            durationSeconds = completed.recordedDurationSeconds,
            sampleRateHz = 130f,
            annotations = emptyList(),
            events = emptyList(),
            snapshots = emptyList(),
            waveAnalysis = null,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = FloatArray(0),
            recordedDurationSeconds = completed.recordedDurationSeconds,
            analyzableDurationSeconds = completed.analyzableDurationSeconds,
            totalGapDurationMs = completed.totalGapDurationMs,
            gapCount = completed.gapCount
        )
        val pdfFile = HolterPdfExporter.exportHolterReportPdfPaged(context, repo, completed, summary)
        assertTrue(pdfFile.exists() && pdfFile.length() > 500L)
        assertTrue(pdfFile.readText(Charsets.ISO_8859_1).startsWith("%PDF-1.4"))

        recorder.release()
    }

    @Test
    fun testSimulated24HourSessionAggregatesFullSessionCountsAndHourlyBuckets() = runBlocking {
        val repo = createInMemoryRepository()
        val startMs = 1766200000000L
        val sid = "sim-24h-session"
        val hourMs = 3_600_000L
        val session = RecordingSessionEntity(
            sessionId = sid,
            title = "Simulated 24h Holter",
            startTimestampMs = startMs,
            durationSeconds = 24L * 3600L,
            totalBeats = 0,
            svebCount = 0,
            vebCount = 0,
            coupletCount = 0,
            meanHr = 70,
            minHr = 52,
            maxHr = 128,
            sdnnMs = 0f,
            longestPauseMs = 0f,
            status = RecordingSessionStatus.COMPLETE,
            lastUpdatedMs = startMs + 24L * hourMs,
            recordedDurationSeconds = 24L * 3600L,
            analyzableDurationSeconds = 24L * 3600L - 600L,
            totalGapDurationMs = 600_000L,
            gapCount = 1
        )
        repo.saveSession(session)

        // Populate 1 beat bucket/hour for all 24 hours (including hour 0, hour 12, hour 23) + a few representative ECG/HR chunks
        val beatsBatch = ArrayList<BeatRecordEntity>(24 * 6)
        for (h in 0 until 24) {
            val hourBase = startMs + h * hourMs
            val chunkSamples = List(130) { i -> EcgSample(hourBase + (i * 1000L) / 130L, 120f, 0.12f) }
            repo.insertEcgChunk(sid, h.toLong(), chunkSamples)
            repo.insertAccChunk(sid, h.toLong(), listOf(AccSample(hourBase, 0, 0, 1000)))
            repo.insertHrChunk(sid, h.toLong(), listOf(HrLogSample(hourBase, 65 + (h % 20), true)))

            for (b in 0 until 5) {
                val type = when {
                    h == 0 && b == 1 -> BeatType.VEB.name
                    h == 12 && b == 2 -> BeatType.SVEB.name
                    h == 23 && b == 3 -> BeatType.VEB.name
                    else -> BeatType.NORMAL.name
                }
                beatsBatch.add(
                    BeatRecordEntity(
                        sessionId = sid,
                        timestampMs = hourBase + 10_000L + b * 850L,
                        beatType = type,
                        rrIntervalMs = if (h == 12 && b == 0) 500f else if (h == 3 && b == 0) 1150f else 850f,
                        qrsWidthMs = if (type == BeatType.VEB.name) 135f else 88f,
                        stElevationMv = 0.02f,
                        rAmplitudeMv = 1.1f
                    )
                )
            }
        }
        repo.insertBeatsIgnore(beatsBatch)

        // Events at hour 0, hour 12, and hour 23 (must ALL be included, NOT just the last 60 min!)
        repo.logDetectionEvents(
            listOf(
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = startMs + 10_850L,
                    eventType = RhythmEventType.PVC_ISOLATED.name,
                    hrBpm = 71,
                    rrIntervalMs = 850f,
                    rAmplitudeMv = 1.1f,
                    description = "Hour 0 PVC"
                ),
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = startMs + 12L * hourMs + 11_700L,
                    eventType = RhythmEventType.NS_SVT.name,
                    hrBpm = 148,
                    rrIntervalMs = 405f,
                    rAmplitudeMv = 1.0f,
                    description = "Hour 12 NS-SVT"
                ),
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = startMs + 23L * hourMs + 12_550L,
                    eventType = RhythmEventType.PVC_ISOLATED.name,
                    hrBpm = 70,
                    rrIntervalMs = 850f,
                    rAmplitudeMv = 1.1f,
                    description = "Hour 23 PVC"
                )
            )
        )
        repo.insertGapIgnore(
            GapRecordEntity(
                sessionId = sid,
                startTimestampMs = startMs + 6L * hourMs,
                endTimestampMs = startMs + 6L * hourMs + 600_000L,
                durationMs = 600_000L,
                reason = "BLE_DROPOUT"
            )
        )

        // Full-session SQL aggregates cover all 24 hours
        val beatCounts = repo.getBeatCountsByType(sid)
        assertEquals(120, repo.getTotalCleanBeatCount(sid))
        assertEquals(2, beatCounts[BeatType.VEB.name])
        assertEquals(1, beatCounts[BeatType.SVEB.name])

        val eventCounts = repo.getEventCountsByType(sid)
        assertEquals("Hour 0 and Hour 23 PVCs must both be counted", 2, eventCounts[RhythmEventType.PVC_ISOLATED.name])
        assertEquals("Hour 12 NS-SVT must be counted", 1, eventCounts[RhythmEventType.NS_SVT.name])

        // 24 hourly buckets returned
        val beatBuckets = repo.getHourlyBeatBuckets(sid, startMs, hourMs)
        val eventBuckets = repo.getHourlyEventBuckets(sid, startMs, hourMs).associateBy { it.bucketIndex }
        assertEquals(24, beatBuckets.size)
        assertEquals(1, beatBuckets.first { it.bucketIndex == 0L }.pvcCount)
        assertEquals(1, beatBuckets.first { it.bucketIndex == 23L }.pvcCount)
        assertEquals(1, eventBuckets[12L]?.svtCount)

        // Paged reads work cleanly across all pages
        val page1 = repo.getBeatsPage(sid, limit = 50, offset = 0)
        val page2 = repo.getBeatsPage(sid, limit = 50, offset = 50)
        val page3 = repo.getBeatsPage(sid, limit = 50, offset = 100)
        assertEquals(50, page1.size)
        assertEquals(50, page2.size)
        assertEquals(20, page3.size)
        assertEquals(3, repo.getDetectionLogsPage(sid, limit = 10, offset = 0).size)

        // Streaming CSV export writes all 4 files (ECG, ACC, HR, GAPS)
        val exportRes = HolterDataExporter.exportSessionFromRepositoryToDirectory(tempExportDir, repo, session)
        assertEquals(24 * 130, exportRes.ecgRows)
        assertEquals(24, exportRes.accRows)
        assertEquals(24, exportRes.hrRows)
        assertEquals(1, exportRes.gapRows)
        assertNotNull(exportRes.gapsFileName)

        // Paged PDF export renders all 24 hourly rows + lead strip pages
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val hourlyStats = beatBuckets.map { bb ->
            val eb = eventBuckets[bb.bucketIndex]
            val bStart = startMs + bb.bucketIndex * hourMs
            val bEnd = bStart + hourMs
            HourlyHolterStat(
                intervalLabel = "${timeFmt.format(Date(bStart))}-${timeFmt.format(Date(bEnd))}",
                startMs = bStart,
                endMs = bEnd,
                totalBeats = bb.totalBeats,
                minHr = bb.minHr ?: 0,
                meanHr = bb.avgHr?.roundToInt() ?: 0,
                maxHr = bb.maxHr ?: 0,
                pvcCount = bb.pvcCount,
                pacCount = bb.pacCount,
                svtCount = eb?.svtCount ?: 0,
                pauseCount = eb?.pauseCount ?: 0
            )
        }
        val summary = HolterReportBuilder.build(
            sessionTitle = "Simulated 24h Holter",
            startTimestampMs = startMs,
            durationSeconds = 24L * 3600L,
            sampleRateHz = 130f,
            annotations = emptyList(),
            events = emptyList(),
            snapshots = emptyList(),
            waveAnalysis = null,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = FloatArray(0),
            recordedDurationSeconds = 24L * 3600L,
            analyzableDurationSeconds = 24L * 3600L - 600L,
            totalGapDurationMs = 600_000L,
            gapCount = 1,
            fullSessionMetrics = HolterReportBuilder.FullSessionReportMetrics(
                totalBeats = 120,
                pvcTotal = 2,
                pacTotal = 1,
                minHrBpm = 52,
                minHrTimeMs = startMs + 3L * hourMs,
                meanHrBpm = 70,
                maxHrBpm = 120,
                maxHrTimeMs = startMs + 12L * hourMs,
                pvcCouplets = 0,
                pvcTriplets = 0,
                nsvtEpisodes = 0,
                vtRuns = 0,
                bigeminyEpisodes = 0,
                trigeminyEpisodes = 0,
                atrialRuns = 0,
                nsSvtEpisodes = 1,
                svtEpisodes = 0,
                afibEpisodes = 0,
                pauseCount = 0,
                longestPauseMs = 1150f,
                bradycardiaEpisodes = 0,
                hourlyStats = hourlyStats
            )
        )
        val pdfFile = HolterPdfExporter.exportHolterReportPdfPaged(context, repo, session, summary)
        val pdfText = pdfFile.readText(Charsets.ISO_8859_1)
        assertTrue(pdfText.startsWith("%PDF-1.4"))
        assertTrue("24h PDF should include overflow hourly table page", pdfText.contains("HOURLY RHYTHM & ECTOPY BREAKDOWN"))
        assertTrue("24h PDF should include recorded vs analyzable & gaps", pdfText.contains("Recorded Duration:") && pdfText.contains("Analyzable Duration:") && pdfText.contains("Signal Gaps:"))
    }

    @Test
    fun testWakeLockRenewalTracker24hTo48hAndReleaseOnStop() {
        val tracker = WakeLockRenewalTracker()
        val hour = 60L * 60L * 1000L
        val t0 = 1_000_000L

        assertEquals(WakeLockAction.ACQUIRE, tracker.evaluate(shouldHold = true, nowMs = t0, isSystemLockHeld = false))
        assertEquals(WakeLockAction.NONE, tracker.evaluate(shouldHold = true, nowMs = t0 + 5 * hour + 59 * 60_000L, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 6 * hour, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 12 * hour, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 18 * hour, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 24 * hour, isSystemLockHeld = true))
        // Re-acquires immediately if OS dropped the lock
        assertEquals(WakeLockAction.ACQUIRE, tracker.evaluate(shouldHold = true, nowMs = t0 + 25 * hour, isSystemLockHeld = false))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 31 * hour, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 37 * hour, isSystemLockHeld = true))
        assertEquals(WakeLockAction.RENEW, tracker.evaluate(shouldHold = true, nowMs = t0 + 43 * hour, isSystemLockHeld = true))
        assertEquals(7, tracker.renewCount)

        // Release deterministically on Stop
        assertEquals(WakeLockAction.RELEASE, tracker.evaluate(shouldHold = false, nowMs = t0 + 48 * hour, isSystemLockHeld = true))
        assertEquals(1, tracker.releaseCount)
        assertEquals(WakeLockAction.NONE, tracker.evaluate(shouldHold = false, nowMs = t0 + 48 * hour + 60_000L, isSystemLockHeld = false))
    }

    private fun synthesizeSinusBeatMv(timeSec: Double, hrBpm: Double): Float {
        val period = 60.0 / hrBpm
        val phase = timeSec % period
        val p = 0.14 * exp(-((phase - 0.12) * (phase - 0.12)) / (2 * 0.018 * 0.018))
        val q = -0.15 * exp(-((phase - 0.255) * (phase - 0.255)) / (2 * 0.006 * 0.006))
        val r = 1.25 * exp(-((phase - 0.28) * (phase - 0.28)) / (2 * 0.011 * 0.011))
        val s = -0.25 * exp(-((phase - 0.305) * (phase - 0.305)) / (2 * 0.008 * 0.008))
        val t = 0.32 * exp(-((phase - 0.50) * (phase - 0.50)) / (2 * 0.036 * 0.036))
        return (p + q + r + s + t).toFloat()
    }

    private fun createInMemoryRepository(): EcgRepository {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        roomDb = db
        return EcgRepository.from(db)
    }
}
