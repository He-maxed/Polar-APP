package com.example.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object RecordingSessionStatus {
    const val RECORDING = "RECORDING"
    const val COMPLETE = "COMPLETE"
    const val RECOVERED = "RECOVERED"
}

/**
 * Metadata table storing overall clinical session parameters, lifecycle status,
 * duration, calculated metrics (SDNN, extrasystole counts, heart rates), and notes.
 */
@Entity(tableName = "recording_sessions")
data class RecordingSessionEntity(
    @PrimaryKey
    val sessionId: String,
    val title: String,
    val startTimestampMs: Long,
    val durationSeconds: Long,
    val totalBeats: Int,
    val svebCount: Int,
    val vebCount: Int,
    val coupletCount: Int,
    val meanHr: Int,
    val minHr: Int,
    val maxHr: Int,
    val sdnnMs: Float,
    val longestPauseMs: Float,
    val sampleRateHz: Float = 130f,
    val rawSamplesCsvPath: String? = null,
    val notes: String = "",
    @ColumnInfo(defaultValue = "'COMPLETE'")
    val status: String = RecordingSessionStatus.COMPLETE,
    @ColumnInfo(defaultValue = "0")
    val lastUpdatedMs: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val ecgSampleCount: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val accSampleCount: Long = 0L
)

/**
 * Legacy per-sample ECG storage retained strictly for backward-compatible reading
 * of existing v2 recordings. New recordings write 10-second BLOB chunks to ecg_chunks.
 */
@Entity(
    tableName = "ecg_data_points",
    indices = [
        Index(value = ["sessionId", "sequenceIndex"]),
        Index(value = ["sessionId", "timestampMs"])
    ]
)
data class EcgDataPointEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val sequenceIndex: Long,
    val timestampMs: Long,
    val rawMicrovolts: Float,
    val filteredMv: Float
)

/**
 * Chunked 10-second ECG BLOB storage designed for 24-48 h Holter recordings
 * without SQLite row explosion or unbounded heap usage.
 */
@Entity(
    tableName = "ecg_chunks",
    indices = [
        Index(value = ["sessionId", "chunkIndex"], unique = true),
        Index(value = ["sessionId", "startTimestampMs", "endTimestampMs"])
    ]
)
data class EcgChunkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val chunkIndex: Long,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val sampleCount: Int,
    val sampleRateHz: Float = 130f,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EcgChunkEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            chunkIndex == other.chunkIndex &&
            startTimestampMs == other.startTimestampMs &&
            endTimestampMs == other.endTimestampMs &&
            sampleCount == other.sampleCount &&
            sampleRateHz == other.sampleRateHz &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + chunkIndex.hashCode()
        result = 31 * result + startTimestampMs.hashCode()
        result = 31 * result + endTimestampMs.hashCode()
        result = 31 * result + sampleCount
        result = 31 * result + sampleRateHz.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Chunked 10-second accelerometer (ACC) BLOB storage for 24-48 h recordings.
 */
@Entity(
    tableName = "acc_chunks",
    indices = [
        Index(value = ["sessionId", "chunkIndex"], unique = true),
        Index(value = ["sessionId", "startTimestampMs", "endTimestampMs"])
    ]
)
data class AccChunkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val chunkIndex: Long,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val sampleCount: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AccChunkEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            chunkIndex == other.chunkIndex &&
            startTimestampMs == other.startTimestampMs &&
            endTimestampMs == other.endTimestampMs &&
            sampleCount == other.sampleCount &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + chunkIndex.hashCode()
        result = 31 * result + startTimestampMs.hashCode()
        result = 31 * result + endTimestampMs.hashCode()
        result = 31 * result + sampleCount
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Chunked 10-second heart rate (HR) BLOB storage for lossless 24-48 h CSV export.
 */
