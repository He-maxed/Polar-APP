package com.example

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.ble.BleConnectionState
import com.example.ble.RootKeepAliveManager
import com.example.ui.AppTab
import com.example.ui.MainViewModel
import kotlinx.coroutines.launch
import com.example.ui.components.AdvancedSettingsDialog
import com.example.ui.components.ClinicalBottomNavigation
import com.example.ui.components.ClinicalTopBar
import com.example.ui.components.PermissionsGuardDialog
import com.example.ui.components.PreRecordingCheckDialog
import com.example.ui.screens.ActivityView
import com.example.ui.screens.ArrhythmiaSnapshotsView
import com.example.ui.screens.DetailStripView
import com.example.ui.screens.HolterReportView
import com.example.ui.screens.HrvView
import com.example.ui.screens.OscilloscopeView
import com.example.ui.screens.PeriodicResearchView
import com.example.ui.screens.SavedSessionsView
import com.example.model.FalsePositiveMatcher
import com.example.ui.screens.WaveAnalysisView
import com.example.ui.theme.clinicalColors
import com.example.ui.theme.MedicalTeal
import com.example.ui.theme.MyApplicationTheme

private fun Context.isIgnoringBatteryOptimizations(): Boolean {
    return try {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (_: Exception) {
        false
    }
}

private fun Context.hasRequiredBluetoothPermissions(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}

private fun Context.hasNotificationPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

internal fun requiredStartupPermissionsForSdk(sdkInt: Int): List<String> {
    return when {
        sdkInt >= Build.VERSION_CODES.TIRAMISU -> listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
        sdkInt >= Build.VERSION_CODES.S -> listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        )
        else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

private fun Context.isBluetoothAdapterEnabled(): Boolean {
    return try {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bm?.adapter?.isEnabled == true
    } catch (_: Exception) {
        false
    }
}

private fun Context.requiredBluetoothPermissionArray(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        )
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

private fun Context.requestDisableBatteryOptimizations() {
    try {
        startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
        )
    } catch (_: Exception) {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
        }
    }
}

private fun Context.openAppDetailsSettings() {
    try {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    } catch (_: Exception) {
    }
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            var darkTheme by remember { mutableStateOf(AppPreferences.isDarkMode(context)) }
            MyApplicationTheme(darkTheme = darkTheme) {
                MainAppScreen(
                    viewModel = viewModel,
                    darkTheme = darkTheme,
                    onToggleDarkTheme = { enabled ->
                        darkTheme = enabled
                        AppPreferences.setDarkMode(context, enabled)
                    }
                )
            }
        }
    }
}

