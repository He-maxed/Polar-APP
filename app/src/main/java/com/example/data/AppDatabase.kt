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
    val accSampleCount: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val recordedDurationSeconds: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val analyzableDurationSeconds: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val totalGapDurationMs: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val gapCount: Int = 0,
    @ColumnInfo(defaultValue = "0")
    val analysisCursorMs: Long = 0L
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

/**
 * Persisted beat-level classification emitted incrementally from 5-minute
 * windowed analysis so full-session counts, hourly tables, and strip markers
 * never require loading raw ECG samples into RAM.
 */
@Entity(
    tableName = "beat_records",
    indices = [
        Index(value = ["sessionId", "timestampMs"], unique = true),
        Index(value = ["sessionId", "beatType", "timestampMs"])
    ]
)
data class BeatRecordEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val timestampMs: Long,
    val beatType: String,
    val rrIntervalMs: Float,
    val qrsWidthMs: Float,
    val stElevationMv: Float,
    val rAmplitudeMv: Float,
    val isCouplet: Boolean = false,
    val isTriplet: Boolean = false,
    val isBigeminy: Boolean = false,
    val isTrigeminy: Boolean = false
)

/**
 * Persisted recording dropout / signal gap intervals (BLE disconnect, process restart, etc.).
 * DSP never computes RR intervals across these ranges and reports show recorded vs analyzable time.
 */
@Entity(
    tableName = "session_gaps",
    indices = [
        Index(value = ["sessionId", "startTimestampMs"], unique = true),
        Index(value = ["sessionId", "startTimestampMs", "endTimestampMs"])
    ]
)
data class GapRecordEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val durationMs: Long,
    val reason: String
)

/**
 * Dedicated patient-reported symptom diary entry (strictly separated from arrhythmia/PAC tables).
 * Supports one-tap marking, post-hoc detail editing, back-dating via timestampMs, and an
 * optional encoded 6 s ECG snippet BLOB for instant reload in reports & PDFs.
 */
@Entity(
    tableName = "symptom_entries",
    indices = [
        Index(value = ["sessionId", "timestampMs"])
    ]
)
data class SymptomEntryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val timestampMs: Long,
    val markedAtMs: Long,
    val tag: String,
    val notes: String = "",
    val severity: String = "",
    val heartRateBpm: Int = 0,
    val windowStartMs: Long = 0L,
    val sampleRateHz: Float = 130f,
    val ecgSnippetPayload: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SymptomEntryEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            timestampMs == other.timestampMs &&
            markedAtMs == other.markedAtMs &&
            tag == other.tag &&
            notes == other.notes &&
            severity == other.severity &&
            heartRateBpm == other.heartRateBpm &&
            windowStartMs == other.windowStartMs &&
            sampleRateHz == other.sampleRateHz &&
            ecgSnippetPayload.contentEquals(other.ecgSnippetPayload)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + markedAtMs.hashCode()
        result = 31 * result + tag.hashCode()
        result = 31 * result + notes.hashCode()
        result = 31 * result + severity.hashCode()
        result = 31 * result + heartRateBpm
        result = 31 * result + windowStartMs.hashCode()
        result = 31 * result + sampleRateHz.hashCode()
        result = 31 * result + ecgSnippetPayload.contentHashCode()
        return result
    }
}

data class EventTypeCount(
    val eventType: String,
    val count: Int
)

data class BeatTypeCount(
    val beatType: String,
    val count: Int
)

data class SessionHrStats(
    val minHr: Int?,
    val maxHr: Int?,
    val avgHr: Double?,
    val count: Int
)

data class HrExtremeBeat(
    val timestampMs: Long,
    val hrBpm: Int
)

data class HourlyBeatBucket(
    val bucketIndex: Long,
    val totalBeats: Int,
    val minHr: Int?,
    val avgHr: Double?,
    val maxHr: Int?,
    val pvcCount: Int,
    val pacCount: Int
)

