package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ble.HolterSessionRecorder
import com.example.data.AppDatabase
import com.example.data.EcgRepository
import com.example.data.HolterChunkCodec
import com.example.data.HolterDataExporter
import com.example.data.RecordingSessionEntity
import com.example.data.RecordingSessionStatus
import com.example.model.AccSample
import com.example.model.EcgSample
import com.example.model.HrLogSample
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingRecoveryAndMigrationTest {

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
        dbFile = File(context.cacheDir, "migration_test_${System.nanoTime()}.db")
        tempExportDir = File(context.cacheDir, "holter_export_${System.nanoTime()}")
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
    fun testMigration2To3PreservesExistingRecordingsAndAddsChunkTables() = runBlocking {
        // Build an exact v2 SQLite database before opening with Room v3
        val v2StartMs = 1765000000000L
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
                'legacy-v2-session', 'Legacy Holter Session', $v2StartMs, 120,
                150, 2, 1, 0, 75, 62, 92, 42.5, 1100.0, 130.0, NULL, 'Pre-migration note'
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            INSERT INTO `ecg_data_points` (`sessionId`, `sequenceIndex`, `timestampMs`, `rawMicrovolts`, `filteredMv`)
            VALUES ('legacy-v2-session', 0, $v2StartMs, 512.0, 0.512),
                   ('legacy-v2-session', 1, ${v2StartMs + 8L}, 640.0, 0.640)
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            INSERT INTO `detection_logs` (`sessionId`, `timestampMs`, `eventType`, `hrBpm`, `rrIntervalMs`, `rAmplitudeMv`, `description`, `severity`)
            VALUES ('legacy-v2-session', ${v2StartMs + 1000L}, 'VEB', 75, 800.0, 1.2, 'Legacy VEB', 'WARNING')
            """.trimIndent()
        )
        rawDb.version = 2
        rawDb.close()

        // Reopen with Room v5 and real MIGRATION_2_3 + MIGRATION_3_4 + MIGRATION_4_5
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6
            )
            .allowMainThreadQueries()
            .build()
        roomDb = db
        val repo = EcgRepository.from(db)

        val migrated = repo.getSessionById("legacy-v2-session")
        assertNotNull(migrated)
        assertEquals("Legacy Holter Session", migrated!!.title)
        assertEquals("Pre-migration note", migrated.notes)
        assertEquals(RecordingSessionStatus.COMPLETE, migrated.status)
        assertEquals(v2StartMs + 120_000L, migrated.lastUpdatedMs)
        assertEquals(150, migrated.totalBeats)

        val legacyPoints = repo.getDataPointsForSession("legacy-v2-session")
        assertEquals(2, legacyPoints.size)
        assertEquals(512.0f, legacyPoints[0].rawMicrovolts, 0.01f)

        val latestFallback = repo.getLatestEcgSamples("legacy-v2-session", maxSamples = 10)
        assertEquals(2, latestFallback.size)

        val legacyLogs = repo.getDetectionLogsList("legacy-v2-session")
        assertEquals(1, legacyLogs.size)
        assertEquals("VEB", legacyLogs[0].eventType)

        // Verify new chunk tables accept inserts and round-trip cleanly
        val ecgChunk = listOf(EcgSample(v2StartMs, 250f, 0.25f))
        val accChunk = listOf(AccSample(v2StartMs, 10, -20, 980))
        val hrChunk = listOf(HrLogSample(v2StartMs, 74, true))
        repo.insertEcgChunk("new-v3-session", 0L, ecgChunk)
        repo.insertAccChunk("new-v3-session", 0L, accChunk)
        repo.insertHrChunk("new-v3-session", 0L, hrChunk)

        assertEquals(1L, repo.getTotalEcgSampleCount("new-v3-session"))
        assertEquals(1L, repo.getTotalAccSampleCount("new-v3-session"))
        assertEquals(1L, repo.getTotalHrSampleCount("new-v3-session"))
    }

    @Test
    fun testHolterChunkCodecRoundTripAndCorruptionSafety() {
        val base = 1765001000000L
        val ecgIn = listOf(
            EcgSample(base, 123.5f, 0.1235f),
            EcgSample(base + 8L, Float.NaN, Float.POSITIVE_INFINITY)
        )
        val ecgOut = HolterChunkCodec.decodeEcg(HolterChunkCodec.encodeEcg(ecgIn))
        assertEquals(2, ecgOut.size)
        assertEquals(base, ecgOut[0].timestampMs)
        assertEquals(123.5f, ecgOut[0].microvolts, 0.01f)
        assertEquals(0f, ecgOut[1].microvolts, 0.0f)
        assertEquals(0f, ecgOut[1].filteredMv, 0.0f)

        val accIn = listOf(AccSample(base, 12, -34, 995))
        val accOut = HolterChunkCodec.decodeAcc(HolterChunkCodec.encodeAcc(accIn))
        assertEquals(1, accOut.size)
        assertEquals(12, accOut[0].xMg)
        assertEquals(-34, accOut[0].yMg)
        assertEquals(995, accOut[0].zMg)

        val hrIn = listOf(
            HrLogSample(base, 72, true),
            HrLogSample(base + 1000L, 73, false),
            HrLogSample(base + 2000L, 74, null)
        )
        val hrOut = HolterChunkCodec.decodeHr(HolterChunkCodec.encodeHr(hrIn))
        assertEquals(3, hrOut.size)
        assertEquals(true, hrOut[0].skinContact)
        assertEquals(false, hrOut[1].skinContact)
        assertNull(hrOut[2].skinContact)

        // Truncated or wrong-version payloads fail safely
        assertTrue(HolterChunkCodec.decodeEcg(byteArrayOf(1, 2, 3)).isEmpty())
        val badVersion = HolterChunkCodec.encodeEcg(ecgIn).apply { this[0] = 99 }
        assertTrue(HolterChunkCodec.decodeEcg(badVersion).isEmpty())
    }

    @Test
    fun testChunkedRecordingLifecycleAndMemoryBounds() = runBlocking {
        val repo = createInMemoryRepository()
        val recorder = HolterSessionRecorder(context, repo)
        val startMs = 1765002000000L

        val started = recorder.startRecording(startTimeMs = startMs)
        assertEquals(RecordingSessionStatus.RECORDING, started.status)
        assertEquals(RecordingSessionStatus.RECORDING, repo.getSessionById(started.sessionId)?.status)

        // Feed 70 s of ECG (9,100 samples @ 130 Hz) and ACC (3,500 samples @ 50 Hz)
        val totalEcg = 70 * 130
        for (i in 0 until totalEcg) {
            val ts = startMs + (i * 1000L) / 130L
            val mv = (sin(i * 0.15) * 0.4).toFloat()
            val flushed = recorder.onEcgSample(
                sample = EcgSample(ts, mv * 1000f, mv),
                heartRateBpm = 72,
                skinContact = true
            )
            if (flushed) recorder.flushPendingChunks(flushAll = false)
        }
        val totalAcc = 70 * 50
        for (i in 0 until totalAcc) {
            val ts = startMs + (i * 20L)
            val flushed = recorder.onAccSample(AccSample(ts, 5, -10, 990))
            if (flushed) recorder.flushPendingChunks(flushAll = false)
        }

        // Strict 60-second RAM caps
        assertTrue(
            "ECG ring exceeded 60 s cap: ${recorder.getLiveEcgSize()}",
            recorder.getLiveEcgSize() <= HolterSessionRecorder.MAX_LIVE_ECG_SAMPLES
        )
        assertTrue(
            "ACC ring exceeded 60 s cap: ${recorder.getLiveAccSize()}",
            recorder.getLiveAccSize() <= HolterSessionRecorder.MAX_LIVE_ACC_SAMPLES
        )

        val completed = recorder.stopRecording(bleContactDetected = true)
        assertNotNull(completed)
        assertEquals(RecordingSessionStatus.COMPLETE, completed!!.status)
        assertEquals(totalEcg.toLong(), completed.ecgSampleCount)
        assertEquals(totalAcc.toLong(), completed.accSampleCount)
        assertTrue(completed.durationSeconds >= 69L)
        assertTrue(repo.getEcgChunkCount(started.sessionId) >= 7L)
        assertTrue(repo.getAccChunkIndices(started.sessionId).size >= 7)
        recorder.release()
    }

    @Test
    fun testRecoverOrphanedSessionsMarksRecoveredAndKeepsVisible() = runBlocking {
        val repo = createInMemoryRepository()
        val startMs = 1765003000000L
        val sid = "orphaned-session-1"

        // Simulate a RECORDING session that flushed 2 chunks before a hard crash
        repo.saveSession(
            RecordingSessionEntity(
                sessionId = sid,
                title = "Crashed Holter",
                startTimestampMs = startMs,
                durationSeconds = 0L,
                totalBeats = 0,
                svebCount = 0,
                vebCount = 0,
                coupletCount = 0,
                meanHr = 0,
                minHr = 0,
                maxHr = 0,
                sdnnMs = 0f,
                longestPauseMs = 0f,
                status = RecordingSessionStatus.RECORDING,
                lastUpdatedMs = startMs
            )
        )
        val chunk0 = List(1300) { i -> EcgSample(startMs + (i * 1000L) / 130L, 100f, 0.1f) }
        val chunk1 = List(1300) { i -> EcgSample(startMs + 10_000L + (i * 1000L) / 130L, 120f, 0.12f) }
        repo.insertEcgChunk(sid, 0L, chunk0)
        repo.insertEcgChunk(sid, 1L, chunk1)
        repo.insertAccChunk(sid, 0L, List(500) { i -> AccSample(startMs + i * 20L, 0, 0, 1000) })

        val recorder = HolterSessionRecorder(context, repo)
        val recovered = recorder.recoverOrphanedSessions()
        assertEquals(1, recovered.size)
        val rec = recovered.first()
        assertEquals(RecordingSessionStatus.RECOVERED, rec.status)
        assertEquals(2600L, rec.ecgSampleCount)
        assertEquals(500L, rec.accSampleCount)
        assertTrue(rec.durationSeconds >= 19L)
        assertTrue(rec.notes.contains("Recovered", ignoreCase = true))

        val visible = repo.allSessions.first()
        assertTrue(visible.any { it.sessionId == sid && it.status == RecordingSessionStatus.RECOVERED })
        recorder.release()
    }

    @Test
    fun testResumeActiveSessionAfterProcessKillContinuesChunkIndices() = runBlocking {
        val repo = createInMemoryRepository()
        val startMs = 1765004000000L

        // Recorder 1 starts and flushes 2 chunks, then "dies" without stopRecording()
        val recorder1 = HolterSessionRecorder(context, repo)
        val started = recorder1.startRecording(startTimeMs = startMs, customSessionId = "resume-session-1")
        for (i in 0 until 2600) {
            val ts = startMs + (i * 1000L) / 130L
            recorder1.onEcgSample(EcgSample(ts, 200f, 0.2f), heartRateBpm = 70, skinContact = true)
        }
        recorder1.flushPendingChunks(flushAll = true)
        assertEquals(2600L, repo.getTotalEcgSampleCount(started.sessionId))
        val preKillIndices = repo.getEcgChunkIndices(started.sessionId)
        assertTrue(preKillIndices.isNotEmpty())
        recorder1.release()

        // Recorder 2 simulates a fresh process restart
        val recorder2 = HolterSessionRecorder(context, repo)
        val resumed = recorder2.resumeActiveSessionIfPresent()
        assertNotNull(resumed)
        assertEquals("resume-session-1", resumed!!.sessionId)
        assertTrue(recorder2.isRecording.value)

        // Append more samples after restart and finish cleanly
        for (i in 2600 until 3900) {
            val ts = startMs + (i * 1000L) / 130L
            recorder2.onEcgSample(EcgSample(ts, 300f, 0.3f), heartRateBpm = 75, skinContact = true)
        }
        val completed = recorder2.stopRecording(bleContactDetected = true)
        assertNotNull(completed)
        assertEquals(RecordingSessionStatus.COMPLETE, completed!!.status)
        assertEquals(3900L, completed.ecgSampleCount)
        assertFalse(recorder2.isRecording.value)

        val finalIndices = repo.getEcgChunkIndices("resume-session-1")
        assertEquals(finalIndices.distinct().size, finalIndices.size)
        assertTrue(finalIndices.size > preKillIndices.size)
        assertTrue(finalIndices.containsAll(preKillIndices))
        recorder2.release()
    }

    @Test
    fun testStreamingExportFromRoomChunksProducesAllCsvFiles() = runBlocking {
        val repo = createInMemoryRepository()
        val startMs = 1765005000000L
        val sid = "export-chunk-session"
        val session = RecordingSessionEntity(
            sessionId = sid,
            title = "Export Test",
            startTimestampMs = startMs,
            durationSeconds = 20L,
            totalBeats = 20,
            svebCount = 0,
            vebCount = 0,
            coupletCount = 0,
            meanHr = 70,
            minHr = 68,
            maxHr = 74,
            sdnnMs = 20f,
            longestPauseMs = 900f,
            status = RecordingSessionStatus.COMPLETE,
            lastUpdatedMs = startMs + 20_000L,
            ecgSampleCount = 6,
            accSampleCount = 4
        )
        repo.saveSession(session)
        repo.insertEcgChunk(
            sid,
            0L,
            listOf(
                EcgSample(startMs, 100f, 0.1f),
                EcgSample(startMs + 8L, 110f, 0.11f),
                EcgSample(startMs + 16L, 120f, 0.12f)
            )
        )
        repo.insertEcgChunk(
            sid,
            1L,
            listOf(
                EcgSample(startMs + 10_000L, 130f, 0.13f),
                EcgSample(startMs + 10_008L, 140f, 0.14f),
                EcgSample(startMs + 10_016L, 150f, 0.15f)
            )
        )
        repo.insertAccChunk(
            sid,
            0L,
            listOf(AccSample(startMs, 1, 2, 1000), AccSample(startMs + 20L, 3, 4, 999))
        )
        repo.insertAccChunk(
            sid,
            1L,
            listOf(AccSample(startMs + 10_000L, 5, 6, 998), AccSample(startMs + 10_020L, 7, 8, 997))
        )
        repo.insertHrChunk(
            sid,
            0L,
            listOf(HrLogSample(startMs, 70, true), HrLogSample(startMs + 10_000L, 72, true))
        )

        val res = HolterDataExporter.exportSessionFromRepositoryToDirectory(tempExportDir, repo, session)
        assertEquals(6, res.ecgRows)
        assertEquals(4, res.accRows)
        assertEquals(2, res.hrRows)

        val outDir = File(res.folderDisplayPath)
        val ecgLines = File(outDir, res.ecgFileName).readLines()
        val accLines = File(outDir, res.accFileName).readLines()
        val hrLines = File(outDir, res.hrFileName).readLines()
        assertEquals(7, ecgLines.size) // header + 6 rows across 2 chunks
        assertEquals(5, accLines.size) // header + 4 rows across 2 chunks
        assertEquals(3, hrLines.size)  // header + 2 rows
    }

    private fun createInMemoryRepository(): EcgRepository {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        roomDb = db
        return EcgRepository.from(db)
    }
}
