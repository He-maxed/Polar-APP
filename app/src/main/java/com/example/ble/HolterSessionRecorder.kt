package com.example.ble

import android.content.Context
import android.util.Log
import com.example.data.DetectionLogEntity
import com.example.data.EcgRepository
import com.example.data.RecordingSessionEntity
import com.example.data.RecordingSessionStatus
import com.example.dsp.BeatClassifier
import com.example.dsp.QrsDetector
import com.example.model.AccSample
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.HrLogSample
import com.example.model.RhythmEventType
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
 * - Keeps at most 60 s of ECG (7,800 @ 130 Hz) and ACC (3,000 @ 50 Hz) samples in RAM.
 * - Marks sessions COMPLETE on clean Stop after streaming chunk-by-chunk summary calculation.
 * - Supports seamless process-kill resume (continuing chunkIndex) or marking orphaned
 *   RECORDING sessions as RECOVERED so zero recorded data is ever lost or hidden.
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

    // Pending 10-second flush buffers (bounded!)
    private val pendingEcg = ArrayList<EcgSample>(ECG_CHUNK_TARGET_SAMPLES + 64)
    private val pendingAcc = ArrayList<AccSample>(ACC_CHUNK_TARGET_SAMPLES + 32)
    private val pendingHr = ArrayList<HrLogSample>(HR_CHUNK_TARGET_SAMPLES + 8)

    // Bounded 60-second live ring buffers for UI oscilloscope / real-time quality / activity preview
    private val liveEcgRing = ArrayDeque<EcgSample>(MAX_LIVE_ECG_SAMPLES)
    private val liveAccRing = ArrayDeque<AccSample>(MAX_LIVE_ACC_SAMPLES)
    private val liveHrRing = ArrayDeque<Pair<Long, Int>>(MAX_LIVE_HR_POINTS)

    private var lastHrLogTimeMs = 0L
    private var lastHrChartTimeMs = 0L
    private var timerJob: Job? = null

    @Volatile
    private var currentSessionId: String? = null
    @Volatile
    private var recordingStartMs: Long = 0L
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

    // ---- Bounded in-memory buffer inspection helpers (also used by service & tests) ----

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

        var shouldFlushEcg = false
        var shouldFlushHr = false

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

            if (_isRecording.value && currentSessionId != null) {
                if (safe.timestampMs > latestSampleMs) latestSampleMs = safe.timestampMs
                if (pendingEcg.size >= ECG_CHUNK_HARD_CAP) {
                    // Safety valve: drop oldest only if disk I/O has completely stalled past 20 s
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

        if (shouldFlushEcg || shouldFlushHr) {
            scope.launch(Dispatchers.IO) {
                flushPendingChunks(flushAll = false, forceEcg = shouldFlushEcg, forceHr = shouldFlushHr)
            }
        }
        return shouldFlushEcg || shouldFlushHr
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
            // If an old session was somehow left active in memory, flush it first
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
                lastHrLogTimeMs = 0L
            }
            currentSessionId = sid
            recordingStartMs = startTimeMs
            latestSampleMs = startTimeMs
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
     * preserving all previously flushed chunks and continuing chunkIndex monotonically.
     * Any other older RECORDING sessions are marked RECOVERED.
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
        // Mark any additional stale RECORDING rows as RECOVERED so only one stays active
        markOrphanedSessionsRecovered(excludeSessionId = target.sessionId)

        val nextEcgIdx = repository.getNextEcgChunkIndex(target.sessionId)
        val nextAccIdx = repository.getNextAccChunkIndex(target.sessionId)
        val nextHrIdx = repository.getNextHrChunkIndex(target.sessionId)
        val ecgCount = repository.getTotalEcgSampleCount(target.sessionId)
        val accCount = repository.getTotalAccSampleCount(target.sessionId)
        val hrCount = repository.getTotalHrSampleCount(target.sessionId)
        val bounds = repository.getSessionTimeBounds(target.sessionId)
        val elapsedSec = ((System.currentTimeMillis() - target.startTimestampMs) / 1000L)
            .coerceAtLeast(target.durationSeconds)

        synchronized(bufferLock) {
            pendingEcg.clear()
            pendingAcc.clear()
            pendingHr.clear()
            lastHrLogTimeMs = 0L
        }
        currentSessionId = target.sessionId
        recordingStartMs = target.startTimestampMs
        latestSampleMs = bounds?.second ?: target.lastUpdatedMs.coerceAtLeast(target.startTimestampMs)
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
            "Resumed RECORDING session ${target.sessionId} at ecgChunk=$nextEcgIdx, accChunk=$nextAccIdx, ecgSamples=$ecgCount"
        )
        target.copy(
            durationSeconds = elapsedSec,
            ecgSampleCount = ecgCount,
            accSampleCount = accCount
        )
    }

    /**
     * Marks any orphaned RECORDING sessions as RECOVERED (keeping all chunks intact and
     * visible in Saved Recordings), recalculating real durations and sample counts from disk.
     */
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
                val fs = s.sampleRateHz.coerceAtLeast(1f)
                val durationFromSamples = (ecgCount / fs).toLong()
                val durationFromBounds = if (bounds != null && bounds.second > bounds.first) {
                    (bounds.second - bounds.first) / 1000L
                } else 0L
                val finalDuration = maxOf(s.durationSeconds, durationFromSamples, durationFromBounds)
                val updatedMs = bounds?.second ?: s.lastUpdatedMs.coerceAtLeast(s.startTimestampMs + finalDuration * 1000L)
                val note = if (s.notes.contains("Recovered", ignoreCase = true)) {
                    s.notes
                } else {
                    listOf(s.notes, "Recovered after unexpected stop").filter { it.isNotBlank() }.joinToString(" • ")
                }
                repository.updateSessionStatusAndCounts(
                    sessionId = s.sessionId,
                    status = RecordingSessionStatus.RECOVERED,
                    durationSeconds = finalDuration,
                    lastUpdatedMs = updatedMs,
                    ecgSampleCount = ecgCount,
                    accSampleCount = accCount,
                    notes = note
                )
                repository.getSessionById(s.sessionId)?.let { recovered.add(it) }
                if (prefs.getString(KEY_ACTIVE_SESSION_ID, null) == s.sessionId) {
                    prefs.edit().remove(KEY_ACTIVE_SESSION_ID).apply()
                }
                Log.i(TAG, "Marked orphaned session ${s.sessionId} as RECOVERED (duration=${finalDuration}s, ecg=$ecgCount, acc=$accCount)")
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
     * Flushes any buffered ECG/ACC/HR samples to Room chunks right now.
     */
    suspend fun flushPendingChunks(
        flushAll: Boolean = true,
        forceEcg: Boolean = false,
        forceAcc: Boolean = false,
        forceHr: Boolean = false
    ) = withContext(Dispatchers.IO) {
        dbWriteMutex.withLock {
            val sid = currentSessionId ?: return@withLock
            var ecgBatch: List<EcgSample> = emptyList()
            var accBatch: List<AccSample> = emptyList()
            var hrBatch: List<HrLogSample> = emptyList()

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
            }

            if (ecgBatch.isEmpty() && accBatch.isEmpty() && hrBatch.isEmpty()) return@withLock

            try {
                if (ecgBatch.isNotEmpty()) {
                    repository.insertEcgChunk(sid, nextEcgChunkIndex++, ecgBatch)
                    persistedEcgCount += ecgBatch.size
                }
                if (accBatch.isNotEmpty()) {
                    repository.insertAccChunk(sid, nextAccChunkIndex++, accBatch)
                    persistedAccCount += accBatch.size
                }
                if (hrBatch.isNotEmpty()) {
                    repository.insertHrChunk(sid, nextHrChunkIndex++, hrBatch)
                    persistedHrCount += hrBatch.size
                }

                val now = latestSampleMs.coerceAtLeast(System.currentTimeMillis())
                val durFromClock = ((now - recordingStartMs) / 1000L).coerceAtLeast(0L)
                val durFromSamples = (persistedEcgCount / 130L)
                val finalDur = maxOf(_recordingDurationSeconds.value, durFromClock, durFromSamples)
                repository.updateSessionProgress(
                    sessionId = sid,
                    durationSeconds = finalDur,
                    lastUpdatedMs = now,
                    ecgSampleCount = persistedEcgCount,
                    accSampleCount = persistedAccCount
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error flushing 10s chunks to Room for session $sid: ${e.message}", e)
            }
        }
    }

    /**
     * Stops recording, flushes remaining samples, computes real clinical summary metrics
     * streaming chunk-by-chunk (<= 60 s window in RAM), and marks the session COMPLETE.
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

        // Flush final tail samples to Room BEFORE flipping currentSessionId to null
        flushPendingChunks(flushAll = true)

        _isRecording.value = false
        val finalized = dbWriteMutex.withLock {
            val totalEcg = repository.getTotalEcgSampleCount(sid)
            val totalAcc = repository.getTotalAccSampleCount(sid)
            val bounds = repository.getSessionTimeBounds(sid)
            val existing = repository.getSessionById(sid)
            val fs = existing?.sampleRateHz ?: 130f

            val durationSec = maxOf(
                _recordingDurationSeconds.value,
                (totalEcg / fs).toLong(),
                if (bounds != null && bounds.second > bounds.first) (bounds.second - bounds.first) / 1000L else 0L
            )
            val lastMs = bounds?.second ?: System.currentTimeMillis()

            val summary = analyzeSessionStreaming(sid, fs, bleContactDetected)
            val title = existing?.title ?: buildSessionTitle(startMs)
            val completed = RecordingSessionEntity(
                sessionId = sid,
                title = title,
                startTimestampMs = startMs,
                durationSeconds = durationSec,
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
                accSampleCount = totalAcc
            )
            repository.saveSession(completed)

            currentSessionId = null
            _activeSessionId.value = null
            _recordingDurationSeconds.value = 0L
            _lastCompletedSessionId.value = sid
            prefs.edit().remove(KEY_ACTIVE_SESSION_ID).apply()
            _lastStatusMessage.value = "Saved recording ($title) • ${totalEcg} ECG samples"
            Log.i(TAG, "Completed session $sid (duration=${durationSec}s, beats=${summary.totalBeats}, ecg=$totalEcg, acc=$totalAcc)")
            completed
        }
        finalized
    }

    /**
     * Streaming chunk-by-chunk clinical summary calculation keeping at most 60 s of ECG
     * samples in RAM (with 10 s overlap between adjacent windows so beats at chunk borders
     * are not missed or double-counted).
     */
    private suspend fun analyzeSessionStreaming(
        sessionId: String,
        fs: Float,
        bleContactDetected: Boolean?
    ): StreamingSummary {
        var totalBeats = 0
        var svebCount = 0
        var vebCount = 0
        var coupletCount = 0
        var minHr = Int.MAX_VALUE
        var maxHr = 0
        var hrSum = 0L
        var hrCount = 0
        var longestPauseMs = 0f

        // Welford's online algorithm for SDNN (O(1) memory across 48 h!)
        var rrCount = 0L
        var rrMean = 0.0
        var rrM2 = 0.0

        var lastCountedBeatMs = Long.MIN_VALUE
        val windowSamples = ArrayList<EcgSample>(MAX_LIVE_ECG_SAMPLES)
        val overlapSamples = (10 * fs).toInt().coerceAtLeast(130) // 10 s overlap

        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        suspend fun processWindow(window: List<EcgSample>, isFirstWindow: Boolean) {
            if (window.size < 260) return
            val sig = FloatArray(window.size) { window[it].filteredMv }
            val startTs = window.first().timestampMs
            val peaks = QrsDetector.detectRPeaks(sig, fs)
            if (peaks.size < 2) return
            val cls = BeatClassifier.classify(
                peaks = peaks,
                signal = sig,
                fs = fs,
                startTimestampMs = startTs,
                bleContactDetected = bleContactDetected
            )

            val cutoffMs = if (isFirstWindow) Long.MIN_VALUE else lastCountedBeatMs + 220L
            val newLogs = ArrayList<DetectionLogEntity>()

            for (ann in cls.annotations) {
                if (ann.timestampMs <= cutoffMs) continue
                lastCountedBeatMs = ann.timestampMs
                totalBeats++
                if (ann.beatType == BeatType.SVEB) {
                    svebCount++
                    newLogs.add(
                        DetectionLogEntity(
                            sessionId = sessionId,
                            timestampMs = ann.timestampMs,
                            eventType = ann.beatType.name,
                            hrBpm = if (ann.rrIntervalMs > 0f) (60000f / ann.rrIntervalMs).roundToInt() else 0,
                            rrIntervalMs = ann.rrIntervalMs,
                            rAmplitudeMv = ann.rAmplitudeMv,
                            description = "${ann.beatType.code} Extrasystole at ${timeFmt.format(Date(ann.timestampMs))}",
                            severity = "INFO"
                        )
                    )
                } else if (ann.beatType == BeatType.VEB) {
                    vebCount++
                    newLogs.add(
                        DetectionLogEntity(
                            sessionId = sessionId,
                            timestampMs = ann.timestampMs,
                            eventType = ann.beatType.name,
                            hrBpm = if (ann.rrIntervalMs > 0f) (60000f / ann.rrIntervalMs).roundToInt() else 0,
                            rrIntervalMs = ann.rrIntervalMs,
                            rAmplitudeMv = ann.rAmplitudeMv,
                            description = "${ann.beatType.code} Extrasystole at ${timeFmt.format(Date(ann.timestampMs))}",
                            severity = "WARNING"
                        )
                    )
                }

                if (ann.rrIntervalMs in 200f..5000f) {
                    val rr = ann.rrIntervalMs.toDouble()
                    rrCount++
                    val delta = rr - rrMean
                    rrMean += delta / rrCount
                    rrM2 += delta * (rr - rrMean)
                    if (ann.rrIntervalMs > longestPauseMs) longestPauseMs = ann.rrIntervalMs

                    val bpm = (60000f / ann.rrIntervalMs).roundToInt().coerceIn(25, 280)
                    if (bpm < minHr) minHr = bpm
                    if (bpm > maxHr) maxHr = bpm
                    hrSum += bpm
                    hrCount++
                }
            }

            for (ev in cls.events) {
                if (ev.startTimestampMs <= cutoffMs) continue
                if (ev.type == RhythmEventType.VEB_COUPLET) {
                    coupletCount++
                }
                if (ev.type == RhythmEventType.PAUSE && ev.durationSeconds * 1000f > longestPauseMs) {
                    longestPauseMs = ev.durationSeconds * 1000f
                }
                if (ev.type == RhythmEventType.TACHYCARDIA ||
                    ev.type == RhythmEventType.NS_SVT ||
                    ev.type == RhythmEventType.NSVT ||
                    ev.type == RhythmEventType.VEB_RUN ||
                    ev.type == RhythmEventType.AIVR ||
                    ev.type == RhythmEventType.AFIB_SUSPECT ||
                    ev.type == RhythmEventType.PAUSE
                ) {
                    newLogs.add(
                        DetectionLogEntity(
                            sessionId = sessionId,
                            timestampMs = ev.startTimestampMs,
                            eventType = ev.type.name,
                            hrBpm = 0,
                            rrIntervalMs = 0f,
                            rAmplitudeMv = 0f,
                            description = ev.details,
                            severity = "ALERT"
                        )
                    )
                }
            }

            if (newLogs.isNotEmpty()) {
                repository.logDetectionEvents(newLogs)
            }
        }

        var isFirst = true
        repository.forEachEcgChunk(sessionId) { _, chunkSamples ->
            for (s in chunkSamples) {
                windowSamples.add(s)
                if (windowSamples.size >= MAX_LIVE_ECG_SAMPLES) {
                    processWindow(windowSamples, isFirst)
                    isFirst = false
                    val keepFrom = (windowSamples.size - overlapSamples).coerceAtLeast(0)
                    val tail = ArrayList(windowSamples.subList(keepFrom, windowSamples.size))
                    windowSamples.clear()
                    windowSamples.addAll(tail)
                }
            }
        }
        if (windowSamples.size >= 260) {
            processWindow(windowSamples, isFirst)
        }

        val meanHr = if (hrCount > 0) (hrSum.toDouble() / hrCount).roundToInt() else 0
        val finalMinHr = if (minHr == Int.MAX_VALUE) 0 else minHr
        val sdnn = if (rrCount > 1) sqrt(rrM2 / (rrCount - 1)).toFloat() else 0f

        return StreamingSummary(
            totalBeats = totalBeats,
            svebCount = svebCount,
            vebCount = vebCount,
            coupletCount = coupletCount,
            meanHr = meanHr,
            minHr = finalMinHr,
            maxHr = maxHr,
            sdnnMs = sdnn,
            longestPauseMs = longestPauseMs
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
            accSampleCount = 0L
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

        const val MAX_LIVE_ECG_SAMPLES = 7800 // 60 s @ 130 Hz
        const val MAX_LIVE_ACC_SAMPLES = 3000 // 60 s @ 50 Hz
        const val MAX_LIVE_HR_POINTS = 2880   // 48 h @ 1/min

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
