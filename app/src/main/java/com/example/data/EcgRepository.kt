package com.example.data

import com.example.model.AccSample
import com.example.model.EcgSample
import com.example.model.HrLogSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Clinical ECG Repository providing atomic, chunked local persistence for 24-48 h
 * Holter recordings (10 s BLOB chunks) while preserving full read compatibility with
 * legacy v2 per-sample ecg_data_points sessions.
 */
class EcgRepository(
    private val sessionDao: SessionDao,
    private val ecgDataPointDao: EcgDataPointDao,
    private val detectionLogDao: DetectionLogDao,
    private val ecgChunkDao: EcgChunkDao? = null,
    private val accChunkDao: AccChunkDao? = null,
    private val hrChunkDao: HrChunkDao? = null
) {
    val allSessions: Flow<List<RecordingSessionEntity>> = sessionDao.getAllSessions()

    suspend fun saveSession(session: RecordingSessionEntity) = withContext(Dispatchers.IO) {
        sessionDao.insertSession(session)
    }

    suspend fun updateSession(session: RecordingSessionEntity) = withContext(Dispatchers.IO) {
        sessionDao.updateSession(session)
    }

    suspend fun updateSessionProgress(
        sessionId: String,
        durationSeconds: Long,
        lastUpdatedMs: Long,
        ecgSampleCount: Long,
        accSampleCount: Long
    ) = withContext(Dispatchers.IO) {
        sessionDao.updateSessionProgress(
            sessionId = sessionId,
            durationSeconds = durationSeconds,
            lastUpdatedMs = lastUpdatedMs,
            ecgSampleCount = ecgSampleCount,
            accSampleCount = accSampleCount
        )
    }

    suspend fun updateSessionStatusAndCounts(
        sessionId: String,
        status: String,
        durationSeconds: Long,
        lastUpdatedMs: Long,
        ecgSampleCount: Long,
        accSampleCount: Long,
        notes: String
    ) = withContext(Dispatchers.IO) {
        sessionDao.updateSessionStatusAndCounts(
            sessionId = sessionId,
            status = status,
            durationSeconds = durationSeconds,
            lastUpdatedMs = lastUpdatedMs,
            ecgSampleCount = ecgSampleCount,
            accSampleCount = accSampleCount,
            notes = notes
        )
    }

    suspend fun getSessionById(sessionId: String): RecordingSessionEntity? = withContext(Dispatchers.IO) {
        sessionDao.getSessionById(sessionId)
    }

    suspend fun getSessionsByStatus(status: String): List<RecordingSessionEntity> = withContext(Dispatchers.IO) {
        sessionDao.getSessionsByStatus(status)
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        sessionDao.deleteSessionById(sessionId)
        ecgDataPointDao.deleteDataPointsForSession(sessionId)
        ecgChunkDao?.deleteChunksForSession(sessionId)
        accChunkDao?.deleteChunksForSession(sessionId)
        hrChunkDao?.deleteChunksForSession(sessionId)
        detectionLogDao.deleteLogsForSession(sessionId)
    }

    // ---- Chunked BLOB Persistence (v3) ----

    suspend fun insertEcgChunk(
        sessionId: String,
        chunkIndex: Long,
        samples: List<EcgSample>,
        sampleRateHz: Float = 130f
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val dao = ecgChunkDao ?: return@withContext
        val payload = HolterChunkCodec.encodeEcg(samples)
        dao.insertChunk(
            EcgChunkEntity(
                sessionId = sessionId,
                chunkIndex = chunkIndex,
                startTimestampMs = samples.first().timestampMs,
                endTimestampMs = samples.last().timestampMs,
                sampleCount = samples.size,
                sampleRateHz = sampleRateHz,
                payload = payload
            )
        )
    }

    suspend fun insertAccChunk(
        sessionId: String,
        chunkIndex: Long,
        samples: List<AccSample>
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val dao = accChunkDao ?: return@withContext
        val payload = HolterChunkCodec.encodeAcc(samples)
        dao.insertChunk(
            AccChunkEntity(
                sessionId = sessionId,
                chunkIndex = chunkIndex,
                startTimestampMs = samples.first().timestampMs,
                endTimestampMs = samples.last().timestampMs,
                sampleCount = samples.size,
                payload = payload
            )
        )
    }

    suspend fun insertHrChunk(
        sessionId: String,
        chunkIndex: Long,
        samples: List<HrLogSample>
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val dao = hrChunkDao ?: return@withContext
        val payload = HolterChunkCodec.encodeHr(samples)
        dao.insertChunk(
            HrChunkEntity(
                sessionId = sessionId,
                chunkIndex = chunkIndex,
                startTimestampMs = samples.first().timestampMs,
                endTimestampMs = samples.last().timestampMs,
                sampleCount = samples.size,
                payload = payload
            )
        )
    }

    suspend fun getEcgChunkCount(sessionId: String): Long = withContext(Dispatchers.IO) {
        ecgChunkDao?.getChunkCount(sessionId) ?: 0L
    }

    suspend fun getNextEcgChunkIndex(sessionId: String): Long = withContext(Dispatchers.IO) {
        (ecgChunkDao?.getMaxChunkIndex(sessionId) ?: -1L) + 1L
    }

    suspend fun getNextAccChunkIndex(sessionId: String): Long = withContext(Dispatchers.IO) {
        (accChunkDao?.getMaxChunkIndex(sessionId) ?: -1L) + 1L
    }

    suspend fun getNextHrChunkIndex(sessionId: String): Long = withContext(Dispatchers.IO) {
        (hrChunkDao?.getMaxChunkIndex(sessionId) ?: -1L) + 1L
    }

    suspend fun getTotalEcgSampleCount(sessionId: String): Long = withContext(Dispatchers.IO) {
        val chunkTotal = ecgChunkDao?.getTotalSampleCount(sessionId) ?: 0L
        if (chunkTotal > 0L) chunkTotal else ecgDataPointDao.getDataPointCount(sessionId)
    }

    suspend fun getTotalAccSampleCount(sessionId: String): Long = withContext(Dispatchers.IO) {
        accChunkDao?.getTotalSampleCount(sessionId) ?: 0L
    }

    suspend fun getTotalHrSampleCount(sessionId: String): Long = withContext(Dispatchers.IO) {
        hrChunkDao?.getTotalSampleCount(sessionId) ?: 0L
    }

    suspend fun getEcgChunkIndices(sessionId: String): List<Long> = withContext(Dispatchers.IO) {
        ecgChunkDao?.getChunkIndices(sessionId) ?: emptyList()
    }

    suspend fun getEcgChunkSamples(sessionId: String, chunkIndex: Long): List<EcgSample> = withContext(Dispatchers.IO) {
        val chunk = ecgChunkDao?.getChunkByIndex(sessionId, chunkIndex) ?: return@withContext emptyList()
        HolterChunkCodec.decodeEcg(chunk.payload)
    }

    suspend fun getAccChunkIndices(sessionId: String): List<Long> = withContext(Dispatchers.IO) {
        accChunkDao?.getChunkIndices(sessionId) ?: emptyList()
    }

    suspend fun getAccChunkSamples(sessionId: String, chunkIndex: Long): List<AccSample> = withContext(Dispatchers.IO) {
        val chunk = accChunkDao?.getChunkByIndex(sessionId, chunkIndex) ?: return@withContext emptyList()
        HolterChunkCodec.decodeAcc(chunk.payload)
    }

    suspend fun getHrChunkIndices(sessionId: String): List<Long> = withContext(Dispatchers.IO) {
        hrChunkDao?.getChunkIndices(sessionId) ?: emptyList()
    }

    suspend fun getHrChunkSamples(sessionId: String, chunkIndex: Long): List<HrLogSample> = withContext(Dispatchers.IO) {
        val chunk = hrChunkDao?.getChunkByIndex(sessionId, chunkIndex) ?: return@withContext emptyList()
        HolterChunkCodec.decodeHr(chunk.payload)
    }

    /**
     * Streams ECG chunks sequentially one-by-one to keep heap usage bounded over 24-48 h.
     */
    suspend fun forEachEcgChunk(
        sessionId: String,
        consumer: suspend (chunkIndex: Long, samples: List<EcgSample>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val dao = ecgChunkDao ?: return@withContext
        val indices = dao.getChunkIndices(sessionId)
        for (idx in indices) {
            val chunk = dao.getChunkByIndex(sessionId, idx) ?: continue
            val samples = HolterChunkCodec.decodeEcg(chunk.payload)
            if (samples.isNotEmpty()) {
                consumer(idx, samples)
            }
        }
    }

    suspend fun forEachAccChunk(
        sessionId: String,
        consumer: suspend (chunkIndex: Long, samples: List<AccSample>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val dao = accChunkDao ?: return@withContext
        val indices = dao.getChunkIndices(sessionId)
        for (idx in indices) {
            val chunk = dao.getChunkByIndex(sessionId, idx) ?: continue
            val samples = HolterChunkCodec.decodeAcc(chunk.payload)
            if (samples.isNotEmpty()) {
                consumer(idx, samples)
            }
        }
    }

    suspend fun forEachHrChunk(
        sessionId: String,
        consumer: suspend (chunkIndex: Long, samples: List<HrLogSample>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val dao = hrChunkDao ?: return@withContext
        val indices = dao.getChunkIndices(sessionId)
        for (idx in indices) {
            val chunk = dao.getChunkByIndex(sessionId, idx) ?: continue
            val samples = HolterChunkCodec.decodeHr(chunk.payload)
            if (samples.isNotEmpty()) {
                consumer(idx, samples)
            }
        }
    }

    /**
     * Reads only the ECG samples intersecting [fromMs, toMs] from chunked storage,
     * falling back to legacy ecg_data_points for v2 sessions.
     */
    suspend fun getEcgSamplesInRange(
        sessionId: String,
        fromMs: Long,
        toMs: Long
    ): List<EcgSample> = withContext(Dispatchers.IO) {
        val chunkDao = ecgChunkDao
        if (chunkDao != null && chunkDao.getChunkCount(sessionId) > 0L) {
            val chunks = chunkDao.getChunksOverlappingRange(sessionId, fromMs, toMs)
            val result = ArrayList<EcgSample>()
            for (chunk in chunks) {
                val decoded = HolterChunkCodec.decodeEcg(chunk.payload)
                for (s in decoded) {
                    if (s.timestampMs in fromMs..toMs) {
                        result.add(s)
                    }
                }
            }
            return@withContext result
        }
        ecgDataPointDao.getDataPointsRange(sessionId, fromMs, toMs).map {
            EcgSample(it.timestampMs, it.rawMicrovolts, it.filteredMv)
        }
    }

    /**
     * Reads at most [maxSamples] most recent ECG samples for bounded UI/analysis display.
     */
    suspend fun getLatestEcgSamples(
        sessionId: String,
        maxSamples: Int = 7800
    ): List<EcgSample> = withContext(Dispatchers.IO) {
        val chunkDao = ecgChunkDao
        if (chunkDao != null && chunkDao.getChunkCount(sessionId) > 0L) {
            val maxChunks = ((maxSamples / 1300) + 2).coerceIn(1, 12)
            val newestFirst = chunkDao.getLatestChunks(sessionId, maxChunks)
            val ordered = newestFirst.asReversed()
            val combined = ArrayList<EcgSample>()
            for (chunk in ordered) {
                combined.addAll(HolterChunkCodec.decodeEcg(chunk.payload))
            }
            return@withContext if (combined.size > maxSamples) {
                combined.subList(combined.size - maxSamples, combined.size).toList()
            } else {
                combined
            }
        }
        val legacy = ecgDataPointDao.getDataPointsList(sessionId)
        val trimmed = if (legacy.size > maxSamples) legacy.subList(legacy.size - maxSamples, legacy.size) else legacy
        trimmed.map { EcgSample(it.timestampMs, it.rawMicrovolts, it.filteredMv) }
    }

    suspend fun hasChunkedEcg(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        (ecgChunkDao?.getChunkCount(sessionId) ?: 0L) > 0L
    }

    // ---- Legacy v2 Per-Sample Persistence (kept for backward compatibility & existing tests) ----

    suspend fun insertDataPointsBatch(
        sessionId: String,
        samples: List<EcgSample>,
        startSeqIndex: Long
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val entities = samples.mapIndexed { index, sample ->
            EcgDataPointEntity(
                sessionId = sessionId,
                sequenceIndex = startSeqIndex + index,
                timestampMs = sample.timestampMs,
                rawMicrovolts = sample.microvolts,
                filteredMv = sample.filteredMv
            )
        }
        ecgDataPointDao.insertBatch(entities)
    }

    suspend fun getDataPointsForSession(sessionId: String): List<EcgDataPointEntity> = withContext(Dispatchers.IO) {
        ecgDataPointDao.getDataPointsList(sessionId)
    }

    suspend fun getDataPointsRange(sessionId: String, fromMs: Long, toMs: Long): List<EcgDataPointEntity> = withContext(Dispatchers.IO) {
        ecgDataPointDao.getDataPointsRange(sessionId, fromMs, toMs)
    }

    suspend fun getSessionTimeBounds(sessionId: String): Pair<Long, Long>? = withContext(Dispatchers.IO) {
        val chunkDao = ecgChunkDao
        if (chunkDao != null && chunkDao.getChunkCount(sessionId) > 0L) {
            val min = chunkDao.getMinTimestamp(sessionId) ?: return@withContext null
            val max = chunkDao.getMaxTimestamp(sessionId) ?: return@withContext null
            return@withContext Pair(min, max)
        }
        val min = ecgDataPointDao.getMinTimestamp(sessionId) ?: return@withContext null
        val max = ecgDataPointDao.getMaxTimestamp(sessionId) ?: return@withContext null
        Pair(min, max)
    }

    suspend fun getDataPointsCount(sessionId: String): Long = withContext(Dispatchers.IO) {
        ecgDataPointDao.getDataPointCount(sessionId)
    }

    suspend fun logDetectionEvent(log: DetectionLogEntity) = withContext(Dispatchers.IO) {
        detectionLogDao.insert(log)
    }

    suspend fun logDetectionEvents(logs: List<DetectionLogEntity>) = withContext(Dispatchers.IO) {
        if (logs.isNotEmpty()) {
            detectionLogDao.insertBatch(logs)
        }
    }

    fun getDetectionLogsFlow(sessionId: String): Flow<List<DetectionLogEntity>> {
        return detectionLogDao.getLogsForSession(sessionId)
    }

    suspend fun getDetectionLogsList(sessionId: String): List<DetectionLogEntity> = withContext(Dispatchers.IO) {
        detectionLogDao.getLogsList(sessionId)
    }

    suspend fun getDetectionLogsRange(sessionId: String, fromMs: Long, toMs: Long): List<DetectionLogEntity> = withContext(Dispatchers.IO) {
        detectionLogDao.getLogsRange(sessionId, fromMs, toMs)
    }

    companion object {
        fun from(db: AppDatabase): EcgRepository = EcgRepository(
            sessionDao = db.sessionDao(),
            ecgDataPointDao = db.ecgDataPointDao(),
            detectionLogDao = db.detectionLogDao(),
            ecgChunkDao = db.ecgChunkDao(),
            accChunkDao = db.accChunkDao(),
            hrChunkDao = db.hrChunkDao()
        )
    }
}