data class HourlyEventBucket(
    val bucketIndex: Long,
    val svtCount: Int,
    val pauseCount: Int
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

    @Query(
        """
        UPDATE recording_sessions
        SET analysisCursorMs = :cursorMs
        WHERE sessionId = :sessionId
        """
    )
    suspend fun updateAnalysisCursor(sessionId: String, cursorMs: Long)

    @Query(
        """
        UPDATE recording_sessions
        SET recordedDurationSeconds = :recordedSec,
            analyzableDurationSeconds = :analyzableSec,
            totalGapDurationMs = :totalGapMs,
            gapCount = :gapCount,
            durationSeconds = :recordedSec
        WHERE sessionId = :sessionId
        """
    )
    suspend fun updateSessionGapStats(
        sessionId: String,
        recordedSec: Long,
        analyzableSec: Long,
        totalGapMs: Long,
        gapCount: Int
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

    @Query("SELECT * FROM ecg_data_points WHERE sessionId = :sessionId ORDER BY sequenceIndex ASC LIMIT :limit OFFSET :offset")
    suspend fun getDataPointsPage(sessionId: String, limit: Int, offset: Int): List<EcgDataPointEntity>

    @Query("SELECT * FROM ecg_data_points WHERE sessionId = :sessionId ORDER BY sequenceIndex DESC LIMIT :limit")
    suspend fun getDataPointsTail(sessionId: String, limit: Int): List<EcgDataPointEntity>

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

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId ORDER BY timestampMs ASC LIMIT :limit OFFSET :offset")
    suspend fun getLogsPage(sessionId: String, limit: Int, offset: Int): List<DetectionLogEntity>

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId AND timestampMs BETWEEN :fromMs AND :toMs ORDER BY timestampMs ASC")
    suspend fun getLogsRange(sessionId: String, fromMs: Long, toMs: Long): List<DetectionLogEntity>

    @Query("SELECT eventType, COUNT(*) AS count FROM detection_logs WHERE sessionId = :sessionId GROUP BY eventType")
    suspend fun getEventCountsByType(sessionId: String): List<EventTypeCount>

    @Query("SELECT * FROM detection_logs WHERE sessionId = :sessionId AND eventType IN (:types) ORDER BY timestampMs ASC LIMIT :limit")
    suspend fun getTopLogsByTypes(sessionId: String, types: List<String>, limit: Int): List<DetectionLogEntity>

    @Query(
        """
        SELECT ((timestampMs - :startMs) / :bucketMs) AS bucketIndex,
               SUM(CASE WHEN eventType IN ('TACHYCARDIA', 'NS_SVT') THEN 1 ELSE 0 END) AS svtCount,
               SUM(CASE WHEN eventType = 'PAUSE' THEN 1 ELSE 0 END) AS pauseCount
        FROM detection_logs
        WHERE sessionId = :sessionId AND timestampMs >= :startMs
        GROUP BY bucketIndex
        ORDER BY bucketIndex ASC
        """
    )
    suspend fun getHourlyEventBuckets(sessionId: String, startMs: Long, bucketMs: Long): List<HourlyEventBucket>

    @Query("SELECT * FROM detection_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun getRecentLogs(limit: Int = 100): Flow<List<DetectionLogEntity>>

    @Query("DELETE FROM detection_logs WHERE sessionId = :sessionId")
    suspend fun deleteLogsForSession(sessionId: String)
}

@Dao
interface BeatRecordDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBatchIgnore(beats: List<BeatRecordEntity>)

    @Query("SELECT * FROM beat_records WHERE sessionId = :sessionId ORDER BY timestampMs ASC LIMIT :limit OFFSET :offset")
    suspend fun getBeatsPage(sessionId: String, limit: Int, offset: Int): List<BeatRecordEntity>

    @Query("SELECT * FROM beat_records WHERE sessionId = :sessionId AND timestampMs BETWEEN :fromMs AND :toMs ORDER BY timestampMs ASC")
    suspend fun getBeatsInRange(sessionId: String, fromMs: Long, toMs: Long): List<BeatRecordEntity>

    @Query("SELECT beatType, COUNT(*) AS count FROM beat_records WHERE sessionId = :sessionId GROUP BY beatType")
    suspend fun getBeatCountsByType(sessionId: String): List<BeatTypeCount>

    @Query("SELECT COUNT(*) FROM beat_records WHERE sessionId = :sessionId AND beatType != 'ARTIFACT'")
    suspend fun getTotalCleanBeatCount(sessionId: String): Int

    @Query(
        """
        SELECT MIN(CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER)) AS minHr,
               MAX(CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER)) AS maxHr,
               AVG(60000.0 / rrIntervalMs) AS avgHr,
               COUNT(*) AS count
        FROM beat_records
        WHERE sessionId = :sessionId AND beatType != 'ARTIFACT' AND rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0
        """
    )
    suspend fun getHrStats(sessionId: String): SessionHrStats?

    @Query(
        """
        SELECT timestampMs, CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER) AS hrBpm
        FROM beat_records
        WHERE sessionId = :sessionId AND beatType != 'ARTIFACT' AND rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0
        ORDER BY rrIntervalMs DESC
        LIMIT 1
        """
    )
    suspend fun getMinHrBeat(sessionId: String): HrExtremeBeat?

    @Query(
        """
        SELECT timestampMs, CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER) AS hrBpm
        FROM beat_records
        WHERE sessionId = :sessionId AND beatType != 'ARTIFACT' AND rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0
        ORDER BY rrIntervalMs ASC
        LIMIT 1
        """
    )
    suspend fun getMaxHrBeat(sessionId: String): HrExtremeBeat?

    @Query(
        """
        SELECT MAX(rrIntervalMs)
        FROM beat_records
        WHERE sessionId = :sessionId AND beatType != 'ARTIFACT' AND rrIntervalMs >= 200.0 AND rrIntervalMs <= 5000.0
        """
    )
    suspend fun getLongestRrMs(sessionId: String): Float?

    @Query(
        """
        SELECT ((timestampMs - :startMs) / :bucketMs) AS bucketIndex,
               COUNT(*) AS totalBeats,
               MIN(CASE WHEN rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0 THEN CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER) END) AS minHr,
               AVG(CASE WHEN rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0 THEN (60000.0 / rrIntervalMs) END) AS avgHr,
               MAX(CASE WHEN rrIntervalMs >= 200.0 AND rrIntervalMs <= 2500.0 THEN CAST(ROUND(60000.0 / rrIntervalMs) AS INTEGER) END) AS maxHr,
               SUM(CASE WHEN beatType = 'VEB' THEN 1 ELSE 0 END) AS pvcCount,
               SUM(CASE WHEN beatType = 'SVEB' THEN 1 ELSE 0 END) AS pacCount
        FROM beat_records
        WHERE sessionId = :sessionId AND beatType != 'ARTIFACT' AND timestampMs >= :startMs
        GROUP BY bucketIndex
        ORDER BY bucketIndex ASC
        """
    )
    suspend fun getHourlyBeatBuckets(sessionId: String, startMs: Long, bucketMs: Long): List<HourlyBeatBucket>

    @Query("SELECT * FROM beat_records WHERE sessionId = :sessionId AND beatType = 'NORMAL' ORDER BY timestampMs ASC LIMIT :limit OFFSET :offset")
    suspend fun getNormalBeatsPage(sessionId: String, limit: Int, offset: Int): List<BeatRecordEntity>

    @Query("DELETE FROM beat_records WHERE sessionId = :sessionId")
    suspend fun deleteBeatsForSession(sessionId: String)
}

@Dao
interface GapRecordDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(gap: GapRecordEntity)

    @Query("SELECT * FROM session_gaps WHERE sessionId = :sessionId AND endTimestampMs >= :fromMs AND startTimestampMs <= :toMs ORDER BY startTimestampMs ASC")
    suspend fun getGapsOverlappingRange(sessionId: String, fromMs: Long, toMs: Long): List<GapRecordEntity>

    @Query("SELECT * FROM session_gaps WHERE sessionId = :sessionId ORDER BY startTimestampMs ASC LIMIT :limit OFFSET :offset")
    suspend fun getGapsPage(sessionId: String, limit: Int, offset: Int): List<GapRecordEntity>

    @Query("SELECT COALESCE(SUM(durationMs), 0) FROM session_gaps WHERE sessionId = :sessionId")
    suspend fun getTotalGapDurationMs(sessionId: String): Long

    @Query("SELECT COUNT(*) FROM session_gaps WHERE sessionId = :sessionId")
    suspend fun getGapCount(sessionId: String): Int

    @Query("DELETE FROM session_gaps WHERE sessionId = :sessionId")
    suspend fun deleteGapsForSession(sessionId: String)
}

