package com.example

import com.example.data.EdfExporter
import com.example.data.RecordingSessionEntity
import com.example.dsp.BodyPosition
import com.example.dsp.BreathPhase
import com.example.dsp.BreathingPreset
import com.example.dsp.GuidedBreathingEngine
import com.example.dsp.HeartRateRecoveryTracker
import com.example.dsp.HrrStage
import com.example.dsp.LongTermTrendsCalculator
import com.example.dsp.PreCheckVerdict
import com.example.dsp.PreRecordingSignalCheck
import com.example.dsp.SleepSummaryAnalyzer
import com.example.dsp.TrendGrouping
import com.example.model.AccSample
import com.example.model.EcgSample
import com.example.model.HolterReportSummary
import com.example.model.HrvResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs

class V181FeaturesTest {

    // ---- 1. EDF Export ----

    @Test
    fun edfHeader_hasExact512BytesAndValidAsciiFields() {
        val header = EdfExporter.buildHeader(
            patientId = "X X X X",
            recordingId = "Startdate PolarH10 Test",
            startTimestampMs = 1700000000000L,
            sampleRateHz = 130,
            numDataRecords = 5
        )
        assertEquals(512, header.size)
        val ascii = String(header, StandardCharsets.US_ASCII)
        assertEquals("0       ", ascii.substring(0, 8))
        assertEquals("512     ", ascii.substring(184, 192))
        assertEquals("5       ", ascii.substring(236, 244))
        assertEquals("1       ", ascii.substring(244, 252))
        assertEquals("1   ", ascii.substring(252, 256))
        // Signal label & samples/record
        assertEquals("ECG Polar H10   ", ascii.substring(256, 272))
        assertEquals("uV      ", ascii.substring(352, 360))
        assertEquals("130     ", ascii.substring(472, 480))
    }

    @Test
    fun edfWriteSamples_roundTrips16BitSamplesAndPadsFinalRecord() {
        val samples = List(150) { i ->
            val uv = ((i - 75) * 15).toFloat() // -1125..+1110 uV
            EcgSample(timestampMs = 1000L + i * 7L, microvolts = uv, filteredMv = uv / 1000f)
        }
        val out = ByteArrayOutputStream()
        val result = EdfExporter.writeSamples(out, samples, sessionTitle = "RoundTrip", sampleRateHz = 130)

        assertEquals(150, result.samplesWritten)
        assertEquals(2, result.dataRecordsWritten)
        val bytes = out.toByteArray()
        assertEquals(512 + 2 * 130 * 2, bytes.size)

        val buf = ByteBuffer.wrap(bytes, 512, bytes.size - 512).order(ByteOrder.LITTLE_ENDIAN)
        val firstDigital = buf.short
        val recoveredFirst = EdfExporter.digitalToMicrovolts(firstDigital)
        assertTrue("Expected ~-1125 uV, got $recoveredFirst", abs(recoveredFirst - (-1125f)) < 2f)

        // Check a mid-array sample (index 75 == 0 uV)
        val zeroDigital = ByteBuffer.wrap(bytes, 512 + 75 * 2, 2).order(ByteOrder.LITTLE_ENDIAN).short
        assertTrue(abs(EdfExporter.digitalToMicrovolts(zeroDigital)) < 2f)

        // Padded trailing sample (index 200) must be 0
        val padded = ByteBuffer.wrap(bytes, 512 + 200 * 2, 2).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(0.toShort(), padded)
    }

    // ---- 2. Long-Term Trends ----

    private fun makeSession(
        id: String,
        date: LocalDate,
        minHr: Int,
        meanHr: Int,
        sdnn: Float,
        pac: Int,
        pvc: Int
    ): RecordingSessionEntity {
        val ts = LongTermTrendsCalculator.epochMsFor(date, hour = 8, zoneId = ZoneOffset.UTC)
        return RecordingSessionEntity(
            sessionId = id,
            title = "Session $id",
            startTimestampMs = ts,
            durationSeconds = 3600L,
            totalBeats = 4000,
            svebCount = pac,
            vebCount = pvc,
            coupletCount = 0,
            meanHr = meanHr,
            minHr = minHr,
            maxHr = meanHr + 40,
            sdnnMs = sdnn,
            longestPauseMs = 1100f
        )
    }

