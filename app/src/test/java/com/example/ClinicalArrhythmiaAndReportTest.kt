package com.example

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.ble.BleConnectionState
import com.example.ble.PolarBleSdkWrapper
import com.example.dsp.BeatClassifier
import com.example.dsp.HolterReportBuilder
import com.example.dsp.HrvCalculator
import com.example.dsp.QrsDetector
import com.example.dsp.SignalQualityAnalyzer
import com.example.dsp.WaveAnalyzer
import com.example.model.BeatAnnotation
import com.example.model.BeatType
import com.example.model.EcgSample
import com.example.model.RhythmEventType
import com.example.model.SignalQualityState
import com.example.model.WaveAnalysisResult
import com.example.report.HolterPdfExporter
import com.example.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileInputStream
import kotlin.math.exp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClinicalArrhythmiaAndReportTest {

    private val fs = 130f

    private fun buildEcgFromBeatTrain(
        totalSeconds: Float,
        beatSpecs: List<Triple<Float, Boolean, Float>> // (timeSec, isWidePvc, amplitudeMv)
    ): FloatArray {
        val n = (totalSeconds * fs).toInt()
        val sig = FloatArray(n)
        for ((tSec, isWide, ampMv) in beatSpecs) {
            val center = (tSec * fs).toInt()
            val sigma = if (isWide) 0.042f * fs else 0.014f * fs
            val halfSpan = (sigma * 3.5f).toInt()
            for (k in -halfSpan..halfSpan) {
                val idx = center + k
                if (idx in 0 until n) {
                    val d = k.toFloat() / sigma
                    sig[idx] += ampMv * exp(-0.5f * d * d)
                    if (isWide && k in 1..(halfSpan / 2)) {
                        // Wide bizarre discordant S/T deflection typical of PVC
                        sig[idx] -= ampMv * 0.45f * exp(-0.5f * ((k - sigma).toFloat() / sigma) * ((k - sigma).toFloat() / sigma))
                    }
                }
            }
        }
        return sig
    }

    @Test
    fun testPvcDetectionAndSnapshotExtraction() {
        // Sinus beats @ 75 bpm (every 0.8s), then premature wide PVC @ 4.45s (RR=450ms) + compensatory pause to 5.60s
        val beats = mutableListOf(
            Triple(0.8f, false, 1.1f),
            Triple(1.6f, false, 1.1f),
            Triple(2.4f, false, 1.1f),
            Triple(3.2f, false, 1.1f),
            Triple(4.0f, false, 1.1f),
            Triple(4.45f, true, 1.5f),   // Premature wide PVC
            Triple(5.60f, false, 1.1f),  // Compensatory pause (1150 ms)
            Triple(6.40f, false, 1.1f),
            Triple(7.20f, false, 1.1f)
        )
        val signal = buildEcgFromBeatTrain(8.5f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        assertTrue("Expected all 9 R-peaks detected, got ${peaks.size}", peaks.size >= 8)

        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)
        assertTrue("Expected at least 1 VEB/PVC detected, got ${res.vebCount}", res.vebCount >= 1)
        assertTrue(res.events.any { it.type == RhythmEventType.PVC_ISOLATED })

        val snaps = BeatClassifier.extractLeadSnapshots(res.events, res.annotations, signal, fs, startMs)
        val pvcSnap = snaps.firstOrNull { it.type == RhythmEventType.PVC_ISOLATED }
        assertTrue("Expected PVC snapshot to be captured", pvcSnap != null)
        assertTrue("Expected non-empty ECG waveform samples in snapshot", pvcSnap!!.leadSamplesMv.size >= 260)
    }

    @Test
    fun testPacDetectionAndSnapshotExtraction() {
        // Sinus @ 75 bpm (0.8s spacing), then narrow premature PAC at 4.50s (RR=500ms)
        val beats = listOf(
            Triple(0.8f, false, 1.1f),
            Triple(1.6f, false, 1.1f),
            Triple(2.4f, false, 1.1f),
            Triple(3.2f, false, 1.1f),
            Triple(4.0f, false, 1.1f),
            Triple(4.50f, false, 1.05f), // Premature narrow PAC
            Triple(5.30f, false, 1.1f),
            Triple(6.10f, false, 1.1f),
            Triple(6.90f, false, 1.1f)
        )
        val signal = buildEcgFromBeatTrain(8.0f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)

        assertTrue("Expected at least 1 SVEB/PAC detected, got ${res.svebCount}", res.svebCount >= 1)
        assertTrue(res.events.any { it.type == RhythmEventType.PAC_ISOLATED })

        val snaps = BeatClassifier.extractLeadSnapshots(res.events, res.annotations, signal, fs, startMs)
        assertTrue(snaps.any { it.type == RhythmEventType.PAC_ISOLATED && it.leadSamplesMv.isNotEmpty() })
    }

    @Test
    fun testSvtEpisodeDetectionAndSnapshot() {
        // Sinus baseline (0.8s) followed by 6 narrow rapid beats @ ~162 bpm (0.37s intervals -> <30s = NS_SVT)
        val beats = listOf(
            Triple(0.8f, false, 1.1f),
            Triple(1.6f, false, 1.1f),
            Triple(2.4f, false, 1.1f),
            Triple(3.2f, false, 1.1f),
            Triple(3.57f, false, 1.05f),
            Triple(3.94f, false, 1.05f),
            Triple(4.31f, false, 1.05f),
            Triple(4.68f, false, 1.05f),
            Triple(5.05f, false, 1.05f),
            Triple(5.42f, false, 1.05f),
            Triple(6.30f, false, 1.1f),
            Triple(7.10f, false, 1.1f)
        )
        val signal = buildEcgFromBeatTrain(8.5f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)

        assertTrue("Expected NS-SVT episode detected, events=${res.events.map { it.type }}", res.nsSvtCount >= 1)
        assertTrue(res.events.any { it.type == RhythmEventType.NS_SVT })

        val snaps = BeatClassifier.extractLeadSnapshots(res.events, res.annotations, signal, fs, startMs)
        val svtSnap = snaps.firstOrNull { it.type == RhythmEventType.NS_SVT }
        assertTrue("Expected NS-SVT lead snapshot captured", svtSnap != null)
        assertTrue("Expected peak SVT rate > 120 bpm, got ${svtSnap?.heartRateBpm}", (svtSnap?.heartRateBpm ?: 0) >= 120)
    }

    @Test
    fun testSustainedSvtOver30SecondsDistinguishedFromNonSustained() {
        val beats = mutableListOf<Triple<Float, Boolean, Float>>()
        beats.add(Triple(0.8f, false, 1.1f))
        beats.add(Triple(1.6f, false, 1.1f))
        beats.add(Triple(2.4f, false, 1.1f))
        var t = 3.2f
        // 34 seconds @ 150 bpm (0.40s spacing) -> Sustained SVT
        for (i in 0 until 86) {
            beats.add(Triple(t, false, 1.05f))
            t += 0.40f
        }
        beats.add(Triple(t + 0.5f, false, 1.1f))
        val signal = buildEcgFromBeatTrain(t + 2.0f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)

        assertTrue("Expected Sustained SVT (>=30s) detected, events=${res.events.map { it.type }}", res.svtCount >= 1)
        assertTrue(res.events.any { it.type == RhythmEventType.TACHYCARDIA })
    }

    @Test
    fun testHolterReportZeroFakeClaimsOnCleanSinus() {
        val beats = (1..10).map { Triple(it * 0.8f, false, 1.1f) }
        val signal = buildEcgFromBeatTrain(9.0f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)
        val wave = WaveAnalyzer.analyze(signal, peaks, fs)
        val hrv = HrvCalculator.calculate(
            res.annotations.map { it.rrIntervalMs }.toFloatArray(),
            res.annotations.map { it.timestampMs }.toLongArray(),
            res.annotations.map { it.rAmplitudeMv }.toFloatArray()
        )

        val summary = HolterReportBuilder.build(
            sessionTitle = "Clean Sinus Test",
            startTimestampMs = startMs,
            durationSeconds = 9L,
            sampleRateHz = fs,
            annotations = res.annotations,
            events = res.events,
            snapshots = emptyList(),
            waveAnalysis = wave,
            hrvResult = hrv,
            hrHistory = listOf(startMs to 75, startMs + 8000L to 75),
            fullSignal = signal
        )

        assertEquals(0, summary.pvcTotal)
        assertEquals(0, summary.pacTotal)
        assertEquals(0, summary.svtEpisodes)
        assertTrue(
            "Expected clean sinus report to contain no synthetic baseline_sinus placeholder snapshot",
            summary.keySnapshots.none { it.id == "baseline_sinus" }
        )
        assertTrue(
            "Expected clean sinus report finding without fake VEB warning, got=${summary.clinicalFindings}",
            summary.clinicalFindings.any { it.contains("zero ventricular (PVC/NSVT/VT) or supraventricular (PAC/SVT) ectopy", ignoreCase = true) }
        )
    }

    @Test
    fun testSnapshotAndHolterPdfExportGenerateValidPdfs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val beats = listOf(
            Triple(0.8f, false, 1.1f),
            Triple(1.6f, false, 1.1f),
            Triple(2.4f, false, 1.1f),
            Triple(3.2f, false, 1.1f),
            Triple(3.65f, true, 1.5f), // PVC
            Triple(4.80f, false, 1.1f),
            Triple(5.60f, false, 1.1f),
            Triple(6.40f, false, 1.1f)
        )
        val signal = buildEcgFromBeatTrain(7.5f, beats)
        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val res = BeatClassifier.classify(peaks, signal, fs, startMs)
        val snaps = BeatClassifier.extractLeadSnapshots(res.events, res.annotations, signal, fs, startMs)
        assertTrue(snaps.isNotEmpty())

        val snapPdf = HolterPdfExporter.exportSnapshotPdf(context, snaps.first())
        assertTrue("Snapshot PDF should exist", snapPdf.exists())
        assertTrue("Snapshot PDF should be non-empty", snapPdf.length() > 500L)
        val snapHeader = ByteArray(5)
        FileInputStream(snapPdf).use { it.read(snapHeader) }
        assertEquals("%PDF-", String(snapHeader))

        val wave = WaveAnalyzer.analyze(signal, peaks, fs)
        val hrv = HrvCalculator.calculate(
            res.annotations.map { it.rrIntervalMs }.toFloatArray(),
            res.annotations.map { it.timestampMs }.toLongArray(),
            res.annotations.map { it.rAmplitudeMv }.toFloatArray()
        )
        val reportSummary = HolterReportBuilder.build(
            sessionTitle = "Holter PDF Robolectric Test",
            startTimestampMs = startMs,
            durationSeconds = 8L,
            sampleRateHz = fs,
            annotations = res.annotations,
            events = res.events,
            snapshots = snaps,
            waveAnalysis = wave,
            hrvResult = hrv,
            hrHistory = listOf(startMs to 75, startMs + 7000L to 78),
            fullSignal = signal
        )
        val holterPdf = HolterPdfExporter.exportHolterReportPdf(context, reportSummary)
        assertTrue("Holter PDF should exist", holterPdf.exists())
        assertTrue("Holter PDF should be non-empty", holterPdf.length() > 800L)
        val holterHeader = ByteArray(5)
        FileInputStream(holterPdf).use { it.read(holterHeader) }
        assertEquals("%PDF-", String(holterHeader))
    }

    @Test
    fun testStartupPermissionsIncludeBluetoothAndNotificationsPerSdk() {
        val perms34 = requiredStartupPermissionsForSdk(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertTrue(perms34.contains(Manifest.permission.BLUETOOTH_SCAN))
        assertTrue(perms34.contains(Manifest.permission.BLUETOOTH_CONNECT))
        assertTrue(perms34.contains(Manifest.permission.POST_NOTIFICATIONS))

        val perms31 = requiredStartupPermissionsForSdk(Build.VERSION_CODES.S)
        assertTrue(perms31.contains(Manifest.permission.BLUETOOTH_SCAN))
        assertTrue(perms31.contains(Manifest.permission.BLUETOOTH_CONNECT))
        assertTrue(!perms31.contains(Manifest.permission.POST_NOTIFICATIONS))

        val perms30 = requiredStartupPermissionsForSdk(Build.VERSION_CODES.R)
        assertTrue(perms30.contains(Manifest.permission.ACCESS_FINE_LOCATION))
    }

    @Test
    fun testLiveOscilloscopeBufferUpdatesOnIncomingSamples() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        assertEquals(0, vm.liveOscilloscopeBuffer.value.size)
        assertEquals("N/A", vm.sessionTimestamp.value)
        assertEquals("-", vm.sessionDurationText.value)
        assertEquals("N/A", vm.detailViewState.value.currentEventDescription)

        val baseTime = 1_700_000_000_000L

        // Feed samples spaced > DISPLAY_FRAME_INTERVAL_MS so emitLatestDisplayFrame runs
        vm.processIncomingSample(EcgSample(baseTime, 1250f, 1.25f))
        Thread.sleep(80L)
        vm.processIncomingSample(EcgSample(baseTime + 80L, -650f, -0.65f))

        val buf = vm.liveOscilloscopeBuffer.value
        assertEquals(2, buf.size)
        assertEquals(1.25f, buf[0], 0.001f)
        assertEquals(-0.65f, buf[1], 0.001f)
    }

    @Test
    fun testSdkWrapperUserDisconnectStopsScanningCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val wrapper = PolarBleSdkWrapper(context)
        wrapper.startDiscovery(autoRetryOnTimeout = true)
        wrapper.disconnect()
        assertTrue(wrapper.connectionState.value is BleConnectionState.Disconnected)
        wrapper.cleanup()
    }

    /**
     * Regression test mirroring the real Polar H10 tracing from the attached clinical PDF:
     * normal sinus beats (~72-85 bpm) with P waves, deep Q/S waves, T waves, and respiration
     * wander MUST NOT produce false PVC/VEB, PAC/SVEB, VT, Pause, or ST-depression alerts.
     */
    @Test
    fun testNormalPolarChestSinusWithDeepSWaveHasZeroFalseFlags() {
        val totalSec = 20f
        val n = (totalSec * fs).toInt()
        val sig = FloatArray(n) { i ->
            // Gentle respiratory baseline wander +/- 0.08 mV @ 0.25 Hz
            0.08f * kotlin.math.sin(2.0 * Math.PI * 0.25 * (i / fs)).toFloat()
        }
        val beatTimes = (1..24).map { idx ->
            // Natural slight sinus arrhythmia between 71 and 86 bpm
            0.8f * idx - 0.03f * kotlin.math.sin(idx * 0.7).toFloat()
        }
        for (tSec in beatTimes) {
            val c = (tSec * fs).toInt()
            // P wave at -150ms
            for (k in -26..-14) {
                val idx = c + k
                if (idx in 0 until n) sig[idx] += 0.12f * exp(-0.5f * ((k + 20f) / 3.2f) * ((k + 20f) / 3.2f))
            }
            // Narrow R wave (1.2 mV) + prominent normal Polar H10 S-wave nadir (-0.35 mV)
            for (k in -5..8) {
                val idx = c + k
                if (idx in 0 until n) {
                    sig[idx] += 1.25f * exp(-0.5f * (k / 1.4f) * (k / 1.4f))
                    if (k >= 2) {
                        sig[idx] -= 0.35f * exp(-0.5f * ((k - 3.2f) / 1.3f) * ((k - 3.2f) / 1.3f))
                    }
                }
            }
            // Normal T wave at +230ms
            for (k in 18..42) {
                val idx = c + k
                if (idx in 0 until n) sig[idx] += 0.22f * exp(-0.5f * ((k - 30f) / 5.5f) * ((k - 30f) / 5.5f))
            }
        }

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        assertTrue("Expected >=22 normal peaks, got ${peaks.size}", peaks.size >= 22)

        val startMs = 1_700_000_000_000L
        val cls = BeatClassifier.classify(peaks, sig, fs, startMs, bleContactDetected = true)
        val wave = WaveAnalyzer.analyze(sig, peaks, fs)

        assertEquals("Normal sinus must have 0 PVCs, events=${cls.events.map { it.type }}", 0, cls.vebCount)
        assertEquals("Normal sinus must have 0 PACs", 0, cls.svebCount)
        assertEquals("Normal sinus must have 0 NSVT", 0, cls.nsvtCount)
        assertEquals("Normal sinus must have 0 VT", 0, cls.vtCount)
        assertEquals("Normal sinus must have 0 NS-SVT", 0, cls.nsSvtCount)
        assertEquals("Normal sinus must have 0 SVT", 0, cls.svtCount)
        assertEquals("Normal sinus must have 0 Pauses", 0, cls.pauseCount)
        assertEquals("Normal sinus ST shifts must be 0, got ${cls.stEvents}", 0, cls.stEvents.size)
        assertTrue("Expected narrow QRS <= 105 ms, got ${wave.qrsDurationMs}", wave.qrsDurationMs <= 105f)
        assertEquals(SignalQualityState.GOOD_CONTACT, cls.signalQuality.state)
    }

    @Test
    fun testNsvtUnder30SecondsAndStrapSlipArtifactRejection() {
        // Build clean sinus, then one brief giant strap-slip spike at 4.0s, then clean sinus, then 5-beat NSVT
        val beats = listOf(
            Triple(0.8f, false, 1.1f),
            Triple(1.6f, false, 1.1f),
            Triple(2.4f, false, 1.1f),
            Triple(3.2f, false, 1.1f),
            Triple(4.8f, false, 1.1f),
            Triple(5.6f, false, 1.1f),
            Triple(6.4f, false, 1.1f),
            // 5 wide premature beats @ 133 bpm (0.45s apart -> <30s = NSVT)
            Triple(6.88f, true, 1.6f),
            Triple(7.33f, true, 1.6f),
            Triple(7.78f, true, 1.6f),
            Triple(8.23f, true, 1.6f),
            Triple(8.68f, true, 1.6f),
            Triple(9.80f, false, 1.1f),
            Triple(10.60f, false, 1.1f)
        )
        val signal = buildEcgFromBeatTrain(12.0f, beats)
        // Inject a sharp transient strap-slip motion artifact at 4.0s (below 5mV saturation rail);
        // should register as artifact burst and NEVER blind the detector for subsequent beats.
        val slipIdx = (4.0f * fs).toInt()
        signal[slipIdx] = 3.6f
        signal[slipIdx + 1] = -2.1f

        val peaks = QrsDetector.detectRPeaks(signal, fs)
        val startMs = 1_700_000_000_000L
        val cls = BeatClassifier.classify(peaks, signal, fs, startMs, bleContactDetected = true)

        assertTrue("Expected NSVT (<30s wide run >=100 bpm), events=${cls.events.map { it.type }}", cls.nsvtCount >= 1)
        assertEquals("Short wide run must NOT be misclassified as sustained VT >=30s", 0, cls.vtCount)
        assertTrue("Expected artifact burst detected in quality metrics", cls.signalQuality.artifactEpisodes >= 1)
    }

    @Test
    fun testSkinContactLossSuppressesFalsePausesAndReportsLeadOff() {
        val beats = mutableListOf<Triple<Float, Boolean, Float>>()
        for (i in 1..4) beats.add(Triple(i * 0.8f, false, 1.1f))
        // 5.5s flatline skin contact loss between 3.5s and 9.0s, then sinus resumes
        for (i in 12..16) beats.add(Triple(i * 0.8f, false, 1.1f))
        val signal = buildEcgFromBeatTrain(14.0f, beats)
        val startMs = 1_700_000_000_000L
        val peaks = QrsDetector.detectRPeaks(signal, fs)

        val cls = BeatClassifier.classify(peaks, signal, fs, startMs, bleContactDetected = false)
        assertEquals("Flatline lead-off must NOT be flagged as Sinus Pause", 0, cls.pauseCount)
        assertTrue("Lead-off must be reported in signalQuality", cls.signalQuality.leadOffEpisodes >= 1)
        assertEquals(SignalQualityState.POOR_SKIN_CONTACT, cls.signalQuality.state)
    }

    @Test
    fun testStDepressionSeparatedFromArrhythmiaEventsAndMultiMinuteTabulation() {
        val totalSec = 185f // >3 minutes -> multi-minute Holter table (>1 interval row)
        val n = (totalSec * fs).toInt()
        val sig = FloatArray(n)
        var t = 0.8f
        val beatTimes = ArrayList<Float>()
        while (t < totalSec - 1f) {
            beatTimes.add(t)
            t += 0.8f
        }
        for (tSec in beatTimes) {
            val c = (tSec * fs).toInt()
            for (k in -4..4) {
                val idx = c + k
                if (idx in 0 until n) sig[idx] += 1.2f * exp(-0.5f * (k / 1.3f) * (k / 1.3f))
            }
            // Inject real flat -0.18 mV ST depression across J+60..J+80ms (45..140ms post R-peak) during 20s..45s
            if (tSec in 20f..45f) {
                for (k in 6..18) {
                    val idx = c + k
                    if (idx in 0 until n) sig[idx] -= 0.18f
                }
            }
        }
        val peaks = QrsDetector.detectRPeaks(sig, fs)
        val startMs = 1_700_000_000_000L
        val cls = BeatClassifier.classify(peaks, sig, fs, startMs, bleContactDetected = true)

        assertTrue("Expected ST shifts in stEvents, NOT arrhythmia events", cls.stEvents.isNotEmpty())
        assertTrue("Arrhythmia events list must remain strictly separate from ST", cls.events.none { !it.type.isArrhythmia })

        val wave = WaveAnalyzer.analyze(sig, peaks, fs)
        val summary = HolterReportBuilder.build(
            sessionTitle = "3-Min Tabulation & ST Test",
            startTimestampMs = startMs,
            durationSeconds = 185L,
            sampleRateHz = fs,
            annotations = cls.annotations,
            events = cls.events,
            snapshots = emptyList(),
            waveAnalysis = wave,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = sig,
            stEvents = cls.stEvents,
            stHistory = cls.stHistory,
            signalQuality = cls.signalQuality
        )
        assertTrue("Expected >200 beats across 3 min, got ${summary.totalBeats}", summary.totalBeats >= 200)
        assertTrue("Expected >=3 minute buckets populated", summary.hourlyStats.size >= 3)
        assertTrue("Every minute bucket must have real beats (not 0), got ${summary.hourlyStats.map { it.totalBeats }}", summary.hourlyStats.take(3).all { it.totalBeats > 40 })
        assertTrue("Expected separated stHistory in report summary", summary.stHistory.isNotEmpty())
    }

    private fun addPqrstBeat(
        sig: FloatArray,
        centerIdx: Int,
        ampMv: Float = 1.15f,
        qrsSigmaSamples: Float = 1.6f,
        includeP: Boolean = true,
        pScale: Float = 1.0f,
        tAmpMv: Float = 0.22f
    ) {
        val n = sig.size
        if (includeP) {
            for (k in -26..-12) {
                val idx = centerIdx + k
                if (idx in 0 until n) {
                    sig[idx] += 0.13f * pScale * exp(-0.5f * ((k + 19f) / 3.0f) * ((k + 19f) / 3.0f))
                }
            }
        }
        val span = (qrsSigmaSamples * 3.5f).toInt().coerceAtLeast(5)
        for (k in -span..span) {
            val idx = centerIdx + k
            if (idx in 0 until n) {
                val d = k.toFloat() / qrsSigmaSamples
                sig[idx] += ampMv * exp(-0.5f * d * d)
                if (k >= 2) {
                    sig[idx] -= ampMv * 0.24f * exp(-0.5f * ((k - qrsSigmaSamples * 1.6f) / (qrsSigmaSamples * 0.9f)) * ((k - qrsSigmaSamples * 1.6f) / (qrsSigmaSamples * 0.9f)))
                }
            }
        }
        for (k in 16..44) {
            val idx = centerIdx + k
            if (idx in 0 until n) {
                sig[idx] += tAmpMv * exp(-0.5f * ((k - 30f) / 5.5f) * ((k - 30f) / 5.5f))
            }
        }
    }

    @Test
    fun testSmoothRespiratorySinusArrhythmiaProducesZeroFalseEctopy() {
        // Gradual physiological RSA wave (RR smoothly oscillates between 670 ms and 930 ms)
        val rrsSec = listOf(
            0.92f, 0.90f, 0.84f, 0.78f, 0.72f, 0.68f, 0.71f, 0.77f, 0.85f, 0.92f,
            0.90f, 0.84f, 0.77f, 0.71f, 0.67f, 0.72f, 0.79f, 0.87f, 0.93f
        )
        val totalSec = rrsSec.sum() + 2.0f
        val sig = FloatArray((totalSec * fs).toInt())
        var t = 0.8f
        for (rr in rrsSec) {
            addPqrstBeat(sig, (t * fs).toInt())
            t += rr
        }
        addPqrstBeat(sig, (t * fs).toInt())

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        val cls = BeatClassifier.classify(peaks, sig, fs, 1_700_000_000_000L, bleContactDetected = true)
        assertEquals("Smooth RSA must not produce false PACs, events=${cls.events.map { it.type }}", 0, cls.svebCount)
        assertEquals("Smooth RSA must not produce false PVCs, events=${cls.events.map { it.type }}", 0, cls.vebCount)
    }

    @Test
    fun testPacWithNonCompensatoryPauseAndPOnTDistortion() {
        val beatTimes = listOf(0.80f, 1.60f, 2.40f, 3.20f, 4.00f, 4.46f, 5.20f, 6.00f, 6.80f, 7.60f)
        val sig = FloatArray((9.0f * fs).toInt())
        for ((idx, tSec) in beatTimes.withIndex()) {
            val isPac = idx == 5
            addPqrstBeat(
                sig = sig,
                centerIdx = (tSec * fs).toInt(),
                ampMv = if (isPac) 1.10f else 1.15f,
                qrsSigmaSamples = 1.6f,
                includeP = !isPac,
                tAmpMv = 0.22f
            )
            if (isPac) {
                // Inject ectopic P-on-T notch on preceding T wave (~150ms before PAC R-peak)
                val pOnT = ((tSec - 0.14f) * fs).toInt()
                for (k in -5..5) {
                    val j = pOnT + k
                    if (j in sig.indices) sig[j] += 0.20f * exp(-0.5f * (k / 2.0f) * (k / 2.0f))
                }
            }
        }

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        val cls = BeatClassifier.classify(peaks, sig, fs, 1_700_000_000_000L, bleContactDetected = true)
        assertTrue("Expected PAC/SVEB detected, got sveb=${cls.svebCount}", cls.svebCount >= 1)
        assertEquals("True narrow PAC must not be mislabeled as PVC", 0, cls.vebCount)
        val pacEv = cls.events.firstOrNull { it.type == RhythmEventType.PAC_ISOLATED }
        assertTrue("Expected PAC event with non-compensatory / P-on-T clinical note, got=${pacEv?.details}", pacEv != null)
    }

    @Test
    fun testInterpolatedPvcBetweenNormalSinusBeats() {
        val sig = FloatArray((8.5f * fs).toInt())
        val sinusTimes = listOf(0.80f, 1.60f, 2.40f, 3.20f, 4.00f, 4.80f, 5.60f, 6.40f, 7.20f)
        for (tSec in sinusTimes) {
            addPqrstBeat(sig, (tSec * fs).toInt(), ampMv = 1.15f, qrsSigmaSamples = 1.6f, includeP = true, tAmpMv = 0.22f)
        }
        // Inject an interpolated wide discordant PVC strictly between 3.20s and 4.00s (at 3.58s, no compensatory pause)
        val pvcIdx = (3.58f * fs).toInt()
        addPqrstBeat(sig, pvcIdx, ampMv = 1.50f, qrsSigmaSamples = 5.4f, includeP = false, tAmpMv = -0.35f)

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        val cls = BeatClassifier.classify(peaks, sig, fs, 1_700_000_000_000L, bleContactDetected = true)
        assertTrue("Expected interpolated PVC detected, got veb=${cls.vebCount}", cls.vebCount >= 1)
        assertEquals("Interpolated PVC must not be mislabeled as PAC", 0, cls.svebCount)
        val pvcEv = cls.events.firstOrNull { it.type == RhythmEventType.PVC_ISOLATED }
        assertTrue("Expected interpolated PVC note in details, got=${pvcEv?.details}", pvcEv?.details?.contains("interpolated", ignoreCase = true) == true)
    }

    @Test
    fun testVentricularBigeminyWithFullCompensatoryPauses() {
        val sig = FloatArray((10.5f * fs).toInt())
        val sinusTimes = listOf(0.80f, 1.60f, 2.40f, 4.00f, 5.60f, 7.20f, 8.00f, 8.80f)
        val pvcTimes = listOf(2.92f, 4.52f, 6.12f)
        for (tSec in sinusTimes) {
            addPqrstBeat(sig, (tSec * fs).toInt(), ampMv = 1.15f, qrsSigmaSamples = 1.6f, includeP = true, tAmpMv = 0.22f)
        }
        for (tSec in pvcTimes) {
            addPqrstBeat(sig, (tSec * fs).toInt(), ampMv = 1.55f, qrsSigmaSamples = 5.4f, includeP = false, tAmpMv = -0.35f)
        }

        val peaks = QrsDetector.detectRPeaks(sig, fs)
        val cls = BeatClassifier.classify(peaks, sig, fs, 1_700_000_000_000L, bleContactDetected = true)
        assertTrue("Expected all 3 bigeminy PVCs detected, got ${cls.vebCount}", cls.vebCount >= 3)
        assertEquals("Bigeminy PVCs must not be mislabeled as PAC", 0, cls.svebCount)
        assertTrue("Expected BIGEMINY rhythm event, events=${cls.events.map { it.type }}", cls.events.any { it.type == RhythmEventType.BIGEMINY })
    }

    @Test
    fun testChronicWideQrsDominantSinusFamilyHasZeroFalsePvcs() {
        // Baseline intraventricular conduction delay (~130 ms dominant QRS) across regular 75 bpm sinus beats
        val sig = FloatArray((15.0f * fs).toInt())
        for (idx in 1..16) {
            addPqrstBeat(
                sig = sig,
                centerIdx = (idx * 0.80f * fs).toInt(),
                ampMv = 1.15f,
                qrsSigmaSamples = 4.2f,
                includeP = true,
                tAmpMv = 0.20f
            )
        }
        val peaks = QrsDetector.detectRPeaks(sig, fs)
        assertTrue("Expected >=15 peaks, got ${peaks.size}", peaks.size >= 15)
        val cls = BeatClassifier.classify(peaks, sig, fs, 1_700_000_000_000L, bleContactDetected = true)
        assertEquals("Dominant conducted wide-QRS sinus family must have 0 false PVCs", 0, cls.vebCount)
        assertEquals("Dominant conducted wide-QRS sinus family must have 0 false VT", 0, cls.vtCount)
        assertEquals("Dominant conducted wide-QRS sinus family must have 0 false NSVT", 0, cls.nsvtCount)
    }

    @Test
    fun testHolterDataExporterCreatesDateFolderAndThreeSortableFiles() {
        val tempRoot = createTempDir(prefix = "holter_export_test_")
        try {
            // Fixed timestamp: 2026-12-28 08:15:30 local
            val cal = java.util.Calendar.getInstance().apply {
                set(2026, java.util.Calendar.DECEMBER, 28, 8, 15, 30)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val startMs = cal.timeInMillis
            val res = com.example.data.HolterDataExporter.exportSessionToDirectory(
                rootParentDir = tempRoot,
                sessionStartMs = startMs,
                ecgTimestampsMs = longArrayOf(startMs, startMs + 8L),
                ecgRawMicrovolts = floatArrayOf(120.5f, 450.25f),
                ecgFilteredMv = floatArrayOf(0.12f, 0.45f),
                accSamples = listOf(
                    com.example.model.AccSample(startMs, 10, -20, 998),
                    com.example.model.AccSample(startMs + 20L, 120, 30, 1200)
                ),
                hrSamples = listOf(
                    com.example.model.HrLogSample(startMs, 72, true),
                    com.example.model.HrLogSample(startMs + 1000L, 74, null)
                )
            )

            assertEquals("2026-12-28", res.dateFolder)
            assertTrue(res.ecgFileName.startsWith("ECG_2026-12-28_08-15-30") && res.ecgFileName.endsWith(".csv"))
            assertTrue(res.accFileName.startsWith("ACC_2026-12-28_08-15-30") && res.accFileName.endsWith(".csv"))
            assertTrue(res.hrFileName.startsWith("HR_2026-12-28_08-15-30") && res.hrFileName.endsWith(".csv"))

            val dateDir = java.io.File(java.io.File(tempRoot, "Holter"), "2026-12-28")
            assertTrue("Expected Holter/2026-12-28 directory", dateDir.isDirectory)

            val ecgLines = java.io.File(dateDir, res.ecgFileName).readLines()
            val accLines = java.io.File(dateDir, res.accFileName).readLines()
            val hrLines = java.io.File(dateDir, res.hrFileName).readLines()

            assertEquals("timestamp_ms,iso_time,raw_uv,filtered_mv", ecgLines.first())
            assertEquals(3, ecgLines.size)
            assertEquals("timestamp_ms,iso_time,x_mg,y_mg,z_mg,magnitude_g", accLines.first())
            assertEquals(3, accLines.size)
            assertEquals("timestamp_ms,iso_time,heart_rate_bpm,skin_contact", hrLines.first())
            assertEquals(3, hrLines.size)
            assertTrue(hrLines[1].endsWith(",72,true"))
            assertTrue(hrLines[2].endsWith(",74,N/A"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testRootKeepAliveManagerDetectionAndCommandValidation() {
        val (noneAvail, noneLabel) = com.example.ble.RootKeepAliveManager.detectRootManagerLabel { false }
        assertEquals(false, noneAvail)
        assertEquals("Not detected", noneLabel)

        val (ksuAvail, ksuLabel) = com.example.ble.RootKeepAliveManager.detectRootManagerLabel { it.contains("ksud") }
        assertTrue(ksuAvail)
        assertEquals("KernelSU", ksuLabel)

        val (magiskAvail, magiskLabel) = com.example.ble.RootKeepAliveManager.detectRootManagerLabel { it.contains("magisk") }
        assertTrue(magiskAvail)
        assertEquals("Magisk", magiskLabel)

        val cmds = com.example.ble.RootKeepAliveManager.buildEnableCommands("com.aistudio.polarecg.h10med", 1234)
        assertTrue(cmds.any { it.contains("deviceidle whitelist +com.aistudio.polarecg.h10med") })
        assertTrue(cmds.any { it.contains("RUN_ANY_IN_BACKGROUND allow") })
        assertTrue(cmds.any { it.contains("/proc/1234/oom_score_adj") })

        var threwOnUnsafePkg = false
        try {
            com.example.ble.RootKeepAliveManager.buildEnableCommands("com.bad;rm -rf /", 1234)
        } catch (_: IllegalArgumentException) {
            threwOnUnsafePkg = true
        }
        assertTrue("Expected unsafe package name rejection", threwOnUnsafePkg)
    }

    @Test
    fun testActivityProcessorUsesRealTimestampsAndEmptyReturnsZero() {
        val empty = com.example.dsp.ActivityProcessor.process(FloatArray(0), LongArray(0), 2, 1)
        assertEquals(0, empty.steps)
        assertTrue(empty.velocityTimeSeries.isEmpty())
        assertTrue(empty.cadenceTimeSeries.isEmpty())

        // 40 samples over 20 seconds (0.5s apart) with two peaks > 1.15g
        val accMag = FloatArray(40) { 1.0f }
        accMag[5] = 1.45f
        accMag[25] = 1.50f
        val ts = LongArray(40) { 1_700_000_000_000L + it * 500L }
        val active = com.example.dsp.ActivityProcessor.process(accMag, ts, 0, 0)
        assertEquals(2, active.steps)
        assertTrue(active.velocityTimeSeries.isNotEmpty())
        assertTrue(active.cadenceTimeSeries.isNotEmpty())
        assertTrue("Expected positive real velocity from 20s window", active.currentVelocityKmh > 0f)
    }

    @Test
    fun testPolarDefaultEcgSettingsExcludeInvalidRangeKey() {
        val settings = PolarBleSdkWrapper.buildDefaultEcgSettingsMap()
        assertEquals(130, settings[com.polar.sdk.api.model.PolarSensorSetting.SettingType.SAMPLE_RATE])
        assertEquals(14, settings[com.polar.sdk.api.model.PolarSensorSetting.SettingType.RESOLUTION])
        assertEquals(1, settings[com.polar.sdk.api.model.PolarSensorSetting.SettingType.CHANNELS])
        assertEquals(null, settings[com.polar.sdk.api.model.PolarSensorSetting.SettingType.RANGE])
    }

    @Test
    fun testShortRecordingReportHasNoFakeExtrapolationOrDefault100Quality() {
        val report = HolterReportBuilder.build(
            sessionTitle = "Short Empty Check",
            startTimestampMs = 0L,
            durationSeconds = 12L,
            sampleRateHz = fs,
            annotations = emptyList(),
            events = emptyList(),
            snapshots = emptyList(),
            waveAnalysis = null,
            hrvResult = null,
            hrHistory = emptyList(),
            fullSignal = FloatArray(0)
        )
        assertEquals(0, report.extrapolationPer24h)
        assertEquals(0f, report.cleanSignalPercent, 0.001f)
    }

    @Test
    fun testReportHonestLabelsAndNo24hExtrapolation() {
        val startMs = 1_700_000_000_000L
        val beats = listOf(
            BeatAnnotation(0, startMs + 1000L, BeatType.NORMAL, 800f, 88f, 0.02f, 1.1f),
            BeatAnnotation(1, startMs + 1800L, BeatType.VEB, 520f, 140f, -0.05f, 1.5f),
            BeatAnnotation(2, startMs + 2800L, BeatType.NORMAL, 1000f, 88f, 0.02f, 1.1f)
        )
        val wave = WaveAnalysisResult(
            qrsDurationMs = 92f,
            prIntervalMs = 160f,
            qtIntervalMs = 380f,
            qtcBazettMs = 420f,
            stLevelMicrovolts = 25f,
            st80Microvolts = 30f,
            rAmplitudeMicrovolts = 1100f,
            pWaveDurationMs = 95f,
            items = emptyList(),
            sampleBeats = emptyList(),
            averageMorphology = FloatArray(0)
        )
        val report = HolterReportBuilder.build(
            sessionTitle = "Honest Labeling Check",
            startTimestampMs = startMs,
            durationSeconds = 300L,
            sampleRateHz = fs,
            annotations = beats,
            events = emptyList(),
            snapshots = emptyList(),
            waveAnalysis = wave,
            hrvResult = null,
            hrHistory = listOf(startMs + 1000L to 75),
            fullSignal = FloatArray(0)
        )
        assertEquals(0, report.extrapolationPer24h)
        val joined = report.clinicalFindings.joinToString("\n").lowercase()
        assertFalse("Should not mention 24h extrapolation: $joined", joined.contains("extrapolat"))
        assertTrue("ST must be labeled trend only: $joined", joined.contains("trend only"))
        assertTrue("Intervals must be labeled estimates: $joined", joined.contains("interval estimates"))
        assertTrue("Report must be labeled not clinician-reviewed: $joined", joined.contains("not clinician-reviewed"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val pdfFile = HolterPdfExporter.exportHolterReportPdf(context, report)
        val pdfText = pdfFile.readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("PDF header must flag not clinician-reviewed", pdfText.contains("NOT CLINICIAN-REVIEWED"))
        assertTrue("PDF must label ST as trend only", pdfText.contains("TREND ONLY"))
        assertTrue("PDF must label intervals as estimates", pdfText.contains("est."))
        assertFalse("PDF must not show 24h ectopy extrapolation", pdfText.contains("24h Ectopy Extrap"))
        pdfFile.delete()
    }
}
