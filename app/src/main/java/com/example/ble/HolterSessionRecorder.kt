package com.example.ble

import android.content.Context
import android.util.Log
import com.example.data.BeatRecordEntity
import com.example.data.DetectionLogEntity
import com.example.data.EcgRepository
import com.example.data.GapRecordEntity
import com.example.data.RecordingSessionEntity
import com.example.data.RecordingSessionStatus
import com.example.dsp.BeatClassifier
import com.example.dsp.QrsDetector
import com.example.model.AccSample
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.HrLogSample
import com.example.model.RhythmEventType
import com.example.model.TimeGap
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Memory-bounded, crash-safe Holter recording engine designed for 24-48 h sessions.
 *
 * Guarantees:
 * - Inserts RecordingSessionEntity immediately on Start with status = RECORDING.
 * - Flushes ECG, ACC, and HR samples to Room in ~10 s BLOB chunks (never per-sample rows).
 * - Detects and persists dropout gaps (BLE_DROPOUT / PROCESS_RESTART) in session_gaps.
 * - Computes recorded vs analyzable durations strictly from real sample timestamps.
 * - Keeps at most 60 s of ECG (7,800 @ 130 Hz) and ACC (3,000 @ 50 Hz) samples in RAM.
 * - Analyzes persisted ECG incrementally in 5-minute windows with 30 s overlap, storing
 *   beats (unique per sessionId + timestampMs) and events as they are found without duplicates.
 * - Resumes active RECORDING sessions at analysisCursorMs after a process kill or marks
 *   orphaned sessions RECOVERED so zero recorded data is ever lost or hidden.
 */