@Composable
fun MainAppScreen(
    viewModel: MainViewModel,
    darkTheme: Boolean = false,
    onToggleDarkTheme: (Boolean) -> Unit = {}
) {
    val connectionState by viewModel.connectionState.collectAsState()
    val batteryLevel by viewModel.batteryLevel.collectAsState()
    val heartRate by viewModel.currentHeartRate.collectAsState()
    val isRecording by viewModel.isRecording.collectAsState()
    val recordingDuration by viewModel.recordingDurationSeconds.collectAsState()
    val selectedTab by viewModel.selectedTab.collectAsState()

    val svebCount by viewModel.svebCount.collectAsState()
    val vebCount by viewModel.vebCount.collectAsState()
    val totalExtrasystoles by viewModel.totalExtrasystoles.collectAsState()
    val sessionTimestamp by viewModel.sessionTimestamp.collectAsState()
    val sessionDuration by viewModel.sessionDurationText.collectAsState()

    val detailViewState by viewModel.detailViewState.collectAsState()
    val correctedSignal by viewModel.fullSignalCorrected.collectAsState()
    val rawSignal by viewModel.fullSignalRaw.collectAsState()
    val beatAnnotations by viewModel.beatAnnotations.collectAsState()
    val windowSignal by viewModel.windowSignal.collectAsState()
    val windowAnnotations by viewModel.windowAnnotations.collectAsState()
    val windowTimestamps by viewModel.windowTimestamps.collectAsState()
    val windowGaps by viewModel.windowGaps.collectAsState()
    val hrHistory by viewModel.hrHistory.collectAsState()

    val liveBuffer by viewModel.liveOscilloscopeBuffer.collectAsState()
    val isLivePaused by viewModel.isLivePaused.collectAsState()
    val liveSnapshots by viewModel.liveSnapshots.collectAsState()
    val liveRhythmEvents by viewModel.liveRhythmEvents.collectAsState()

    val waveAnalysis by viewModel.waveAnalysis.collectAsState()
    val hrvResult by viewModel.hrvResult.collectAsState()
    val activityData by viewModel.activityData.collectAsState()
    val savedSessions by viewModel.savedSessions.collectAsState()
    val analysisSourceMode by viewModel.analysisSourceMode.collectAsState()
    val rhythmEvents by viewModel.rhythmEvents.collectAsState()
    val capturedArrhythmias by viewModel.capturedArrhythmias.collectAsState()
    val falsePositives by viewModel.falsePositives.collectAsState()
    val holterReport by viewModel.holterReport.collectAsState()
    val symptoms by viewModel.symptoms.collectAsState()
    val lastMarkedSymptom by viewModel.lastMarkedSymptom.collectAsState()
    val signalQuality by viewModel.signalQuality.collectAsState()
    val stHistory by viewModel.stHistory.collectAsState()
    val stEvents by viewModel.stEvents.collectAsState()
    val pdfExportStatus by viewModel.pdfExportStatus.collectAsState()
    val pendingSavePdfFile by viewModel.pendingSavePdfFile.collectAsState()
    val lastHolterExportFolder by viewModel.lastHolterExportFolder.collectAsState()
    val longTermTrends by viewModel.longTermTrends.collectAsState()
    val liveBreathingHrv by viewModel.liveBreathingHrv.collectAsState()
    val hrrState by viewModel.hrrState.collectAsState()
    val sleepSummary by viewModel.sleepSummary.collectAsState()
    val preRecordingCheck by viewModel.preRecordingCheck.collectAsState()

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var isIgnoringBatteryOptimizations by remember { mutableStateOf(context.isIgnoringBatteryOptimizations()) }
    var hasBluetoothPerms by remember { mutableStateOf(context.hasRequiredBluetoothPermissions()) }
    var hasNotificationPerm by remember { mutableStateOf(context.hasNotificationPermission()) }
    var rootKeepAliveState by remember { mutableStateOf(RootKeepAliveManager.getCurrentState(context)) }
    var showPermissionsGuardDialog by remember { mutableStateOf(false) }
    var showAdvancedSettingsDialog by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(pdfExportStatus) {
        val msg = pdfExportStatus
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearPdfExportStatus()
        }
    }

    val savePdfLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        if (uri != null) {
            viewModel.copyPendingPdfToUri(context, uri)
        }
    }

    val saveEdfLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            viewModel.exportPendingEdfToUri(context, uri)
        }
    }

    // Trigger SAF picker automatically when user explicitly chooses "Save PDF File"
    var pendingSaveTrigger by remember { mutableStateOf(false) }
    LaunchedEffect(pendingSavePdfFile, pendingSaveTrigger) {
        val file = pendingSavePdfFile
        if (pendingSaveTrigger && file != null) {
            pendingSaveTrigger = false
            savePdfLauncher.launch(file.name)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.onDisplayResumed()
                    isIgnoringBatteryOptimizations = context.isIgnoringBatteryOptimizations()
                    hasBluetoothPerms = context.hasRequiredBluetoothPermissions()
                    hasNotificationPerm = context.hasNotificationPermission()
                    rootKeepAliveState = RootKeepAliveManager.getCurrentState(context)
                }
                Lifecycle.Event.ON_PAUSE -> viewModel.onDisplayPaused()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (context.isBluetoothAdapterEnabled() && context.hasRequiredBluetoothPermissions()) {
            viewModel.startHolterService()
            viewModel.startScan()
        }
    }

    val postNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPerm = granted || context.hasNotificationPermission()
        if (granted) {
            viewModel.startHolterService()
            viewModel.refreshHolterNotification()
        }
    }

    val batteryPromptPrefs = remember {
        context.getSharedPreferences("polar_holter_prefs", Context.MODE_PRIVATE)
    }

    val startupPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasBluetoothPerms = context.hasRequiredBluetoothPermissions()
        hasNotificationPerm = context.hasNotificationPermission()
        isIgnoringBatteryOptimizations = context.isIgnoringBatteryOptimizations()

        if (hasBluetoothPerms) {
            viewModel.startHolterService()
            viewModel.refreshHolterNotification()
            if (connectionState is BleConnectionState.Disconnected && context.isBluetoothAdapterEnabled()) {
                viewModel.startScan()
            }
        }

        if (!hasBluetoothPerms || !hasNotificationPerm || !isIgnoringBatteryOptimizations) {
            batteryPromptPrefs.edit().putBoolean("battery_guard_prompted", true).apply()
            showPermissionsGuardDialog = true
        }
    }

    LaunchedEffect(Unit) {
        val missingRuntimePerms = requiredStartupPermissionsForSdk(Build.VERSION.SDK_INT).filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missingRuntimePerms.isNotEmpty()) {
            // Ask for all required Bluetooth & Notification permissions cleanly first without Activity steals
            startupPermissionLauncher.launch(missingRuntimePerms.toTypedArray())
        } else {
            viewModel.startHolterService()
            if (!isIgnoringBatteryOptimizations && !batteryPromptPrefs.getBoolean("battery_guard_prompted", false)) {
                batteryPromptPrefs.edit().putBoolean("battery_guard_prompted", true).apply()
                showPermissionsGuardDialog = true
            }
        }
    }

    // Version-accurate BLE Permission Launcher (never mixes POST_NOTIFICATIONS into BLE scan check!)
    var startScanAfterBleGrant by remember { mutableStateOf(true) }
    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasBluetoothPerms = context.hasRequiredBluetoothPermissions()
        if (hasBluetoothPerms) {
            viewModel.startHolterService()
            if (startScanAfterBleGrant) {
                if (context.isBluetoothAdapterEnabled()) {
                    viewModel.startScan()
                } else {
                    try {
                        enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    } catch (_: Exception) {
                        viewModel.startScan()
                    }
                }
            }
        }
    }

    val triggerBluetoothConnect: () -> Unit = {
        if (connectionState is BleConnectionState.Connected ||
            connectionState is BleConnectionState.Connecting ||
            connectionState is BleConnectionState.Scanning
        ) {
            viewModel.disconnect()
        } else if (!context.hasRequiredBluetoothPermissions()) {
            startScanAfterBleGrant = true
            blePermissionLauncher.launch(context.requiredBluetoothPermissionArray())
        } else if (!context.isBluetoothAdapterEnabled()) {
            try {
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
                viewModel.startHolterService()
                viewModel.startScan()
            }
        } else {
            viewModel.startHolterService()
            viewModel.startScan()
        }
    }

    val allSurvivalPermsOk = hasBluetoothPerms && hasNotificationPerm && isIgnoringBatteryOptimizations

    if (showPermissionsGuardDialog) {
        PermissionsGuardDialog(
            hasBluetoothPermission = hasBluetoothPerms,
            hasNotificationPermission = hasNotificationPerm,
            isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
            onRequestBluetooth = {
                startScanAfterBleGrant = false
                blePermissionLauncher.launch(context.requiredBluetoothPermissionArray())
            },
            onRequestNotification = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    postNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onRequestBatteryOptimization = {
                context.requestDisableBatteryOptimizations()
            },
            onOpenAppSettings = {
                context.openAppDetailsSettings()
            },
            onDismiss = { showPermissionsGuardDialog = false }
        )
    }

    if (showAdvancedSettingsDialog) {
        AdvancedSettingsDialog(
            darkTheme = darkTheme,
            onToggleDarkTheme = onToggleDarkTheme,
            rootKeepAliveState = rootKeepAliveState,
            allSurvivalPermissionsGranted = allSurvivalPermsOk,
            onOpenPermissionsGuard = { showPermissionsGuardDialog = true },
            onEnableRootKeepAlive = {
                rootKeepAliveState = rootKeepAliveState.copy(isBusy = true, statusMessage = "Requesting root permission...")
                coroutineScope.launch {
                    rootKeepAliveState = RootKeepAliveManager.enableRootKeepAlive(context)
                }
            },
            onDisableRootKeepAlive = {
                rootKeepAliveState = rootKeepAliveState.copy(isBusy = true, statusMessage = "Disabling root keep-alive...")
                coroutineScope.launch {
                    rootKeepAliveState = RootKeepAliveManager.disableRootKeepAlive(context)
                }
            },
            onOpenAppSettings = {
                context.openAppDetailsSettings()
            },
            onDismiss = { showAdvancedSettingsDialog = false }
        )
    }

    if (preRecordingCheck != null) {
        val checkResult = preRecordingCheck!!
        LaunchedEffect(Unit) {
            while (true) {
                kotlinx.coroutines.delay(1200L)
                viewModel.requestPreRecordingCheck()
            }
        }
        PreRecordingCheckDialog(
            result = checkResult,
            liveSamplesMv = liveBuffer,
            onStartRecording = { viewModel.confirmStartRecordingFromCheck() },
            onDismiss = { viewModel.dismissPreRecordingCheck() }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = clinicalColors().bg,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            ClinicalTopBar(
                connectionState = connectionState,
                recordingDurationSeconds = recordingDuration,
                isRecording = isRecording,
                onToggleConnection = triggerBluetoothConnect,
                onToggleRecording = {
                    if (isRecording) {
                        viewModel.toggleRecording()
                    } else {
                        viewModel.requestPreRecordingCheck()
                    }
                },
                allSurvivalPermissionsGranted = allSurvivalPermsOk,
                onOpenPermissionsGuard = { showPermissionsGuardDialog = true },
                onOpenAdvancedSettings = { showAdvancedSettingsDialog = true },
                signalQuality = signalQuality,
                modifier = Modifier.statusBarsPadding()
            )
        },
        bottomBar = {
            ClinicalBottomNavigation(
                selectedTab = selectedTab,
                onTabSelected = { viewModel.selectTab(it) }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                AppTab.LIVE_OSCILLOSCOPE -> {
                    OscilloscopeView(
                        liveBuffer = liveBuffer,
                        heartRateBpm = heartRate,
                        batteryPercent = batteryLevel,
                        isPaused = isLivePaused,
                        isRecording = isRecording,
                        recordingDurationSeconds = recordingDuration,
                        connectionState = connectionState,
                        hasBluetoothPermissions = hasBluetoothPerms,
                        onOpenPermissionsGuard = {
                            if (!hasBluetoothPerms) {
                                startScanAfterBleGrant = true
                                blePermissionLauncher.launch(context.requiredBluetoothPermissionArray())
                            } else {
                                showPermissionsGuardDialog = true
                            }
                        },
                        onToggleConnection = triggerBluetoothConnect,
                        onTogglePause = { viewModel.toggleLivePause() },
                        onBookmarkSnippet = { viewModel.bookmarkSymptomSnippet(it) },
                        rhythmEvents = liveRhythmEvents,
                        liveSnapshots = liveSnapshots.filterNot {
                            FalsePositiveMatcher.matchesSnapshot(it, falsePositives)
                        },
                        signalQuality = signalQuality,
                        onJumpToSnippet = { timestamp -> viewModel.jumpToSnippet(timestamp) },
                        onExportSnapshotPdf = { snap -> viewModel.exportSnapshotPdf(context, snap, openOrShare = true) },
                        onSaveSnapshotPdf = { snap ->
                            pendingSaveTrigger = true
                            viewModel.exportSnapshotPdf(context, snap, openOrShare = false)
                        },
                        onOpenSnapshotInStrip = { snap -> viewModel.jumpToSnapshot(snap) },
                        onRemoveFalsePositive = { snap -> viewModel.markSnapshotAsFalsePositive(snap) },
                        onOpenAllSnapshots = { viewModel.selectTab(AppTab.ARRHYTHMIA_SNAPSHOTS) },
                        symptoms = symptoms,
                        lastMarkedSymptom = lastMarkedSymptom,
                        onQuickMarkSymptom = { viewModel.bookmarkSymptomSnippet() },
                        onAddBackDatedSymptom = { tag, notes, severity, ts ->
                            viewModel.addBackDatedSymptom(tag, notes, severity, ts)
                        },
                        onUpdateSymptom = { entry, tag, notes, severity, ts ->
                            viewModel.updateSymptomEntry(entry, tag, notes, severity, ts)
                        },
                        onDeleteSymptom = { id -> viewModel.deleteSymptomEntry(id) },
                        onDismissLastMarkedSymptom = { viewModel.clearLastMarkedSymptom() },
                        onInspectSymptomInStrip = { entry -> viewModel.jumpToSymptom(entry) }
                    )
                }
                AppTab.PERIODIC -> {
                    PeriodicResearchView(
                        svebCount = svebCount,
                        vebCount = vebCount,
                        totalExtrasystoles = totalExtrasystoles,
                        sessionTimestamp = sessionTimestamp,
                        sessionDuration = sessionDuration,
                        rhythmEvents = rhythmEvents,
                        capturedSnapshotCount = capturedArrhythmias.size,
                        holterReport = holterReport,
                        analysisSourceMode = analysisSourceMode,
                        hrHistory = hrHistory,
                        stHistory = stHistory,
                        stEvents = stEvents,
                        signalQuality = signalQuality,
                        detailViewState = detailViewState,
                        onNavigateTab = { viewModel.selectTab(it) },
                        onSearchFromBeginning = { viewModel.analyzeFromBeginning() },
                        onJumpToSnippet = { timestamp -> viewModel.jumpToSnippet(timestamp) },
                        onSelectSourceMode = { mode -> viewModel.setAnalysisSourceMode(mode) },
                        onSelectHrZoom = { minutes -> viewModel.setHrZoom(minutes) },
                        onSeekTimestamp = { timestamp ->
                            viewModel.seekToTimestamp(timestamp)
                            viewModel.selectTab(AppTab.ECG_STRIP)
                        }
                    )
                }
                AppTab.ECG_STRIP -> {
                    val activeSignal = if (windowSignal.isNotEmpty() || windowGaps.isNotEmpty()) {
                        windowSignal
                    } else {
                        if (detailViewState.baselineCorrectionEnabled) correctedSignal else rawSignal
                    }
                    val activeTimestamps = if (windowSignal.isNotEmpty() || windowGaps.isNotEmpty()) windowTimestamps else LongArray(0)
                    val activeAnnotations = if (windowAnnotations.isNotEmpty() || windowGaps.isNotEmpty()) windowAnnotations else beatAnnotations
                    DetailStripView(
                        viewState = detailViewState,
                        signal = activeSignal,
                        sampleTimestamps = activeTimestamps,
                        gaps = windowGaps,
                        beatAnnotations = activeAnnotations,
                        hrHistory = hrHistory,
                        sessionTimestamp = sessionTimestamp,
                        sessionDuration = sessionDuration,
                        onLocateExtrasystoles = { viewModel.locateNextExtrasystole() },
                        onLocateMultiples = { viewModel.locateMultiples() },
                        onAdjustGain = { viewModel.adjustGain(it) },
                        onAdjustVerticalOffset = { viewModel.adjustVerticalOffset(it) },
                        onZoomTemporal = { viewModel.zoomTemporal(it) },
                        onStepCouplet = { viewModel.navigateCouplet(it) },
                        onSeekTimestamp = { viewModel.seekToTimestamp(it) },
                        onStepTime = { viewModel.stepTime(it) },
                        onSelectHrZoom = { viewModel.setHrZoom(it) },
                        onSetSixRowMode = { viewModel.setDetailSixRowMode(it) },
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) }
                    )
                }
                AppTab.HOLTER_REPORT -> {
                    HolterReportView(
                        report = holterReport,
                        onRebuildReport = { viewModel.rebuildHolterReportFromAvailableData() },
                        onExportFullHolterPdf = { viewModel.exportHolterReportPdf(context, openOrShare = true) },
                        onSaveFullHolterPdf = {
                            pendingSaveTrigger = true
                            viewModel.exportHolterReportPdf(context, openOrShare = false, prepareForSaveOnly = true)
                        },
                        onExportEdf = {
                            val suggested = viewModel.prepareEdfExport()
                            saveEdfLauncher.launch(suggested)
                        },
                        sleepSummary = sleepSummary,
                        onExportSnapshotPdf = { snap -> viewModel.exportSnapshotPdf(context, snap, openOrShare = true) },
                        onSaveSnapshotPdf = { snap ->
                            pendingSaveTrigger = true
                            viewModel.exportSnapshotPdf(context, snap, openOrShare = false)
                        },
                        onInspectFullStrip = { snap -> viewModel.jumpToSnapshot(snap) },
                        onRemoveFalsePositive = { snap -> viewModel.markSnapshotAsFalsePositive(snap) },
                        onViewAllSnapshots = { viewModel.selectTab(AppTab.ARRHYTHMIA_SNAPSHOTS) },
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) },
                        symptoms = symptoms,
                        onAddBackDatedSymptom = { tag, notes, severity, ts ->
                            viewModel.addBackDatedSymptom(tag, notes, severity, ts)
                        },
                        onUpdateSymptom = { entry, tag, notes, severity, ts ->
                            viewModel.updateSymptomEntry(entry, tag, notes, severity, ts)
                        },
                        onDeleteSymptom = { id -> viewModel.deleteSymptomEntry(id) },
                        onInspectSymptomInStrip = { entry -> viewModel.jumpToSymptom(entry) }
                    )
                }
                AppTab.ARRHYTHMIA_SNAPSHOTS -> {
                    val snapsToDisplay = if (capturedArrhythmias.isNotEmpty()) {
                        capturedArrhythmias
                    } else {
                        liveSnapshots.filterNot { FalsePositiveMatcher.matchesSnapshot(it, falsePositives) }
                    }
                    ArrhythmiaSnapshotsView(
                        snapshots = snapsToDisplay,
                        onExportSnapshotPdf = { snap -> viewModel.exportSnapshotPdf(context, snap, openOrShare = true) },
                        onSaveSnapshotPdf = { snap ->
                            pendingSaveTrigger = true
                            viewModel.exportSnapshotPdf(context, snap, openOrShare = false)
                        },
                        onInspectFullStrip = { snap -> viewModel.jumpToSnapshot(snap) },
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) },
                        falsePositiveMarks = falsePositives,
                        onRemoveFalsePositive = { snap -> viewModel.markSnapshotAsFalsePositive(snap) },
                        onRestoreFalsePositive = { mark -> viewModel.restoreFalsePositiveMark(mark) },
                        onClearFalsePositiveMarks = { viewModel.clearAllFalsePositiveMarks() }
                    )
                }
                AppTab.SAVED_RECORDINGS -> {
                    SavedSessionsView(
                        sessions = savedSessions,
                        onSelectSession = { session ->
                            viewModel.loadSavedSession(session, targetTab = AppTab.PERIODIC)
                        },
                        onOpenHolterReport = { session ->
                            viewModel.loadSavedSession(session, targetTab = AppTab.HOLTER_REPORT)
                        },
                        onDeleteSession = { session ->
                            viewModel.deleteSession(session.sessionId)
                        },
                        onExportSessionEdf = { session ->
                            val suggested = viewModel.prepareEdfExport(session)
                            saveEdfLauncher.launch(suggested)
                        },
                        longTermTrends = longTermTrends,
                        onSelectTrendGrouping = { grouping -> viewModel.setTrendGrouping(grouping) },
                        lastExportFolder = lastHolterExportFolder,
                        onExportCurrentFolder = { viewModel.exportCurrentHolterFolder() },
                        onBack = null
                    )
                }
                AppTab.HRV -> {
                    HrvView(
                        hrvResult = hrvResult,
                        liveHeartRateBpm = heartRate,
                        liveBreathingHrv = liveBreathingHrv,
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) }
                    )
                }
                AppTab.ACTIVITY -> {
                    ActivityView(
                        activityData = activityData,
                        hrrState = hrrState,
                        liveHeartRateBpm = heartRate,
                        onStartHrrExercise = { viewModel.startHrrExercise() },
                        onStartHrrRecovery = { viewModel.startHrrRecovery() },
                        onResetHrr = { viewModel.resetHrr() },
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) }
                    )
                }
                AppTab.WAVES -> {
                    WaveAnalysisView(
                        waveAnalysis = waveAnalysis,
                        onBack = { viewModel.selectTab(AppTab.PERIODIC) }
                    )
                }
            }
        }
    }
}

@Composable
fun Greeting(name: String, modifier: Modifier = Modifier) {
    Text(text = "Hello $name!", modifier = modifier)
}

