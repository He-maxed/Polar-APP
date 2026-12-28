package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ble.HealthAlertTracker
import com.example.ble.HealthAlertType
import com.example.data.AppDatabase
import com.example.data.BeatRecordEntity
import com.example.data.DetectionLogEntity
import com.example.data.EcgRepository
import com.example.data.HolterChunkCodec
import com.example.data.RecordingSessionEntity
import com.example.data.RecordingSessionStatus
import com.example.data.SymptomEntryEntity
import com.example.dsp.HolterReportBuilder
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.model.SymptomEntry
import com.example.report.HolterPdfExporter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class SymptomAndAlertTest {

    private lateinit var context: Context
    private lateinit var dbFile: File
    private var roomDb: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbFile = File(context.cacheDir, "symptom_v5_test_${System.nanoTime()}.db")
    }

    @After
    fun tearDown() {
        roomDb?.close()
        roomDb = null
        if (dbFile.exists()) dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    @Test
    fun testMigration4To5PreservesDataAndCreatesSymptomTable() = runBlocking {
        val startMs = 1766500000000L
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
                `recordedDurationSeconds` INTEGER NOT NULL DEFAULT 0,
                `analyzableDurationSeconds` INTEGER NOT NULL DEFAULT 0,
                `totalGapDurationMs` INTEGER NOT NULL DEFAULT 0,
                `gapCount` INTEGER NOT NULL DEFAULT 0,
                `analysisCursorMs` INTEGER NOT NULL DEFAULT 0,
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
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_ecg_data_points_sessionId_sequenceIndex` ON `ecg_data_points` (`sessionId`, `sequenceIndex`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_ecg_data_points_sessionId_timestampMs` ON `ecg_data_points` (`sessionId`, `timestampMs`)")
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
        rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_chunkIndex` ON `ecg_chunks` (`sessionId`, `chunkIndex`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_startTimestampMs_endTimestampMs` ON `ecg_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)")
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
        rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_chunkIndex` ON `acc_chunks` (`sessionId`, `chunkIndex`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_startTimestampMs_endTimestampMs` ON `acc_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)")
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
        rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_chunkIndex` ON `hr_chunks` (`sessionId`, `chunkIndex`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_startTimestampMs_endTimestampMs` ON `hr_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)")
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
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_logs_sessionId_timestampMs` ON `detection_logs` (`sessionId`, `timestampMs`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_logs_eventType` ON `detection_logs` (`eventType`)")
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `beat_records` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `timestampMs` INTEGER NOT NULL,
                `beatType` TEXT NOT NULL,
                `rrIntervalMs` REAL NOT NULL,
                `qrsWidthMs` REAL NOT NULL,
                `stElevationMv` REAL NOT NULL,
                `rAmplitudeMv` REAL NOT NULL,
                `isCouplet` INTEGER NOT NULL,
                `isTriplet` INTEGER NOT NULL,
                `isBigeminy` INTEGER NOT NULL,
                `isTrigeminy` INTEGER NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_beat_records_sessionId_timestampMs` ON `beat_records` (`sessionId`, `timestampMs`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_beat_records_sessionId_beatType_timestampMs` ON `beat_records` (`sessionId`, `beatType`, `timestampMs`)")
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `session_gaps` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `sessionId` TEXT NOT NULL,
                `startTimestampMs` INTEGER NOT NULL,
                `endTimestampMs` INTEGER NOT NULL,
                `durationMs` INTEGER NOT NULL,
                `reason` TEXT NOT NULL
            )
            """.trimIndent()
        )
        rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_session_gaps_sessionId_startTimestampMs` ON `session_gaps` (`sessionId`, `startTimestampMs`)")
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_session_gaps_sessionId_startTimestampMs_endTimestampMs` ON `session_gaps` (`sessionId`, `startTimestampMs`, `endTimestampMs`)")

        rawDb.execSQL(
            """
            INSERT INTO `recording_sessions` VALUES (
                'v4-session', 'V4 Holter', $startMs, 300,
                350, 0, 1, 0, 72, 65, 95, 38.0, 980.0, 130.0, NULL, 'Kept from v4',
                'COMPLETE', ${startMs + 300_000L}, 39000, 15000, 300, 290, 10000, 1, ${startMs + 300_000L}
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            INSERT INTO `beat_records` (`sessionId`, `timestampMs`, `beatType`, `rrIntervalMs`, `qrsWidthMs`, `stElevationMv`, `rAmplitudeMv`, `isCouplet`, `isTriplet`, `isBigeminy`, `isTrigeminy`)
            VALUES ('v4-session', ${startMs + 1000L}, 'NORMAL', 830.0, 90.0, 0.0, 1.2, 0, 0, 0, 0)
            """.trimIndent()
        )
        rawDb.version = 4
        rawDb.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        roomDb = db
        val repo = EcgRepository.from(db)

        val migrated = repo.getSessionById("v4-session")
        assertNotNull(migrated)
        assertEquals("V4 Holter", migrated!!.title)
        assertEquals(1, repo.getTotalCleanBeatCount("v4-session"))

        // Verify symptom_entries table exists and round-trips
        val insertedId = repo.insertSymptom(
            SymptomEntryEntity(
                sessionId = "v4-session",
                timestampMs = startMs + 50_000L,
                markedAtMs = startMs + 50_000L,
                tag = "Palpitations",
                notes = "Resting",
                severity = "Mild",
                heartRateBpm = 78,
                windowStartMs = startMs + 47_000L,
                sampleRateHz = 130f,
                ecgSnippetPayload = ByteArray(0)
            )
        )
        assertTrue(insertedId > 0L)
        assertEquals(1, repo.getSymptomCountForSession("v4-session"))
    }

    @Test
    fun testSymptomDoesNotChangePacCounts() = runBlocking {
        assertFalse("SYMPTOM_EVENT must not be classified as an arrhythmia", RhythmEventType.SYMPTOM_EVENT.isArrhythmia)

        val repo = createInMemoryRepository()
        val startMs = 1766510000000L
        val sid = "pac-isolation-session"
        repo.saveSession(
            RecordingSessionEntity(
                sessionId = sid,
                title = "PAC Isolation Test",
                startTimestampMs = startMs,
                durationSeconds = 120L,
                totalBeats = 0,
                svebCount = 0,
                vebCount = 0,
                coupletCount = 0,
                meanHr = 70,
                minHr = 65,
                maxHr = 80,
                sdnnMs = 0f,
                longestPauseMs = 0f,
                status = RecordingSessionStatus.COMPLETE,
                lastUpdatedMs = startMs + 120_000L
            )
        )
        repo.insertBeatsIgnore(
            listOf(
                BeatRecordEntity(
                    sessionId = sid,
                    timestampMs = startMs + 1000L,
                    beatType = BeatType.NORMAL.name,
                    rrIntervalMs = 850f,
                    qrsWidthMs = 88f,
                    stElevationMv = 0f,
                    rAmplitudeMv = 1.1f
                )
            )
        )

        // Log 3 patient symptoms using dedicated SYMPTOM_EVENT + symptom_entries
        repeat(3) { i ->
            val ts = startMs + (i + 1) * 10_000L
            repo.insertSymptom(
                SymptomEntryEntity(
                    sessionId = sid,
                    timestampMs = ts,
                    markedAtMs = ts,
                    tag = "Marked Symptom",
                    heartRateBpm = 72
                )
            )
            repo.logDetectionEvent(
                DetectionLogEntity(
                    sessionId = sid,
                    timestampMs = ts,
                    eventType = RhythmEventType.SYMPTOM_EVENT.name,
                    hrBpm = 72,
                    rrIntervalMs = 833f,
                    rAmplitudeMv = 1.0f,
                    description = "Symptom #$i",
                    severity = "INFO"
                )
            )
        }

        val beatCounts = repo.getBeatCountsByType(sid)
        val eventCounts = repo.getEventCountsByType(sid)
        assertEquals(0, beatCounts[BeatType.SVEB.name] ?: 0)
        assertEquals(0, eventCounts[RhythmEventType.PAC_ISOLATED.name] ?: 0)
        assertEquals(3, eventCounts[RhythmEventType.SYMPTOM_EVENT.name] ?: 0)

        val symptomEvents = (1..3).map { i ->
            RhythmEvent(
                id = "sym_$i",
                type = RhythmEventType.SYMPTOM_EVENT,
                startTimestampMs = startMs + i * 10_000L,
                endTimestampMs = startMs + i * 10_000L,
                durationSeconds = 0f,
                details = "Manual symptom",
                sampleStartIndex = 0,
                sampleEndIndex = 0
            )
        }
        val summary = HolterReportBuilder.build(
            sessionTitle = "PAC Isolation Report",
            startTimestampMs = startMs,
            durationSeconds = 120L,
            sampleRateHz = 130f,
            annotations = emptyList(),
            events = symptomEvents,
            snapshots = emptyList(),
            waveAnalysis = null,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = FloatArray(0),
            symptoms = listOf(
                SymptomEntry(id = 1L, sessionId = sid, timestampMs = startMs + 10_000L, tag = "Palpitations")
            )
        )
        assertEquals(0, summary.pacTotal)
        assertEquals(0, summary.pvcTotal)
        assertEquals(1, summary.symptoms.size)
        assertTrue(summary.clinicalFindings.any { it.contains("Patient Symptom Diary") })
    }

    @Test
    fun testSymptomPersistEditBackDateAndPdfExport() = runBlocking {
        val repo = createInMemoryRepository()
        val startMs = 1766520000000L
        val sid = "symptom-pdf-session"
        val session = RecordingSessionEntity(
            sessionId = sid,
            title = "Symptom PDF Holter",
            startTimestampMs = startMs,
            durationSeconds = 900L,
            totalBeats = 10,
            svebCount = 0,
            vebCount = 0,
            coupletCount = 0,
            meanHr = 74,
            minHr = 68,
            maxHr = 88,
            sdnnMs = 30f,
            longestPauseMs = 950f,
            status = RecordingSessionStatus.COMPLETE,
            lastUpdatedMs = startMs + 900_000L,
            recordedDurationSeconds = 900L,
            analyzableDurationSeconds = 900L
        )
        repo.saveSession(session)

        val snippetSamples = List(780) { i ->
            val ts = startMs + 60_000L + (i * 1000L) / 130L
            val mv = (sin(i * 0.25) * 0.6).toFloat()
            EcgSample(ts, mv * 1000f, mv)
        }
        val payload = HolterChunkCodec.encodeEcg(snippetSamples)

        // One-tap mark at markedAtMs = startMs + 660_000L
        val markedAt = startMs + 660_000L
        val id = repo.insertSymptom(
            SymptomEntryEntity(
                sessionId = sid,
                timestampMs = markedAt,
                markedAtMs = markedAt,
                tag = "Marked Symptom",
                notes = "",
                severity = "",
                heartRateBpm = 82,
                windowStartMs = snippetSamples.first().timestampMs,
                sampleRateHz = 130f,
                ecgSnippetPayload = payload
            )
        )

        // Edit details later AND back-date by 10 minutes
        val backDatedTs = markedAt - 10 * 60_000L
        val loaded = repo.getSymptomById(id)!!
        repo.updateSymptom(
            loaded.copy(
                timestampMs = backDatedTs,
                tag = "Dizziness / Presyncope",
                notes = "Felt lightheaded climbing stairs",
                severity = "Moderate"
            )
        )

        val reloadedList = repo.getSymptomsForSession(sid)
        assertEquals(1, reloadedList.size)
        val reloaded = reloadedList.first()
        assertEquals("Dizziness / Presyncope", reloaded.tag)
        assertEquals("Felt lightheaded climbing stairs", reloaded.notes)
        assertEquals("Moderate", reloaded.severity)
        assertEquals(backDatedTs, reloaded.timestampMs)

        val domain = SymptomEntry(
            id = reloaded.id,
            sessionId = reloaded.sessionId,
            timestampMs = reloaded.timestampMs,
            markedAtMs = reloaded.markedAtMs,
            tag = reloaded.tag,
            notes = reloaded.notes,
            severity = reloaded.severity,
            heartRateBpm = reloaded.heartRateBpm,
            windowStartMs = reloaded.windowStartMs,
            sampleRateHz = reloaded.sampleRateHz
        )
        assertTrue("Entry back-dated by 10 min must report isBackDated == true", domain.isBackDated)

        // Paged PDF export loads symptom_entries directly from Room and renders table + ECG strip page
        val summary = HolterReportBuilder.build(
            sessionTitle = "Symptom PDF Holter",
            startTimestampMs = startMs,
            durationSeconds = 900L,
            sampleRateHz = 130f,
            annotations = emptyList(),
            events = emptyList(),
            snapshots = emptyList(),
            waveAnalysis = null,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = FloatArray(0)
        )
        val pdfFile = HolterPdfExporter.exportHolterReportPdfPaged(context, repo, session, summary)
        val pdfText = pdfFile.readText(Charsets.ISO_8859_1)
        assertTrue(pdfText.startsWith("%PDF-1.4"))
        assertTrue("PDF should contain Patient Symptom Diary table", pdfText.contains("PATIENT SYMPTOM DIARY"))
        assertTrue("PDF should contain Patient Symptom ECG Strips page", pdfText.contains("PATIENT SYMPTOM ECG STRIPS"))
        assertTrue("PDF should include symptom tag", pdfText.contains("Dizziness / Presyncope"))
        assertTrue("PDF should include symptom notes", pdfText.contains("Felt lightheaded climbing stairs"))
        assertTrue("PDF should mark back-dated entry", pdfText.contains("Back-dated"))
    }

    @Test
    fun testHealthAlertTrackerThresholdsCooldownAndHysteresis() {
        val tracker = HealthAlertTracker()
        val t0 = 1_000_000L

        // Disconnect > 30 s
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0))
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 29_000L))
        assertTrue(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 30_000L))
        // Must NOT repeat inside 15-min cooldown
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 60_000L))
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 10 * 60_000L))
        // Reconnect clears active condition
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = true, nowMs = t0 + 11 * 60_000L))
        assertFalse(tracker.isConditionActive(HealthAlertType.SENSOR_DISCONNECTED))
        // Fires again only after cooldown window expires
        assertFalse(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 16 * 60_000L))
        assertTrue(tracker.evaluateDisconnect(monitorDisconnect = true, isConnected = false, nowMs = t0 + 16 * 60_000L + 30_000L))

        // Sustained poor skin contact >= 30 s
        assertFalse(tracker.evaluatePoorContact(isConnected = true, hasPoorContact = true, nowMs = t0))
        assertFalse(tracker.evaluatePoorContact(isConnected = true, hasPoorContact = true, nowMs = t0 + 25_000L))
        assertTrue(tracker.evaluatePoorContact(isConnected = true, hasPoorContact = true, nowMs = t0 + 30_000L))
        assertFalse(tracker.evaluatePoorContact(isConnected = true, hasPoorContact = true, nowMs = t0 + 45_000L))

        // Low sensor battery (<= 15%, recovers >= 20%, 30-min cooldown)
        assertFalse(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 16, nowMs = t0))
        assertTrue(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 15, nowMs = t0))
        assertFalse(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 14, nowMs = t0 + 60_000L))
        assertFalse(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 18, nowMs = t0 + 2 * 60_000L))
        assertTrue(tracker.isConditionActive(HealthAlertType.LOW_SENSOR_BATTERY))
        assertFalse(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 20, nowMs = t0 + 3 * 60_000L))
        assertFalse(tracker.isConditionActive(HealthAlertType.LOW_SENSOR_BATTERY))
        assertTrue(tracker.evaluateSensorBattery(isConnected = true, batteryPercent = 15, nowMs = t0 + 31 * 60_000L))

        // Low phone storage (< 200 MB, recovers >= 300 MB, 30-min cooldown)
        val mb = 1024L * 1024L
        assertFalse(tracker.evaluatePhoneStorage(availableBytes = 250L * mb, nowMs = t0))
        assertTrue(tracker.evaluatePhoneStorage(availableBytes = 150L * mb, nowMs = t0))
        assertFalse(tracker.evaluatePhoneStorage(availableBytes = 100L * mb, nowMs = t0 + 60_000L))
        assertFalse(tracker.evaluatePhoneStorage(availableBytes = 250L * mb, nowMs = t0 + 2 * 60_000L))
        assertTrue(tracker.isConditionActive(HealthAlertType.LOW_PHONE_STORAGE))
        assertFalse(tracker.evaluatePhoneStorage(availableBytes = 320L * mb, nowMs = t0 + 3 * 60_000L))
        assertFalse(tracker.isConditionActive(HealthAlertType.LOW_PHONE_STORAGE))
    }

    private fun createInMemoryRepository(): EcgRepository {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        roomDb = db
        return EcgRepository.from(db)
    }
}