class HolterSessionRecorder(
    private val context: Context,
    private val repository: EcgRepository,
    private val scope: CoroutineScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Recorder coroutine error caught safely: ${t.message}", t)
        }
    ),
    private val ownsScope: Boolean = false
) {
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val bufferLock = Any()
    private val dbWriteMutex = Mutex()
    private val analysisMutex = Mutex()

    // Pending 10-second flush buffers (bounded!)
    private val pendingEcg = ArrayList<EcgSample>(ECG_CHUNK_TARGET_SAMPLES + 64)
    private val pendingAcc = ArrayList<AccSample>(ACC_CHUNK_TARGET_SAMPLES + 32)
    private val pendingHr = ArrayList<HrLogSample>(HR_CHUNK_TARGET_SAMPLES + 8)
    private val pendingGaps = ArrayList<GapRecordEntity>()

    // Bounded 60-second live ring buffers for UI oscilloscope / real-time quality / activity preview
    private val liveEcgRing = ArrayDeque<EcgSample>(MAX_LIVE_ECG_SAMPLES)
    private val liveAccRing = ArrayDeque<AccSample>(MAX_LIVE_ACC_SAMPLES)
    private val liveHrRing = ArrayDeque<Pair<Long, Int>>(MAX_LIVE_HR_POINTS)

    private var lastHrLogTimeMs = 0L
    private var lastHrChartTimeMs = 0L
    private var lastRecordedSampleMs = 0L
    private var pendingGapReason = GAP_REASON_BLE_DROPOUT
    private var timerJob: Job? = null

    @Volatile
    private var currentSessionId: String? = null
    @Volatile
    private var recordingStartMs: Long = 0L
    @Volatile
    private var firstRecordedSampleMs: Long = 0L
    @Volatile
    private var nextEcgChunkIndex: Long = 0L
    @Volatile
    private var nextAccChunkIndex: Long = 0L
    @Volatile
    private var nextHrChunkIndex: Long = 0L
    @Volatile
    private var persistedEcgCount: Long = 0L
    @Volatile
    private var persistedAccCount: Long = 0L
    @Volatile
    private var persistedHrCount: Long = 0L
    @Volatile
    private var latestSampleMs: Long = 0L
    @Volatile
    private var analysisCursorMs: Long = 0L
    @Volatile
    private var lastSkinContact: Boolean? = null

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _recordingDurationSeconds = MutableStateFlow(0L)
    val recordingDurationSeconds: StateFlow<Long> = _recordingDurationSeconds.asStateFlow()

    private val _recordingStartTimestampMs = MutableStateFlow(0L)
    val recordingStartTimestampMs: StateFlow<Long> = _recordingStartTimestampMs.asStateFlow()

    private val _lastCompletedSessionId = MutableStateFlow<String?>(null)
    val lastCompletedSessionId: StateFlow<String?> = _lastCompletedSessionId.asStateFlow()

    private val _lastStatusMessage = MutableStateFlow<String?>(null)
    val lastStatusMessage: StateFlow<String?> = _lastStatusMessage.asStateFlow()

    // ---- Bounded in-memory buffer inspection helpers ----

    fun getLiveEcgSnapshot(maxSamples: Int = MAX_LIVE_ECG_SAMPLES): List<EcgSample> {
        synchronized(bufferLock) {
            val take = maxSamples.coerceIn(0, liveEcgRing.size)
            if (take == 0) return emptyList()
            val list = liveEcgRing.toList()
            return if (list.size > take) list.subList(list.size - take, list.size) else list
        }
    }

    fun getLiveEcgFloatArray(maxSamples: Int = MAX_LIVE_ECG_SAMPLES): FloatArray {
        synchronized(bufferLock) {
            val n = liveEcgRing.size
            val take = maxSamples.coerceIn(0, n)
            if (take == 0) return FloatArray(0)
            val skip = n - take
            val out = FloatArray(take)
            var idx = 0
            var outIdx = 0
            for (s in liveEcgRing) {
                if (idx >= skip) {
                    out[outIdx++] = s.filteredMv
                }
                idx++
            }
            return out
        }
    }

    fun getLiveEcgSize(): Int = synchronized(bufferLock) { liveEcgRing.size }

    fun getLiveAccSnapshot(maxSamples: Int = MAX_LIVE_ACC_SAMPLES): List<AccSample> {
        synchronized(bufferLock) {
            val take = maxSamples.coerceIn(0, liveAccRing.size)
            if (take == 0) return emptyList()
            val list = liveAccRing.toList()
            return if (list.size > take) list.subList(list.size - take, list.size) else list
        }
    }

    fun getLiveAccSize(): Int = synchronized(bufferLock) { liveAccRing.size }

    fun getLiveHrHistory(): List<Pair<Long, Int>> {
        synchronized(bufferLock) {
            return liveHrRing.toList()
        }
    }

    fun clearStatusMessage() {
        _lastStatusMessage.value = null
    }

    // ---- Sample ingestion (strictly bounded in memory) ----

    fun onEcgSample(
        sample: EcgSample,
        heartRateBpm: Int = 0,
        skinContact: Boolean? = null
    ): Boolean {
        val flt = if (sample.filteredMv.isFinite()) sample.filteredMv else 0f
        val uv = if (sample.microvolts.isFinite()) sample.microvolts else 0f
        val safe = if (flt != sample.filteredMv || uv != sample.microvolts) {
            sample.copy(microvolts = uv, filteredMv = flt)
        } else sample
        if (skinContact != null) lastSkinContact = skinContact

        var shouldFlushEcg = false
        var shouldFlushHr = false
        var shouldFlushGaps = false

        synchronized(bufferLock) {
            if (liveEcgRing.size >= MAX_LIVE_ECG_SAMPLES) {
                liveEcgRing.removeFirst()
            }
            liveEcgRing.addLast(safe)

            if (heartRateBpm > 0 && safe.timestampMs - lastHrChartTimeMs >= HR_CHART_INTERVAL_MS) {
                lastHrChartTimeMs = safe.timestampMs
                if (liveHrRing.size >= MAX_LIVE_HR_POINTS) {
                    liveHrRing.removeFirst()
                }
                liveHrRing.addLast(Pair(safe.timestampMs, heartRateBpm))
            }

            val sid = currentSessionId
            if (_isRecording.value && sid != null) {
                if (firstRecordedSampleMs == 0L || safe.timestampMs < firstRecordedSampleMs) {
                    firstRecordedSampleMs = safe.timestampMs
                }
                if (lastRecordedSampleMs > 0L && safe.timestampMs - lastRecordedSampleMs >= GAP_THRESHOLD_MS) {
                    val gapDur = safe.timestampMs - lastRecordedSampleMs
                    pendingGaps.add(
                        GapRecordEntity(
                            sessionId = sid,
                            startTimestampMs = lastRecordedSampleMs,
                            endTimestampMs = safe.timestampMs,
                            durationMs = gapDur,
                            reason = pendingGapReason
                        )
                    )
                    pendingGapReason = GAP_REASON_BLE_DROPOUT
                    shouldFlushGaps = true
                }
                if (safe.timestampMs > lastRecordedSampleMs) {
                    lastRecordedSampleMs = safe.timestampMs
                }
                if (safe.timestampMs > latestSampleMs) latestSampleMs = safe.timestampMs

                if (pendingEcg.size >= ECG_CHUNK_HARD_CAP) {
                    pendingEcg.removeAt(0)
                }
                pendingEcg.add(safe)
                val spanMs = safe.timestampMs - pendingEcg.first().timestampMs
                if (pendingEcg.size >= ECG_CHUNK_TARGET_SAMPLES || spanMs >= CHUNK_DURATION_MS) {
                    shouldFlushEcg = true
                }

                if (heartRateBpm > 0 && safe.timestampMs - lastHrLogTimeMs >= HR_LOG_INTERVAL_MS) {
                    lastHrLogTimeMs = safe.timestampMs
                    if (pendingHr.size >= HR_CHUNK_HARD_CAP) {
                        pendingHr.removeAt(0)
                    }
                    pendingHr.add(HrLogSample(safe.timestampMs, heartRateBpm, skinContact))
                    val hrSpan = safe.timestampMs - pendingHr.first().timestampMs
                    if (pendingHr.size >= HR_CHUNK_TARGET_SAMPLES || hrSpan >= CHUNK_DURATION_MS) {
                        shouldFlushHr = true
                    }
                }
            }
        }

        if (shouldFlushEcg || shouldFlushHr || shouldFlushGaps) {
            scope.launch(Dispatchers.IO) {
                flushPendingChunks(
                    flushAll = false,
                    forceEcg = shouldFlushEcg,
                    forceHr = shouldFlushHr,
                    forceGaps = shouldFlushGaps
                )
            }
        }
        return shouldFlushEcg || shouldFlushHr || shouldFlushGaps
    }

    fun onAccSample(sample: AccSample): Boolean {
        var shouldFlushAcc = false
        synchronized(bufferLock) {
            if (liveAccRing.size >= MAX_LIVE_ACC_SAMPLES) {
                liveAccRing.removeFirst()
            }
            liveAccRing.addLast(sample)

            if (_isRecording.value && currentSessionId != null) {
                if (pendingAcc.size >= ACC_CHUNK_HARD_CAP) {
                    pendingAcc.removeAt(0)
                }
                pendingAcc.add(sample)
                val spanMs = sample.timestampMs - pendingAcc.first().timestampMs
                if (pendingAcc.size >= ACC_CHUNK_TARGET_SAMPLES || spanMs >= CHUNK_DURATION_MS) {
                    shouldFlushAcc = true
                }
            }
        }

        if (shouldFlushAcc) {
            scope.launch(Dispatchers.IO) {
                flushPendingChunks(flushAll = false, forceAcc = true)
            }
        }
        return shouldFlushAcc
    }

    // ---- Session lifecycle ----

    suspend fun startRecording(
        startTimeMs: Long = System.currentTimeMillis(),
        sampleRateHz: Float = 130f,
        customSessionId: String? = null
    ): RecordingSessionEntity = withContext(Dispatchers.IO) {
        dbWriteMutex.withLock {
            if (_isRecording.value && currentSessionId != null) {
                return@withLock repository.getSessionById(currentSessionId!!)
                    ?: buildInitialSession(currentSessionId!!, recordingStartMs, sampleRateHz)
            }

            val sid = customSessionId ?: UUID.randomUUID().toString()
            val entity = buildInitialSession(sid, startTimeMs, sampleRateHz)
            repository.saveSession(entity)

            synchronized(bufferLock) {
                pendingEcg.clear()
                pendingAcc.clear()
                pendingHr.clear()
                pendingGaps.clear()
                lastHrLogTimeMs = 0L
                lastRecordedSampleMs = 0L
                pendingGapReason = GAP_REASON_BLE_DROPOUT
            }
            currentSessionId = sid
            recordingStartMs = startTimeMs
            firstRecordedSampleMs = 0L
            latestSampleMs = startTimeMs
            analysisCursorMs = 0L
            nextEcgChunkIndex = 0L
            nextAccChunkIndex = 0L
            nextHrChunkIndex = 0L
            persistedEcgCount = 0L
            persistedAccCount = 0L
            persistedHrCount = 0L

            _activeSessionId.value = sid
            _recordingStartTimestampMs.value = startTimeMs
            _recordingDurationSeconds.value = 0L
            _isRecording.value = true
            prefs.edit().putString(KEY_ACTIVE_SESSION_ID, sid).apply()
            startElapsedTimer()
            Log.i(TAG, "Started RECORDING session $sid")
            entity
        }
    }

    /**
     * Resumes the most recent RECORDING session left behind by a process kill,
     * preserving all previously flushed chunks, gap records, and analysisCursorMs.
     */
    suspend fun resumeActiveSessionIfPresent(): RecordingSessionEntity? = withContext(Dispatchers.IO) {
        if (_isRecording.value && currentSessionId != null) {
            return@withContext repository.getSessionById(currentSessionId!!)
        }
        val preferredId = prefs.getString(KEY_ACTIVE_SESSION_ID, null)
        val openSessions = repository.getSessionsByStatus(RecordingSessionStatus.RECORDING)
        if (openSessions.isEmpty()) {
            if (preferredId != null) {
                prefs.edit().remove(KEY_ACTIVE_SESSION_ID).apply()
            }
            return@withContext null
        }

        val target = openSessions.firstOrNull { it.sessionId == preferredId } ?: openSessions.first()
        markOrphanedSessionsRecovered(excludeSessionId = target.sessionId)

        val nextEcgIdx = repository.getNextEcgChunkIndex(target.sessionId)
        val nextAccIdx = repository.getNextAccChunkIndex(target.sessionId)
        val nextHrIdx = repository.getNextHrChunkIndex(target.sessionId)
        val ecgCount = repository.getTotalEcgSampleCount(target.sessionId)
        val accCount = repository.getTotalAccSampleCount(target.sessionId)
        val hrCount = repository.getTotalHrSampleCount(target.sessionId)
        val bounds = repository.getSessionTimeBounds(target.sessionId)
        val lastKnownMs = bounds?.second ?: target.lastUpdatedMs.coerceAtLeast(target.startTimestampMs)
        val elapsedSec = ((System.currentTimeMillis() - target.startTimestampMs) / 1000L)
            .coerceAtLeast(target.durationSeconds)

        synchronized(bufferLock) {
            pendingEcg.clear()
            pendingAcc.clear()
            pendingHr.clear()
            pendingGaps.clear()
            lastHrLogTimeMs = 0L
            lastRecordedSampleMs = if (bounds != null) bounds.second else 0L
            pendingGapReason = GAP_REASON_PROCESS_RESTART
        }
        currentSessionId = target.sessionId
        recordingStartMs = target.startTimestampMs
        firstRecordedSampleMs = bounds?.first ?: target.startTimestampMs
        latestSampleMs = lastKnownMs
        analysisCursorMs = target.analysisCursorMs
        nextEcgChunkIndex = nextEcgIdx
        nextAccChunkIndex = nextAccIdx
        nextHrChunkIndex = nextHrIdx
        persistedEcgCount = ecgCount
        persistedAccCount = accCount
        persistedHrCount = hrCount

        _activeSessionId.value = target.sessionId
        _recordingStartTimestampMs.value = target.startTimestampMs
        _recordingDurationSeconds.value = elapsedSec
        _isRecording.value = true
        prefs.edit().putString(KEY_ACTIVE_SESSION_ID, target.sessionId).apply()
        startElapsedTimer()

        _lastStatusMessage.value = "Resumed Holter recording (${target.title})"
        Log.i(
            TAG,
            "Resumed RECORDING session ${target.sessionId} at ecgChunk=$nextEcgIdx, cursor=$analysisCursorMs, ecgSamples=$ecgCount"
        )
        target.copy(
            durationSeconds = elapsedSec,
            ecgSampleCount = ecgCount,
            accSampleCount = accCount
        )
    }

    suspend fun recoverOrphanedSessions(excludeSessionId: String? = null): List<RecordingSessionEntity> =
        markOrphanedSessionsRecovered(excludeSessionId)

    private suspend fun markOrphanedSessionsRecovered(excludeSessionId: String?): List<RecordingSessionEntity> =
        withContext(Dispatchers.IO) {
            val openSessions = repository.getSessionsByStatus(RecordingSessionStatus.RECORDING)
            val recovered = ArrayList<RecordingSessionEntity>()
            for (s in openSessions) {
                if (s.sessionId == excludeSessionId) continue
                val ecgCount = repository.getTotalEcgSampleCount(s.sessionId)
                val accCount = repository.getTotalAccSampleCount(s.sessionId)
                val bounds = repository.getSessionTimeBounds(s.sessionId)
                val totalGapMs = repository.getTotalGapDurationMs(s.sessionId)
                val gapCnt = repository.getGapCount(s.sessionId)
                val recordedSec = if (bounds != null && bounds.second > bounds.first) {
                    (bounds.second - bounds.first) / 1000L
                } else {
                    s.durationSeconds
                }
                val analyzableSec = ((recordedSec * 1000L - totalGapMs).coerceAtLeast(0L)) / 1000L
                val updatedMs = bounds?.second ?: s.lastUpdatedMs.coerceAtLeast(s.startTimestampMs)
                val note = if (s.notes.contains("Recovered", ignoreCase = true)) {
                    s.notes
                } else {
                    listOf(s.notes, "Recovered after unexpected stop").filter { it.isNotBlank() }.joinToString(" • ")
                }
                repository.updateSessionStatusAndCounts(
                    sessionId = s.sessionId,
                    status = RecordingSessionStatus.RECOVERED,
                    durationSeconds = recordedSec,
                    lastUpdatedMs = updatedMs,
                    ecgSampleCount = ecgCount,
                    accSampleCount = accCount,
                    notes = note
                )
                repository.updateSessionGapStats(
                    sessionId = s.sessionId,
                    recordedSec = recordedSec,
                    analyzableSec = analyzableSec,
                    totalGapMs = totalGapMs,
                    gapCount = gapCnt
                )
                repository.getSessionById(s.sessionId)?.let { recovered.add(it) }
                if (prefs.getString(KEY_ACTIVE_SESSION_ID, null) == s.sessionId) {
                    prefs.edit().remove(KEY_ACTIVE_SESSION_ID).apply()
                }
                Log.i(TAG, "Marked orphaned session ${s.sessionId} as RECOVERED (recorded=${recordedSec}s, analyzable=${analyzableSec}s, ecg=$ecgCount)")
            }
            if (recovered.isNotEmpty()) {
                _lastStatusMessage.value = if (recovered.size == 1) {
                    "Recovered interrupted recording (${recovered.first().ecgSampleCount} ECG samples saved)"
                } else {
                    "Recovered ${recovered.size} interrupted recordings"
                }
            }
            recovered
        }

    /**
     * Flushes any buffered ECG/ACC/HR chunks and gap records to Room right now.
     * Triggers incremental 5-minute windowed analysis when >= 5 minutes of new data exist.
     */
    suspend fun flushPendingChunks(
        flushAll: Boolean = true,
        forceEcg: Boolean = false,
        forceAcc: Boolean = false,
        forceHr: Boolean = false,
        forceGaps: Boolean = false
    ) = withContext(Dispatchers.IO) {
        var triggerAnalysisForSession: String? = null
        dbWriteMutex.withLock {
            val sid = currentSessionId ?: return@withLock
            var ecgBatch: List<EcgSample> = emptyList()
            var accBatch: List<AccSample> = emptyList()
            var hrBatch: List<HrLogSample> = emptyList()
            var gapBatch: List<GapRecordEntity> = emptyList()

            synchronized(bufferLock) {
                val shouldEcg = pendingEcg.isNotEmpty() && (
                    flushAll || forceEcg ||
                        pendingEcg.size >= ECG_CHUNK_TARGET_SAMPLES ||
                        (pendingEcg.last().timestampMs - pendingEcg.first().timestampMs) >= CHUNK_DURATION_MS
                    )
                if (shouldEcg) {
                    ecgBatch = ArrayList(pendingEcg)
                    pendingEcg.clear()
                }

                val shouldAcc = pendingAcc.isNotEmpty() && (
                    flushAll || forceAcc ||
                        pendingAcc.size >= ACC_CHUNK_TARGET_SAMPLES ||
                        (pendingAcc.last().timestampMs - pendingAcc.first().timestampMs) >= CHUNK_DURATION_MS
                    )
                if (shouldAcc) {
                    accBatch = ArrayList(pendingAcc)
                    pendingAcc.clear()
                }

                val shouldHr = pendingHr.isNotEmpty() && (
                    flushAll || forceHr ||
                        pendingHr.size >= HR_CHUNK_TARGET_SAMPLES ||
                        (pendingHr.last().timestampMs - pendingHr.first().timestampMs) >= CHUNK_DURATION_MS
                    )
                if (shouldHr) {
                    hrBatch = ArrayList(pendingHr)
                    pendingHr.clear()
                }

                if (pendingGaps.isNotEmpty() && (flushAll || forceGaps)) {
                    gapBatch = ArrayList(pendingGaps)
                    pendingGaps.clear()
                }
            }

            if (ecgBatch.isEmpty() && accBatch.isEmpty() && hrBatch.isEmpty() && gapBatch.isEmpty()) return@withLock

            var writeError: Exception? = null
            var ecgWritten = false
            var accWritten = false
            var hrWritten = false
            var gapsWritten = false

            if (ecgBatch.isNotEmpty()) {
                try {
                    repository.insertEcgChunk(sid, nextEcgChunkIndex++, ecgBatch)
                    persistedEcgCount += ecgBatch.size
                    ecgWritten = true
                } catch (e: Exception) {
                    writeError = e
                }
            }
            if (accBatch.isNotEmpty()) {
                try {
                    repository.insertAccChunk(sid, nextAccChunkIndex++, accBatch)
                    persistedAccCount += accBatch.size
                    accWritten = true
                } catch (e: Exception) {
                    if (writeError == null) writeError = e
                }
            }
            if (hrBatch.isNotEmpty()) {
                try {
                    repository.insertHrChunk(sid, nextHrChunkIndex++, hrBatch)
                    persistedHrCount += hrBatch.size
                    hrWritten = true
                } catch (e: Exception) {
                    if (writeError == null) writeError = e
                }
            }
            if (gapBatch.isNotEmpty()) {
                try {
                    for (g in gapBatch) {
                        repository.insertGapIgnore(g)
                    }
                    gapsWritten = true
                } catch (e: Exception) {
                    if (writeError == null) writeError = e
                }
            }

            // Never drop samples on a failed write: restore only the batches that were
            // not persisted so the next flush can retry them in chronological order.
            val failedEcg = ecgBatch.takeUnless { ecgWritten }.orEmpty()
            val failedAcc = accBatch.takeUnless { accWritten }.orEmpty()
            val failedHr = hrBatch.takeUnless { hrWritten }.orEmpty()
            val failedGaps = gapBatch.takeUnless { gapsWritten }.orEmpty()
            if (writeError != null) {
                restorePendingBatches(failedEcg, failedAcc, failedHr, failedGaps)
                val detail = writeError?.message ?: "Unknown storage error"
                Log.e(TAG, "Error flushing 10s chunks to Room for session $sid: $detail", writeError)
                _lastStatusMessage.value = "Save failed ($detail); samples kept for retry — check storage"
                return@withLock
            }

            try {
                val anchorStart = if (firstRecordedSampleMs > 0L) firstRecordedSampleMs else recordingStartMs
                val endTs = latestSampleMs.coerceAtLeast(anchorStart)
                val recordedSec = ((endTs - anchorStart) / 1000L).coerceAtLeast(0L)
                repository.updateSessionProgress(
                    sessionId = sid,
                    durationSeconds = recordedSec,
                    lastUpdatedMs = endTs,
                    ecgSampleCount = persistedEcgCount,
                    accSampleCount = persistedAccCount
                )

                val unanalyzedBase = if (analysisCursorMs > 0L) analysisCursorMs else anchorStart
                if (!flushAll && ecgBatch.isNotEmpty() && (endTs - unanalyzedBase) >= ANALYSIS_WINDOW_MS) {
                    triggerAnalysisForSession = sid
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error updating progress for session $sid: ${e.message}", e)
                _lastStatusMessage.value = "Save warning (${e.message ?: "progress update failed"}); recorded samples are stored"
            }
        }

        val sidToAnalyze = triggerAnalysisForSession
        if (sidToAnalyze != null) {
            scope.launch(Dispatchers.Default) {
                analyzePendingWindows(sidToAnalyze, 130f, lastSkinContact, flushTail = false)
            }
        }
    }

    /**
     * Puts unpersisted batches back at the front of the pending queues (oldest first)
     * so they are retried on the next flush without overwriting newer samples.
     */
    private fun restorePendingBatches(
        ecg: List<EcgSample>,
        acc: List<AccSample>,
        hr: List<HrLogSample>,
        gaps: List<GapRecordEntity>
    ) {
        if (ecg.isEmpty() && acc.isEmpty() && hr.isEmpty() && gaps.isEmpty()) return
        synchronized(bufferLock) {
            if (ecg.isNotEmpty()) {
                pendingEcg.addAll(0, ecg)
                while (pendingEcg.size > ECG_CHUNK_HARD_CAP) pendingEcg.removeAt(0)
            }
            if (acc.isNotEmpty()) {
                pendingAcc.addAll(0, acc)
                while (pendingAcc.size > ACC_CHUNK_HARD_CAP) pendingAcc.removeAt(0)
            }
            if (hr.isNotEmpty()) {
                pendingHr.addAll(0, hr)
                while (pendingHr.size > HR_CHUNK_HARD_CAP) pendingHr.removeAt(0)
            }
            if (gaps.isNotEmpty()) {
                pendingGaps.addAll(0, gaps)
            }
        }
    }

    /**
     * Stops recording, flushes remaining samples and gaps, finalizes 5-minute windowed
     * analysis through the end of the session, builds full-session summary stats via
     * SQL aggregates + paged Welford SDNN, and marks the session COMPLETE.
     */
    suspend fun stopRecording(
        bleContactDetected: Boolean? = null
    ): RecordingSessionEntity? = withContext(Dispatchers.IO) {
        timerJob?.cancel()
        timerJob = null

        val sid = currentSessionId ?: run {
            _isRecording.value = false
            _activeSessionId.value = null
            return@withContext null
        }
        val startMs = recordingStartMs

        // Stop accepting new samples under the same lock used by ingestion so the final
        // flush captures a complete, stable set of buffered samples and nothing is
        // buffered afterwards (which would otherwise sit until the next start clears it).
        synchronized(bufferLock) {
            _isRecording.value = false
        }
        flushPendingChunks(flushAll = true)

        val finalized = dbWriteMutex.withLock {
            val existing = repository.getSessionById(sid)
            val fs = existing?.sampleRateHz ?: 130f

            // Run remaining 5-minute overlapping analysis windows through end of recording.
            // If analysis fails, the raw ECG/ACC/HR data is already persisted, so still
            // finalize the session as COMPLETE instead of leaving it stuck as RECORDING.
            var analysisError: String? = null
            try {
                analyzePendingWindows(sid, fs, bleContactDetected, flushTail = true)
            } catch (e: Exception) {
                analysisError = e.message ?: "Unknown analysis error"
                Log.e(TAG, "Final analysis failed for session $sid: $analysisError", e)
            }

            val totalEcg = repository.getTotalEcgSampleCount(sid)
            val totalAcc = repository.getTotalAccSampleCount(sid)
            val bounds = repository.getSessionTimeBounds(sid)
            val totalGapMs = repository.getTotalGapDurationMs(sid)
            val gapCnt = repository.getGapCount(sid)

            val recordedSec = if (bounds != null && bounds.second > bounds.first) {
                (bounds.second - bounds.first) / 1000L
            } else {
                0L
            }
            val analyzableSec = ((recordedSec * 1000L - totalGapMs).coerceAtLeast(0L)) / 1000L
            val lastMs = bounds?.second ?: existing?.lastUpdatedMs ?: startMs

            val summary = try {
                computeFullSessionSummaryFromDb(sid)
            } catch (e: Exception) {
                Log.e(TAG, "Final summary failed for session $sid: ${e.message}", e)
                analysisError = analysisError ?: (e.message ?: "Unknown summary error")
                StreamingSummary(0, 0, 0, 0, 0, 0, 0, 0f, 0f)
            }
            val title = existing?.title ?: buildSessionTitle(startMs)
            val completed = RecordingSessionEntity(
                sessionId = sid,
                title = title,
                startTimestampMs = bounds?.first ?: startMs,
                durationSeconds = recordedSec,
                totalBeats = summary.totalBeats,
                svebCount = summary.svebCount,
                vebCount = summary.vebCount,
                coupletCount = summary.coupletCount,
                meanHr = summary.meanHr,
                minHr = summary.minHr,
                maxHr = summary.maxHr,
                sdnnMs = summary.sdnnMs,
                longestPauseMs = summary.longestPauseMs,
                sampleRateHz = fs,
                rawSamplesCsvPath = existing?.rawSamplesCsvPath,
                notes = existing?.notes ?: "",
                status = RecordingSessionStatus.COMPLETE,
                lastUpdatedMs = lastMs,
                ecgSampleCount = totalEcg,
                accSampleCount = totalAcc,
                recordedDurationSeconds = recordedSec,
                analyzableDurationSeconds = analyzableSec,
                totalGapDurationMs = totalGapMs,
                gapCount = gapCnt,
                analysisCursorMs = lastMs
            )
            try {
                repository.saveSession(completed)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to mark session $sid COMPLETE: ${e.message}", e)
                _lastStatusMessage.value = "Save warning (${e.message ?: "unable to finalize session"}); raw samples are stored"
                return@withLock existing
            }

            currentSessionId = null
            _activeSessionId.value = null
            _recordingDurationSeconds.value = 0L
            _lastCompletedSessionId.value = sid
            prefs.edit().remove(KEY_ACTIVE_SESSION_ID).apply()
            _lastStatusMessage.value = if (analysisError != null) {
                "Saved recording ($title) • $totalEcg ECG samples • analysis warning: $analysisError"
            } else {
                "Saved recording ($title) • $totalEcg ECG samples"
            }
            Log.i(
                TAG,
                "Completed session $sid (recorded=${recordedSec}s, analyzable=${analyzableSec}s, gaps=$gapCnt, beats=${summary.totalBeats}, analysisError=$analysisError)"
            )
            completed
        }
        finalized
    }

    /**
     * Analyzes un-analyzed persisted ECG in 5-minute windows (300 s) with 30 s overlap.
     * Commits only beats/events inside each window's non-overlapping core using real
     * sample timestamps and persists them incrementally as each window finishes.
     * Unique (sessionId, timestampMs) indexing prevents duplicates even after crash replay.
     */
    suspend fun analyzePendingWindows(
        sessionId: String,
        fs: Float,
        bleContactDetected: Boolean?,
        flushTail: Boolean
    ): Int = analysisMutex.withLock {
        val bounds = repository.getSessionTimeBounds(sessionId) ?: return@withLock 0
        val minTs = bounds.first
        val maxTs = bounds.second
        if (maxTs <= minTs) return@withLock 0

        val persistedCursor = repository.getSessionById(sessionId)?.analysisCursorMs ?: 0L
        var cursor = maxOf(persistedCursor, if (sessionId == currentSessionId) analysisCursorMs else 0L)
        if (flushTail && cursor >= maxTs) return@withLock 0

        var windowsProcessed = 0
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val stepMs = (ANALYSIS_WINDOW_MS - ANALYSIS_OVERLAP_MS).coerceAtLeast(60_000L)

        var winStart = if (cursor > 0L) (cursor - ANALYSIS_OVERLAP_MS).coerceAtLeast(minTs) else minTs

        while (true) {
            if (!flushTail && winStart + ANALYSIS_WINDOW_MS > maxTs) break
            if (flushTail && winStart > maxTs) break

            val winEnd = (winStart + ANALYSIS_WINDOW_MS).coerceAtMost(maxTs)
            val isFinalWindow = flushTail && winEnd >= maxTs
            val commitFromExclusive = cursor
            val commitToInclusive = if (isFinalWindow) Long.MAX_VALUE else (winEnd - (ANALYSIS_OVERLAP_MS / 2L))

            val samples = repository.getEcgSamplesInRange(sessionId, winStart, winEnd)
            if (samples.isEmpty()) {
                val nextCursor = if (isFinalWindow) maxTs else winEnd
                if (nextCursor > cursor) {
                    cursor = nextCursor
                    if (sessionId == currentSessionId) analysisCursorMs = cursor
                    repository.updateAnalysisCursor(sessionId, cursor)
                }
                if (isFinalWindow) break
                winStart = winEnd
                continue
            }

            // Detect any sample-level gaps that exist inside the persisted chunks too
            val storedGaps = repository.getGapsOverlappingRange(sessionId, winStart, winEnd)
                .map { TimeGap(it.startTimestampMs, it.endTimestampMs, it.reason) }
            val mergedGaps = mergeSampleGaps(samples, storedGaps)

            if (samples.size >= 260) {
                val sig = FloatArray(samples.size) { samples[it].filteredMv }
                val ts = LongArray(samples.size) { samples[it].timestampMs }
                val peaks = QrsDetector.detectRPeaks(sig, fs)
                if (peaks.size >= 2) {
                    val cls = BeatClassifier.classify(
                        peaks = peaks,
                        signal = sig,
                        fs = fs,
                        startTimestampMs = ts.first(),
                        bleContactDetected = bleContactDetected,
                        sampleTimestampsMs = ts,
                        gaps = mergedGaps
                    )

                    val beatEntities = ArrayList<BeatRecordEntity>(cls.annotations.size)
                    val newLogs = ArrayList<DetectionLogEntity>()

                    for (ann in cls.annotations) {
                        if (ann.timestampMs <= commitFromExclusive || ann.timestampMs > commitToInclusive) continue
                        beatEntities.add(
                            BeatRecordEntity(
                                sessionId = sessionId,
                                timestampMs = ann.timestampMs,
                                beatType = ann.beatType.name,
                                rrIntervalMs = ann.rrIntervalMs,
                                qrsWidthMs = ann.qrsWidthMs,
                                stElevationMv = ann.stElevationMv,
                                rAmplitudeMv = ann.rAmplitudeMv,
                                isCouplet = ann.isCouplet,
                                isTriplet = ann.isTriplet,
                                isBigeminy = ann.isBigeminy,
                                isTrigeminy = ann.isTrigeminy
                            )
                        )
                        if (ann.beatType == BeatType.SVEB || ann.beatType == BeatType.VEB) {
                            newLogs.add(
                                DetectionLogEntity(
                                    sessionId = sessionId,
                                    timestampMs = ann.timestampMs,
                                    eventType = ann.beatType.name,
                                    hrBpm = if (ann.rrIntervalMs > 0f) (60000f / ann.rrIntervalMs).roundToInt() else 0,
                                    rrIntervalMs = ann.rrIntervalMs,
                                    rAmplitudeMv = ann.rAmplitudeMv,
                                    description = "${ann.beatType.code} Extrasystole at ${timeFmt.format(Date(ann.timestampMs))}",
                                    severity = if (ann.beatType == BeatType.VEB) "WARNING" else "INFO"
                                )
                            )
                        }
                    }

                    for (ev in cls.events) {
                        if (ev.startTimestampMs <= commitFromExclusive || ev.startTimestampMs > commitToInclusive) continue
                        if (ev.type == RhythmEventType.PVC_ISOLATED || ev.type == RhythmEventType.PAC_ISOLATED) {
                            continue
                        }
                        newLogs.add(
                            DetectionLogEntity(
                                sessionId = sessionId,
                                timestampMs = ev.startTimestampMs,
                                eventType = ev.type.name,
                                hrBpm = 0,
                                rrIntervalMs = ev.durationSeconds * 1000f,
                                rAmplitudeMv = 0f,
                                description = ev.details,
                                severity = if (ev.type == RhythmEventType.VEB_RUN || ev.type == RhythmEventType.NSVT || ev.type == RhythmEventType.PAUSE) "CRITICAL" else "WARNING"
                            )
                        )
                    }

                    for (stEv in cls.stEvents) {
                        if (stEv.startTimestampMs <= commitFromExclusive || stEv.startTimestampMs > commitToInclusive) continue
                        newLogs.add(
                            DetectionLogEntity(
                                sessionId = sessionId,
                                timestampMs = stEv.startTimestampMs,
                                eventType = stEv.type.name,
                                hrBpm = 0,
                                rrIntervalMs = stEv.durationSeconds * 1000f,
                                rAmplitudeMv = 0f,
                                description = stEv.details,
                                severity = "INFO"
                            )
                        )
                    }

                    if (beatEntities.isNotEmpty()) {
                        repository.insertBeatsIgnore(beatEntities)
                    }
                    if (newLogs.isNotEmpty()) {
                        repository.logDetectionEvents(newLogs)
                    }
                }
            }

            windowsProcessed++
            cursor = if (isFinalWindow) maxTs else commitToInclusive
            if (sessionId == currentSessionId) analysisCursorMs = cursor
            repository.updateAnalysisCursor(sessionId, cursor)

            if (isFinalWindow) break
            val nextStart = (winStart + stepMs).coerceAtLeast(winStart + 1000L)
            winStart = nextStart
        }

        windowsProcessed
    }

    private fun mergeSampleGaps(samples: List<EcgSample>, storedGaps: List<TimeGap>): List<TimeGap> {
        if (samples.size < 2) return storedGaps
        val combined = ArrayList<TimeGap>(storedGaps)
        for (i in 1 until samples.size) {
            val prev = samples[i - 1].timestampMs
            val cur = samples[i].timestampMs
            if (cur - prev >= GAP_THRESHOLD_MS) {
                val alreadyCovered = combined.any { it.startTimestampMs <= prev && it.endTimestampMs >= cur }
                if (!alreadyCovered) {
                    combined.add(TimeGap(prev, cur, GAP_REASON_BLE_DROPOUT))
                }
            }
        }
        return combined
    }

    /**
     * Computes full-session summary metrics using SQL aggregates + paged Welford SDNN
     * (constant O(1) memory even for 48-hour recordings with >200,000 beats).
     */
    private suspend fun computeFullSessionSummaryFromDb(sessionId: String): StreamingSummary {
        val totalBeats = repository.getTotalCleanBeatCount(sessionId)
        val beatCounts = repository.getBeatCountsByType(sessionId)
        val eventCounts = repository.getEventCountsByType(sessionId)
        val hrStats = repository.getSessionHrStats(sessionId)
        val longestRr = repository.getLongestRrMs(sessionId)

        val svebCount = beatCounts[BeatType.SVEB.name] ?: 0
        val vebCount = beatCounts[BeatType.VEB.name] ?: 0
        val coupletCount = eventCounts[RhythmEventType.VEB_COUPLET.name] ?: 0

        // Welford online variance across paged beat records
        var rrCount = 0L
        var rrMean = 0.0
        var rrM2 = 0.0
        var offset = 0
        val pageSize = 2000
        while (true) {
            val page = repository.getBeatsPage(sessionId, pageSize, offset)
            if (page.isEmpty()) break
            for (b in page) {
                if (b.beatType != BeatType.ARTIFACT.name && b.rrIntervalMs in 200f..5000f) {
                    val rr = b.rrIntervalMs.toDouble()
                    rrCount++
                    val delta = rr - rrMean
                    rrMean += delta / rrCount
                    rrM2 += delta * (rr - rrMean)
                }
            }
            if (page.size < pageSize) break
            offset += page.size
        }
        val sdnn = if (rrCount > 1) sqrt(rrM2 / (rrCount - 1)).toFloat() else 0f

        return StreamingSummary(
            totalBeats = totalBeats,
            svebCount = svebCount,
            vebCount = vebCount,
            coupletCount = coupletCount,
            meanHr = hrStats?.avgHr?.roundToInt() ?: 0,
            minHr = hrStats?.minHr ?: 0,
            maxHr = hrStats?.maxHr ?: 0,
            sdnnMs = sdnn,
            longestPauseMs = longestRr
        )
    }

    private fun startElapsedTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && _isRecording.value) {
                delay(1000L)
                if (recordingStartMs > 0L) {
                    _recordingDurationSeconds.value =
                        ((System.currentTimeMillis() - recordingStartMs) / 1000L).coerceAtLeast(0L)
                }
            }
        }
    }

    private fun buildInitialSession(sessionId: String, startTimeMs: Long, sampleRateHz: Float) =
        RecordingSessionEntity(
            sessionId = sessionId,
            title = buildSessionTitle(startTimeMs),
            startTimestampMs = startTimeMs,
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
            sampleRateHz = sampleRateHz,
            status = RecordingSessionStatus.RECORDING,
            lastUpdatedMs = startTimeMs,
            ecgSampleCount = 0L,
            accSampleCount = 0L,
            recordedDurationSeconds = 0L,
            analyzableDurationSeconds = 0L,
            totalGapDurationMs = 0L,
            gapCount = 0,
            analysisCursorMs = 0L
        )

    private fun buildSessionTitle(startTimeMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date(startTimeMs))
        return "Polar H10 Holter $stamp"
    }

    fun release() {
        timerJob?.cancel()
        timerJob = null
        if (ownsScope) {
            scope.cancel()
        }
    }

    private data class StreamingSummary(
        val totalBeats: Int,
        val svebCount: Int,
        val vebCount: Int,
        val coupletCount: Int,
        val meanHr: Int,
        val minHr: Int,
        val maxHr: Int,
        val sdnnMs: Float,
        val longestPauseMs: Float
    )

    companion object {
        private const val TAG = "HolterSessionRecorder"
        const val PREFS_NAME = "polar_holter_prefs"
        const val KEY_ACTIVE_SESSION_ID = "active_recording_session_id"

        const val GAP_THRESHOLD_MS = BeatClassifier.GAP_THRESHOLD_MS
        const val GAP_REASON_BLE_DROPOUT = "BLE_DROPOUT"
        const val GAP_REASON_PROCESS_RESTART = "PROCESS_RESTART"

        const val MAX_LIVE_ECG_SAMPLES = 7800 // 60 s @ 130 Hz
        const val MAX_LIVE_ACC_SAMPLES = 3000 // 60 s @ 50 Hz
        const val MAX_LIVE_HR_POINTS = 2880   // 48 h @ 1/min

        const val ANALYSIS_WINDOW_MS = 300_000L // 5-minute analysis window
        const val ANALYSIS_OVERLAP_MS = 30_000L // 30 s overlap across boundaries

        const val CHUNK_DURATION_MS = 10_000L
        const val ECG_CHUNK_TARGET_SAMPLES = 1300
        const val ECG_CHUNK_HARD_CAP = 2600
        const val ACC_CHUNK_TARGET_SAMPLES = 500
        const val ACC_CHUNK_HARD_CAP = 1000
        const val HR_CHUNK_TARGET_SAMPLES = 10
        const val HR_CHUNK_HARD_CAP = 20

        const val HR_LOG_INTERVAL_MS = 1000L
        const val HR_CHART_INTERVAL_MS = 60_000L
    }
}
