package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.BeatRecordEntity
import com.example.data.DetectionLogEntity
import com.example.data.FalsePositiveMarkEntity
import com.example.dsp.HolterReportBuilder
import com.example.model.ArrhythmiaSnapshot
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.FalsePositiveMatcher
import com.example.model.HourlyHolterStat
import com.example.model.RhythmEvent
import com.example.model.RhythmEventType
import com.example.ui.components.EcgDisplayMode
import com.example.ui.components.EcgTimeScale
import com.example.ui.components.EcgVoltageScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FalsePositiveAndPreferencesTest {

    @Test
    fun preferencesDefaultToLightClinicalThemeAndStandardMonitorTools() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        assertFalse(AppPreferences.isDarkMode(context))
        assertEquals(EcgDisplayMode.SINGLE_SWEEP, AppPreferences.getMonitorDisplayMode(context))
        assertEquals(EcgTimeScale.SPEED_25, AppPreferences.getMonitorTimeScale(context))
        assertEquals(EcgVoltageScale.GAIN_10, AppPreferences.getMonitorVoltageScale(context))
        assertFalse(AppPreferences.isMonitorCalipersEnabled(context))
    }

    @Test
    fun preferencesPersistDarkModeAndEveryMonitorToolsSetting() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        AppPreferences.setDarkMode(context, true)
        AppPreferences.setMonitorDisplayMode(context, EcgDisplayMode.MULTI_ROW_60S)
        AppPreferences.setMonitorTimeScale(context, EcgTimeScale.SPEED_50)
        AppPreferences.setMonitorVoltageScale(context, EcgVoltageScale.GAIN_20)
        AppPreferences.setMonitorCalipersEnabled(context, true)

        assertTrue(AppPreferences.isDarkMode(context))
        assertEquals(EcgDisplayMode.MULTI_ROW_60S, AppPreferences.getMonitorDisplayMode(context))
        assertEquals(EcgTimeScale.SPEED_50, AppPreferences.getMonitorTimeScale(context))
        assertEquals(EcgVoltageScale.GAIN_20, AppPreferences.getMonitorVoltageScale(context))
        assertTrue(AppPreferences.isMonitorCalipersEnabled(context))
    }

    private fun sampleSnapshot(
        id: String,
        type: RhythmEventType,
        timestampMs: Long
    ) = ArrhythmiaSnapshot(
        id = id,
        type = type,
        title = type.title,
        details = "test",
        eventTimestampMs = timestampMs,
        endTimestampMs = timestampMs,
        durationSeconds = 0f,
        windowStartMs = timestampMs - 3000L,
        sampleRateHz = 130f,
        leadSamplesMv = FloatArray(0),
        beatMarkersInSnippet = emptyList(),
        heartRateBpm = 80,
        qrsWidthMs = 120f,
        rrIntervalMs = 750f,
        couplingRatioPercent = 80,
        compensatoryPauseMs = 0f
    )

    @Test
    fun falsePositiveMarkMatchesSnapshotEventAndBeatButNotOtherTypes() {
        val snap = sampleSnapshot("ev_pvc_100", RhythmEventType.PVC_ISOLATED, 10_000L)
        val mark = FalsePositiveMatcher.fromSnapshot("s1", snap)
        val marks = listOf(mark)

        assertTrue(FalsePositiveMatcher.isDuplicate(marks, FalsePositiveMatcher.fromSnapshot("s1", snap)))
        assertTrue(FalsePositiveMatcher.matchesSnapshot(snap, marks))
        assertFalse(FalsePositiveMatcher.matchesSnapshot(sampleSnapshot("ev_pac_100", RhythmEventType.PAC_ISOLATED, 10_000L), marks))
        assertFalse(FalsePositiveMatcher.matchesSnapshot(sampleSnapshot("ev_pvc_999", RhythmEventType.PVC_ISOLATED, 60_000L), marks))

        val event = RhythmEvent(
            id = "e1",
            type = RhythmEventType.PVC_ISOLATED,
            startTimestampMs = 10_000L,
            endTimestampMs = 10_000L,
            durationSeconds = 0f,
            details = "",
            sampleStartIndex = 0,
            sampleEndIndex = 0
        )
        assertTrue(FalsePositiveMatcher.matchesEvent(event, marks))

        val vebBeat = BeatAnnotation(0, 10_000L, BeatType.VEB, 700f, 130f, 0f, 1.2f)
        val normalBeat = BeatAnnotation(0, 10_000L, BeatType.NORMAL, 700f, 90f, 0f, 1.1f)
        assertTrue(FalsePositiveMatcher.matchesBeat(vebBeat, marks))
        assertFalse(FalsePositiveMatcher.matchesBeat(normalBeat, marks))
        assertTrue(FalsePositiveMatcher.matchesBeatRecord("VEB", 10_000L, marks))
        assertFalse(FalsePositiveMatcher.matchesBeatRecord("SVEB", 10_000L, marks))
        assertTrue(FalsePositiveMatcher.matchesLog("PVC_ISOLATED", 10_000L, marks))
        assertFalse(FalsePositiveMatcher.matchesLog("PAC_ISOLATED", 10_000L, marks))
    }

    @Test
    fun aggregateAdjustmentsRemoveOnlyMarkedEctopiesAndEvents() {
        val snap = sampleSnapshot("ev_pvc_1", RhythmEventType.PVC_ISOLATED, 10_000L)
        val marks = listOf(FalsePositiveMatcher.fromSnapshot("s1", snap))
        val beats = listOf(
            BeatRecordEntity(1, "s1", 10_000L, "VEB", 700f, 130f, 0f, 1.2f),
            BeatRecordEntity(2, "s1", 20_000L, "VEB", 700f, 130f, 0f, 1.2f),
            BeatRecordEntity(3, "s1", 11_000L, "SVEB", 700f, 90f, 0f, 1.0f)
        )
        val logs = listOf(
            DetectionLogEntity(1, "s1", 10_000L, "PVC_ISOLATED", 80, 700f, 1.2f, "PVC"),
            DetectionLogEntity(2, "s1", 20_000L, "PVC_ISOLATED", 80, 700f, 1.2f, "PVC"),
            DetectionLogEntity(3, "s1", 12_000L, "PAUSE", 80, 1500f, 1.0f, "Pause")
        )
        val excluded = FalsePositiveMatcher.computeExcludedCounts(
            beats = beats.filter { FalsePositiveMatcher.matchesBeatRecord(it.beatType, it.timestampMs, marks) },
            logs = logs.filter { FalsePositiveMatcher.matchesLog(it.eventType, it.timestampMs, marks) },
            startMs = 0L,
            bucketMs = 60_000L
        )
        assertEquals(1, excluded.vebBeats)
        assertEquals(0, excluded.svebBeats)
        assertEquals(1, excluded.eventCounts["PVC_ISOLATED"])
        assertEquals(1, excluded.pvcHourly[0])

        val metrics = HolterReportBuilder.FullSessionReportMetrics(
            totalBeats = 100,
            pvcTotal = 2,
            pacTotal = 1,
            minHrBpm = 55,
            minHrTimeMs = 0L,
            meanHrBpm = 75,
            maxHrBpm = 110,
            maxHrTimeMs = 0L,
            pvcCouplets = 0,
            pvcTriplets = 0,
            nsvtEpisodes = 0,
            vtRuns = 0,
            bigeminyEpisodes = 0,
            trigeminyEpisodes = 0,
            atrialRuns = 0,
            nsSvtEpisodes = 0,
            svtEpisodes = 0,
            afibEpisodes = 0,
            pauseCount = 1,
            longestPauseMs = 1500f,
            bradycardiaEpisodes = 0
        )
        val adjusted = FalsePositiveMatcher.adjustFullSessionMetrics(metrics, excluded)
        assertEquals(1, adjusted.pvcTotal)
        assertEquals(1, adjusted.pacTotal)
        assertEquals(100, adjusted.totalBeats)

        val hourly = FalsePositiveMatcher.adjustHourlyStats(
            listOf(
                HourlyHolterStat("00:00-01:00", 0L, 60_000L, 100, 55, 75, 110, 2, 1, 0, 1)
            ),
            excluded,
            startMs = 0L,
            bucketMs = 60_000L
        )
        assertEquals(1, hourly[0].pvcCount)
        assertEquals(1, hourly[0].pauseCount)
    }
}