@Entity(
    tableName = "hr_chunks",
    indices = [
        Index(value = ["sessionId", "chunkIndex"], unique = true),
        Index(value = ["sessionId", "startTimestampMs", "endTimestampMs"])
    ]
)
data class HrChunkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val chunkIndex: Long,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val sampleCount: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HrChunkEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            chunkIndex == other.chunkIndex &&
            startTimestampMs == other.startTimestampMs &&
            endTimestampMs == other.endTimestampMs &&
            sampleCount == other.sampleCount &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + chunkIndex.hashCode()
        result = 31 * result + startTimestampMs.hashCode()
        result = 31 * result + endTimestampMs.hashCode()
        result = 31 * result + sampleCount
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Diagnostic and rhythm event detection logs.
 */
@Entity(
    tableName = "detection_logs",
    indices = [
        Index(value = ["sessionId", "timestampMs"]),
        Index(value = ["eventType"])
    ]
)
data class DetectionLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val timestampMs: Long,
    val eventType: String,
    val hrBpm: Int,
    val rrIntervalMs: Float,
    val rAmplitudeMv: Float,
    val description: String,
    val severity: String = "INFO" // INFO, WARNING, CRITICAL
)

@Dao
interface SessionDao {
    @Query("SELECT * FROM recording_sessions ORDER BY startTimestampMs DESC")
    fun getAllSessions(): Flow<List<RecordingSessionEntity>>

    @Query("SELECT * FROM recording_sessions WHERE sessionId = :id LIMIT 1")
    suspend fun getSessionById(id: String): RecordingSessionEntity?

    @Query("SELECT * FROM recording_sessions WHERE status = :status ORDER BY startTimestampMs DESC")
    suspend fun getSessionsByStatus(status: String): List<RecordingSessionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: RecordingSessionEntity)

    @Update
    suspend fun updateSession(session: RecordingSessionEntity)

    @Query(
        """
        UPDATE recording_sessions
        SET durationSeconds = :durationSeconds,
            lastUpdatedMs = :lastUpdatedMs,
            ecgSampleCount = :ecgSampleCount,
            accSampleCount = :accSampleCount
        WHERE sessionId = :sessionId
        """
    )
    suspend fun updateSessionProgress(
        sessionId: String,
        durationSeconds: Long,
        lastUpdatedMs: Long,
        ecgSampleCount: Long,
        accSampleCount: Long
    )

    @Query(
        """
        UPDATE recording_sessions
        SET status = :status,
            durationSeconds = :durationSeconds,
            lastUpdatedMs = :lastUpdatedMs,
            ecgSampleCount = :ecgSampleCount,
            accSampleCount = :accSampleCount,
            notes = :notes
        WHERE sessionId = :sessionId
        """
    )
    suspend fun updateSessionStatusAndCounts(
        sessionId: String,
        status: String,
        durationSeconds: Long,
        lastUpdatedMs: Long,
        ecgSampleCount: Long,
        accSampleCount: Long,
        notes: String
    )

    @Delete
    suspend fun deleteSession(session: RecordingSessionEntity)

    @Query("DELETE FROM recording_sessions WHERE sessionId = :id")
    suspend fun deleteSessionById(id: String)
}

@Dao
interface EcgDataPointDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(points: List<EcgDataPointEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(point: EcgDataPointEntity)

    @Query("SELECT * FROM ecg_data_points WHERE sessionId = :sessionId ORDER BY sequenceIndex ASC")
    fun getDataPointsFlow(sessionId: String): Flow<List<EcgDataPointEntity>>

    @Query("SELECT * FROM ecg_data_points WHERE sessionId = :sessionId ORDER BY sequenceIndex ASC")
    suspend fun getDataPointsList(sessionId: String): List<EcgDataPointEntity>

    @Query("SELECT * FROM ecg_data_points WHERE sessionId = :sessionId AND timestampMs BETWEEN :fromMs AND :toMs ORDER BY sequenceIndex ASC")
    suspend fun getDataPointsRange(sessionId: String, fromMs: Long, toMs: Long): List<EcgDataPointEntity>

    @Query("SELECT MIN(timestampMs) FROM ecg_data_points WHERE sessionId = :sessionId")
    suspend fun getMinTimestamp(sessionId: String): Long?

    @Query("SELECT MAX(timestampMs) FROM ecg_data_points WHERE sessionId = :sessionId")
    suspend fun getMaxTimestamp(sessionId: String): Long?

    @Query("SELECT COUNT(*) FROM ecg_data_points WHERE sessionId = :sessionId")
    suspend fun getDataPointCount(sessionId: String): Long

    @Query("DELETE FROM ecg_data_points WHERE sessionId = :sessionId")
    suspend fun deleteDataPointsForSession(sessionId: String)
}