@Dao
interface SymptomEntryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: SymptomEntryEntity): Long

    @Update
    suspend fun update(entry: SymptomEntryEntity)

    @Query("SELECT * FROM symptom_entries WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): SymptomEntryEntity?

    @Query("SELECT * FROM symptom_entries WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    suspend fun getForSession(sessionId: String): List<SymptomEntryEntity>

    @Query("SELECT * FROM symptom_entries WHERE sessionId = :sessionId ORDER BY timestampMs ASC LIMIT :limit OFFSET :offset")
    suspend fun getPage(sessionId: String, limit: Int, offset: Int): List<SymptomEntryEntity>

    @Query("SELECT * FROM symptom_entries WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    fun observeForSession(sessionId: String): Flow<List<SymptomEntryEntity>>

    @Query("SELECT COUNT(*) FROM symptom_entries WHERE sessionId = :sessionId")
    suspend fun getCountForSession(sessionId: String): Int

    @Query("DELETE FROM symptom_entries WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM symptom_entries WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)
}

/**
 * User-confirmed false-positive result marks. Marked results are excluded from
 * snapshot lists, event counts, beat counts, and Holter reports for the session.
 */
@Entity(
    tableName = "false_positive_marks",
    indices = [
        Index(value = ["sessionId", "timestampMs"])
    ]
)
data class FalsePositiveMarkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: String,
    val eventType: String,
    val timestampMs: Long,
    val endTimestampMs: Long = timestampMs,
    val markedAtMs: Long = System.currentTimeMillis()
)

@Dao
interface FalsePositiveMarkDao {
    @Query("SELECT * FROM false_positive_marks WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    suspend fun getForSession(sessionId: String): List<FalsePositiveMarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(mark: FalsePositiveMarkEntity): Long

    @Query("DELETE FROM false_positive_marks WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM false_positive_marks WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)
}

@Database(
    entities = [
        RecordingSessionEntity::class,
        EcgDataPointEntity::class,
        EcgChunkEntity::class,
        AccChunkEntity::class,
        HrChunkEntity::class,
        DetectionLogEntity::class,
        BeatRecordEntity::class,
        GapRecordEntity::class,
        SymptomEntryEntity::class,
        FalsePositiveMarkEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun ecgDataPointDao(): EcgDataPointDao
    abstract fun ecgChunkDao(): EcgChunkDao
    abstract fun accChunkDao(): AccChunkDao
    abstract fun hrChunkDao(): HrChunkDao
    abstract fun detectionLogDao(): DetectionLogDao
    abstract fun beatRecordDao(): BeatRecordDao
    abstract fun gapRecordDao(): GapRecordDao
    abstract fun symptomEntryDao(): SymptomEntryDao
    abstract fun falsePositiveMarkDao(): FalsePositiveMarkDao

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

        /**
         * Non-destructive migration from v3 to v4:
         * - Adds recorded vs analyzable duration, gap counters, and incremental analysis cursor
         *   columns to recording_sessions.
         * - Creates beat_records (unique per sessionId + timestampMs) and session_gaps tables.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `recordedDurationSeconds` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `analyzableDurationSeconds` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `totalGapDurationMs` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `gapCount` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `recording_sessions` ADD COLUMN `analysisCursorMs` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE `recording_sessions` SET `recordedDurationSeconds` = `durationSeconds`, `analyzableDurationSeconds` = `durationSeconds` WHERE `recordedDurationSeconds` = 0"
                )

                db.execSQL(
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
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_beat_records_sessionId_timestampMs` ON `beat_records` (`sessionId`, `timestampMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_beat_records_sessionId_beatType_timestampMs` ON `beat_records` (`sessionId`, `beatType`, `timestampMs`)"
                )

                db.execSQL(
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
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_session_gaps_sessionId_startTimestampMs` ON `session_gaps` (`sessionId`, `startTimestampMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_session_gaps_sessionId_startTimestampMs_endTimestampMs` ON `session_gaps` (`sessionId`, `startTimestampMs`, `endTimestampMs`)"
                )
            }
        }

        /**
         * Non-destructive migration from v4 to v5:
         * - Creates dedicated symptom_entries table keeping patient symptoms strictly separate
         *   from automated arrhythmia / PAC logs.
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `symptom_entries` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `markedAtMs` INTEGER NOT NULL,
                        `tag` TEXT NOT NULL,
                        `notes` TEXT NOT NULL,
                        `severity` TEXT NOT NULL,
                        `heartRateBpm` INTEGER NOT NULL,
                        `windowStartMs` INTEGER NOT NULL,
                        `sampleRateHz` REAL NOT NULL,
                        `ecgSnippetPayload` BLOB NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_symptom_entries_sessionId_timestampMs` ON `symptom_entries` (`sessionId`, `timestampMs`)"
                )
            }
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `false_positive_marks` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `eventType` TEXT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `endTimestampMs` INTEGER NOT NULL,
                        `markedAtMs` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_false_positive_marks_sessionId_timestampMs` ON `false_positive_marks` (`sessionId`, `timestampMs`)"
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
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