    @Test
    fun longTermTrends_groupsByDayAndWeekCorrectly() {
        val s1 = makeSession("1", LocalDate.of(2027, 1, 4), minHr = 52, meanHr = 64, sdnn = 60f, pac = 5, pvc = 2) // Mon
        val s2 = makeSession("2", LocalDate.of(2027, 1, 4), minHr = 56, meanHr = 68, sdnn = 80f, pac = 3, pvc = 1) // Same Mon
        val s3 = makeSession("3", LocalDate.of(2027, 1, 6), minHr = 50, meanHr = 62, sdnn = 70f, pac = 4, pvc = 0) // Same week Wed
        val s4 = makeSession("4", LocalDate.of(2027, 1, 12), minHr = 58, meanHr = 70, sdnn = 50f, pac = 2, pvc = 4) // Next week

        val byDay = LongTermTrendsCalculator.compute(listOf(s1, s2, s3, s4), TrendGrouping.DAY, ZoneOffset.UTC)
        assertEquals(3, byDay.points.size)
        assertEquals(54, byDay.points[0].restingHrBpm)
        assertEquals(70f, byDay.points[0].hrvSdnnMs, 0.1f)
        assertEquals(8, byDay.points[0].pacCount)
        assertEquals(3, byDay.points[0].pvcCount)
        assertEquals(11, byDay.points[0].totalEctopic)

        val byWeek = LongTermTrendsCalculator.compute(listOf(s1, s2, s3, s4), TrendGrouping.WEEK, ZoneOffset.UTC)
        assertEquals(2, byWeek.points.size)
        assertEquals(3, byWeek.points[0].sessionCount)
        assertEquals(12, byWeek.points[0].pacCount)
        assertEquals(3, byWeek.points[0].pvcCount)
        assertEquals(1, byWeek.points[1].sessionCount)
        assertEquals(6, byWeek.points[1].totalEctopic)
        assertEquals(21, byWeek.totalEctopic)
    }

    // ---- 3. Pre-Recording Signal Check ----

    @Test
    fun preRecordingCheck_handlesDisconnectedPoorAndFlatline() {
        val disconnected = PreRecordingSignalCheck.evaluate(
            recentSamplesMv = FloatArray(0),
            sampleRateHz = 130f,
            isConnected = false,
            bleContactDetected = null,
            heartRateBpm = 0
        )
        assertEquals(PreCheckVerdict.NO_SIGNAL, disconnected.verdict)
        assertFalse(disconnected.canStartCleanly)

        val noContact = PreRecordingSignalCheck.evaluate(
            recentSamplesMv = FloatArray(260) { 0.2f },
            sampleRateHz = 130f,
            isConnected = true,
            bleContactDetected = false,
            heartRateBpm = 0
        )
        assertEquals(PreCheckVerdict.POOR, noContact.verdict)
        assertFalse(noContact.canStartCleanly)

        val flatline = PreRecordingSignalCheck.evaluate(
            recentSamplesMv = FloatArray(390) { 0.001f },
            sampleRateHz = 130f,
            isConnected = true,
            bleContactDetected = true,
            heartRateBpm = 62
        )
        assertEquals(PreCheckVerdict.POOR, flatline.verdict)
        assertFalse(flatline.canStartCleanly)
    }

    @Test
    fun preRecordingCheck_acceptsCleanSyntheticEcg() {
        val fs = 130f
        val samples = FloatArray(390) { i ->
            val phase = i % 130
            when (phase) {
                20 -> 1.1f
                21 -> 0.5f
                19 -> -0.15f
                else -> 0.02f * kotlin.math.sin(i * 0.05).toFloat()
            }
        }
        val res = PreRecordingSignalCheck.evaluate(
            recentSamplesMv = samples,
            sampleRateHz = fs,
            isConnected = true,
            bleContactDetected = true,
            heartRateBpm = 60
        )
        assertEquals(PreCheckVerdict.READY, res.verdict)
        assertTrue(res.canStartCleanly)
    }

    // ---- 4. Guided Breathing & Live HRV ----

    @Test
    fun guidedBreathing_transitionsPhasesAndComputesRollingHrv() {
        val fIn = GuidedBreathingEngine.frameAt(BreathingPreset.BOX, elapsedSec = 2f)
        assertEquals(BreathPhase.INHALE, fIn.phase)
        assertTrue(fIn.expansion in 0.5f..0.9f)

        val fHoldIn = GuidedBreathingEngine.frameAt(BreathingPreset.BOX, elapsedSec = 6f)
        assertEquals(BreathPhase.HOLD_IN, fHoldIn.phase)
        assertEquals(1.0f, fHoldIn.expansion, 0.01f)

        val fExhale = GuidedBreathingEngine.frameAt(BreathingPreset.BOX, elapsedSec = 10f)
        assertEquals(BreathPhase.EXHALE, fExhale.phase)

        val fHoldOut = GuidedBreathingEngine.frameAt(BreathingPreset.BOX, elapsedSec = 14f)
        assertEquals(BreathPhase.HOLD_OUT, fHoldOut.phase)
        assertEquals(0.35f, fHoldOut.expansion, 0.01f)

        val fNextCycle = GuidedBreathingEngine.frameAt(BreathingPreset.BOX, elapsedSec = 17f)
        assertEquals(1, fNextCycle.completedCycles)
        assertEquals(BreathPhase.INHALE, fNextCycle.phase)

        val hrv = GuidedBreathingEngine.computeLiveHrv(
            recentRrMs = floatArrayOf(800f, 850f, 900f, 850f, 800f),
            recentHrSamples = listOf(66, 70, 75, 72)
        )
        assertEquals(50f, hrv.rollingRmssdMs, 0.5f)
        assertEquals(9, hrv.hrAmplitudeBpm)
    }

    // ---- 5. Heart Rate Recovery ----