@Dao
interface EcgChunkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunk(chunk: EcgChunkEntity)

    @Query("SELECT * FROM ecg_chunks WHERE sessionId = :sessionId AND chunkIndex = :chunkIndex LIMIT 1")
    suspend fun getChunkByIndex(sessionId: String, chunkIndex: Long): EcgChunkEntity?

    @Query("SELECT chunkIndex FROM ecg_chunks WHERE sessionId = :sessionId ORDER BY chunkIndex ASC")
    suspend fun getChunkIndices(sessionId: String): List<Long>

    @Query("SELECT * FROM ecg_chunks WHERE sessionId = :sessionId AND endTimestampMs >= :fromMs AND startTimestampMs <= :toMs ORDER BY chunkIndex ASC")
    suspend fun getChunksOverlappingRange(sessionId: String, fromMs: Long, toMs: Long): List<EcgChunkEntity>

    @Query("SELECT * FROM ecg_chunks WHERE sessionId = :sessionId ORDER BY chunkIndex DESC LIMIT :limit")
    suspend fun getLatestChunks(sessionId: String, limit: Int): List<EcgChunkEntity>

    @Query("SELECT COUNT(*) FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun getChunkCount(sessionId: String): Long

    @Query("SELECT MAX(chunkIndex) FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun getMaxChunkIndex(sessionId: String): Long?

    @Query("SELECT COALESCE(SUM(sampleCount), 0) FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun getTotalSampleCount(sessionId: String): Long

    @Query("SELECT MIN(startTimestampMs) FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun getMinTimestamp(sessionId: String): Long?

    @Query("SELECT MAX(endTimestampMs) FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun getMaxTimestamp(sessionId: String): Long?

    @Query("DELETE FROM ecg_chunks WHERE sessionId = :sessionId")
    suspend fun deleteChunksForSession(sessionId: String)
}

@Dao
interface AccChunkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunk(chunk: AccChunkEntity)

    @Query("SELECT * FROM acc_chunks WHERE sessionId = :sessionId AND chunkIndex = :chunkIndex LIMIT 1")
    suspend fun getChunkByIndex(sessionId: String, chunkIndex: Long): AccChunkEntity?

    @Query("SELECT chunkIndex FROM acc_chunks WHERE sessionId = :sessionId ORDER BY chunkIndex ASC")
    suspend fun getChunkIndices(sessionId: String): List<Long>

    @Query("SELECT COUNT(*) FROM acc_chunks WHERE sessionId = :sessionId")
    suspend fun getChunkCount(sessionId: String): Long

    @Query("SELECT MAX(chunkIndex) FROM acc_chunks WHERE sessionId = :sessionId")
    suspend fun getMaxChunkIndex(sessionId: String): Long?

    @Query("SELECT COALESCE(SUM(sampleCount), 0) FROM acc_chunks WHERE sessionId = :sessionId")
    suspend fun getTotalSampleCount(sessionId: String): Long

    @Query("DELETE FROM acc_chunks WHERE sessionId = :sessionId")
    suspend fun deleteChunksForSession(sessionId: String)
}

@Dao
interface HrChunkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunk(chunk: HrChunkEntity)

    @Query("SELECT * FROM hr_chunks WHERE sessionId = :sessionId AND chunkIndex = :chunkIndex LIMIT 1")
    suspend fun getChunkByIndex(sessionId: String, chunkIndex: Long): HrChunkEntity?

    @Query("SELECT chunkIndex FROM hr_chunks WHERE sessionId = :sessionId ORDER BY chunkIndex ASC")
    suspend fun getChunkIndices(sessionId: String): List<Long>

    @Query("SELECT COUNT(*) FROM hr_chunks WHERE sessionId = :sessionId")
    suspend fun getChunkCount(sessionId: String): Long

    @Query("SELECT MAX(chunkIndex) FROM hr_chunks WHERE sessionId = :sessionId")
    suspend fun getMaxChunkIndex(sessionId: String): Long?

    @Query("SELECT COALESCE(SUM(sampleCount), 0) FROM hr_chunks WHERE sessionId = :sessionId")
    suspend fun getTotalSampleCount(sessionId: String): Long

    @Query("DELETE FROM hr_chunks WHERE sessionId = :sessionId")
    suspend fun deleteChunksForSession(sessionId: String)
}

@Dao
interface DetectionLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: DetectionLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(logs: List<DetectionLogEntity>)

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    fun getLogsForSession(sessionId: String): Flow<List<DetectionLogEntity>>

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    suspend fun getLogsList(sessionId: String): List<DetectionLogEntity>

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId AND timestampMs BETWEEN :fromMs AND :toMs ORDER BY timestampMs ASC")
    suspend fun getLogsRange(sessionId: String, fromMs: Long, toMs: Long): List<DetectionLogEntity>

    @Query("SELECT * FROM detection_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun getRecentLogs(limit: Int = 100): Flow<List<DetectionLogEntity>>

    @Query("DELETE FROM detection_logs WHERE sessionId = :sessionId")
    suspend fun deleteLogsForSession(sessionId: String)
}

@Database(
    entities = [
        RecordingSessionEntity::class,
        EcgDataPointEntity::class,
        EcgChunkEntity::class,
        AccChunkEntity::class,
        HrChunkEntity::class,
        DetectionLogEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun ecgDataPointDao(): EcgDataPointDao
    abstract fun ecgChunkDao(): EcgChunkDao
    abstract fun accChunkDao(): AccChunkDao
    abstract fun hrChunkDao(): HrChunkDao
    abstract fun detectionLogDao(): DetectionLogDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Non-destructive migration from v2 to v3:
         * - Preserves all existing recording_sessions, ecg_data_points, and detection_logs rows.
         * - Adds lifecycle status and sample counter columns to recording_sessions (defaulting existing rows to COMPLETE).
         * - Creates chunked BLOB tables (ecg_chunks, acc_chunks, hr_chunks) with unique (sessionId, chunkIndex) indices.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `status` TEXT NOT NULL DEFAULT 'COMPLETE'"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `lastUpdatedMs` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `ecgSampleCount` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `accSampleCount` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE `recording_sessions` SET `lastUpdatedMs` = `startTimestampMs` + (`durationSeconds` * 1000) WHERE `lastUpdatedMs` = 0"
                )

                db.execSQL(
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
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_chunkIndex` ON `ecg_chunks` (`sessionId`, `chunkIndex`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_ecg_chunks_sessionId_startTimestampMs_endTimestampMs` ON `ecg_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
                )

                db.execSQL(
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
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_chunkIndex` ON `acc_chunks` (`sessionId`, `chunkIndex`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_acc_chunks_sessionId_startTimestampMs_endTimestampMs` ON `acc_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
                )

                db.execSQL(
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
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_chunkIndex` ON `hr_chunks` (`sessionId`, `chunkIndex`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_hr_chunks_sessionId_startTimestampMs_endTimestampMs` ON `hr_chunks` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
                )
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "polar_ecg_clinical.db"
                )
                    .addMigrations(MIGRATION_2_3)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