    @Test
    fun hrrTracker_capturesPeakHrr1AndHrr2() {
        val t0 = 1_000_000L
        var st = HeartRateRecoveryTracker.startExercise(t0, currentHrBpm = 110)
        assertEquals(HrrStage.EXERCISING, st.stage)

        st = HeartRateRecoveryTracker.onHeartRateTick(st, t0 + 30_000L, hrBpm = 165)
        st = HeartRateRecoveryTracker.onHeartRateTick(st, t0 + 60_000L, hrBpm = 158)
        assertEquals(165, st.peakHrBpm)

        st = HeartRateRecoveryTracker.startRecovery(st, t0 + 60_000L, currentHrBpm = 158)
        assertEquals(HrrStage.RECOVERING, st.stage)
        assertEquals(165, st.peakHrBpm)

        st = HeartRateRecoveryTracker.onHeartRateTick(st, t0 + 120_000L, hrBpm = 135) // 60s recovery
        assertEquals(135, st.hrAt1Min)
        assertEquals(30, st.hrr1Bpm)
        assertEquals(HrrStage.RECOVERING, st.stage)

        st = HeartRateRecoveryTracker.onHeartRateTick(st, t0 + 180_000L, hrBpm = 115) // 120s recovery
        assertEquals(115, st.hrAt2Min)
        assertEquals(50, st.hrr2Bpm)
        assertEquals(HrrStage.COMPLETE, st.stage)
    }

    // ---- 6. Sleep Summary & Body Position ----

    @Test
    fun sleepSummary_classifiesBodyPositionsAndHandlesEmptyAcc() {
        assertEquals(BodyPosition.SUPINE, SleepSummaryAnalyzer.classifySample(AccSample(0L, 0, 50, 990)))
        assertEquals(BodyPosition.PRONE, SleepSummaryAnalyzer.classifySample(AccSample(0L, 0, 50, -990)))
        assertEquals(BodyPosition.LEFT_SIDE, SleepSummaryAnalyzer.classifySample(AccSample(0L, 0, 990, 50)))
        assertEquals(BodyPosition.RIGHT_SIDE, SleepSummaryAnalyzer.classifySample(AccSample(0L, 0, -990, 50)))
        assertEquals(BodyPosition.UPRIGHT, SleepSummaryAnalyzer.classifySample(AccSample(0L, 990, 0, 50)))
        assertEquals(BodyPosition.UNKNOWN, SleepSummaryAnalyzer.classifySample(AccSample(0L, 2000, 0, 0)))

        val report = HolterReportSummary(
            sessionTitle = "Overnight",
            startTimestampMs = 1700000000000L,
            endTimestampMs = 1700000000000L + 7 * 3600_000L,
            durationSeconds = 7 * 3600L,
            sampleRateHz = 130f,
            totalBeats = 25000,
            minHrBpm = 46,
            minHrTimeMs = 1700010000000L,
            meanHrBpm = 58,
            maxHrBpm = 92,
            maxHrTimeMs = 1700020000000L,
            pvcTotal = 3,
            pvcBurdenPercent = 0.01f,
            pvcCouplets = 0,
            pvcTriplets = 0,
            vtRuns = 0,
            bigeminyEpisodes = 0,
            trigeminyEpisodes = 0,
            pacTotal = 4,
            pacBurdenPercent = 0.02f,
            atrialRuns = 0,
            svtEpisodes = 0,
            svtFastestBpm = 0,
            svtLongestSec = 0f,
            afibEpisodes = 0,
            pauseCount = 1,
            longestPauseMs = 2650f,
            bradycardiaEpisodes = 0,
            stElevationEpisodes = 0,
            stDepressionEpisodes = 0,
            extrapolationPer24h = 24,
            waveAnalysis = null,
            hrvResult = HrvResult(58f, 72f, 1030f, 58f, 22f, 4.06f, 14f, emptyList()),
            hourlyStats = emptyList(),
            hrHistory = emptyList(),
            keySnapshots = emptyList(),
            clinicalFindings = emptyList()
        )

        val emptySleep = SleepSummaryAnalyzer.build(report, SleepSummaryAnalyzer.PositionAccumulator())
        assertFalse(emptySleep.hasPositionData)
        assertTrue(emptySleep.isLikelyOvernight)
        assertEquals(46, emptySleep.lowestHrBpm)
        assertEquals(1, emptySleep.pauseCount)

        val acc = SleepSummaryAnalyzer.PositionAccumulator()
        acc.add(
            listOf(
                AccSample(0L, 0, 0, 1000),
                AccSample(1L, 0, 0, 990),
                AccSample(2L, 0, 1000, 0),
                AccSample(3L, 2500, 0, 0) // movement -> excluded
            )
        )
        val withPos = SleepSummaryAnalyzer.build(report, acc)
        assertTrue(withPos.hasPositionData)
        assertEquals(BodyPosition.SUPINE, withPos.dominantPosition)
        assertEquals(3, withPos.positionSamplesAnalyzed)
        assertNotNull(withPos.positionBreakdown.firstOrNull())
        assertEquals(66.7f, withPos.positionBreakdown.first().percent, 0.5f)
    }
}
