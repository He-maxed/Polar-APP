package com.example.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class HolterTelemetry(
    val isStreaming: Boolean = false,
    val isRecording: Boolean = false,
    val heartRateBpm: Int = 0,
    val elapsedSeconds: Long = 0L,
    val capturedAlertCount: Int = 0
) {
    val requiresWakeLock: Boolean
        get() = isStreaming || isRecording
}

/**
 * Always-on Holter guardian: keeps the app alive through deep sleep with a
 * permanent foreground notification and a PARTIAL_WAKE_LOCK while the sensor is
 * streaming or a recording is active. All operations are wrapped defensively so
 * permission/OS edge cases never crash the application.
 */
class PolarH10BleService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Service coroutine exception caught safely: ${throwable.message}", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + exceptionHandler)
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentService = this
        createNotificationChannel()
        scope.launch {
            telemetry.collect { t ->
                updateWakeLock(t.requiresWakeLock)
                renderNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_FOREGROUND) {
            stopForegroundInternal()
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        RootKeepAliveManager.applyOomProtectIfEnabled(this)
        return START_STICKY
    }

    private fun startInForeground() {
        try {
            val notification = buildNotification(telemetry.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasBtConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (hasBtConnect) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                    isForeground = true
                } else {
                    // Android 14+ throws SecurityException for connectedDevice without BLUETOOTH_CONNECT.
                    // Try generic startForeground first so startForegroundService contract is satisfied cleanly.
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                        isForeground = true
                    } catch (sec: SecurityException) {
                        Log.w(TAG, "Missing BLUETOOTH_CONNECT for foreground service: ${sec.message}")
                        stopSelf()
                    }
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                isForeground = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground safely: ${e.message}", e)
            try {
                stopSelf()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopForegroundInternal() {
        isForeground = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed safely: ${e.message}")
        }
    }

    private fun renderNotification() {
        if (!isForeground) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(telemetry.value))
        } catch (e: Exception) {
            Log.w(TAG, "renderNotification skipped safely: ${e.message}")
        }
    }

    private fun updateWakeLock(needed: Boolean) {
        try {
            if (needed && wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PolarEcg:H10HolterWakeLock").apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L) // Max 12h safety timeout, re-acquired on state updates
                }
            } else if (!needed && wakeLock != null) {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
                wakeLock = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock operation failed safely: ${e.message}")
        }
    }

    private val notificationManager: NotificationManager?
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Polar ECG Holter Monitor",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Permanent Holter guardian keeping Live ECG and arrhythmia capture alive 24/7"
                    setShowBadge(false)
                }
                notificationManager?.createNotificationChannel(channel)
            } catch (e: Exception) {
                Log.w(TAG, "Notification channel creation failed safely: ${e.message}")
            }
        }
    }

    private fun buildNotification(t: HolterTelemetry): Notification {
        val hrText = if (t.heartRateBpm > 0) "${t.heartRateBpm} bpm" else "- bpm"
        val alertSuffix = if (t.capturedAlertCount > 0) " • ${t.capturedAlertCount} events captured" else ""
        val contentText = when {
            t.isRecording && t.isStreaming -> "Holter Recording Active • $hrText$alertSuffix"
            t.isStreaming -> "Live ECG Active • $hrText$alertSuffix"
            t.isRecording -> "Holter Recording (Reconnecting Sensor)$alertSuffix"
            else -> "Standby • Ready for 24/7 Polar H10 Live ECG"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Polar ECG Clinical Guard")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        try {
            scope.cancel()
        } catch (_: Exception) {
        }
        updateWakeLock(false)
        if (currentService === this) {
            currentService = null
        }
    }

    companion object {
        private const val TAG = "PolarH10BleService"
        const val ACTION_STOP_FOREGROUND = "com.example.ble.ACTION_STOP_FOREGROUND"
        private const val CHANNEL_ID = "polar_ecg_holter_service_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        private var currentService: PolarH10BleService? = null

        private val _telemetry = MutableStateFlow(HolterTelemetry())
        val telemetry: StateFlow<HolterTelemetry> = _telemetry.asStateFlow()

        fun updateTelemetry(update: HolterTelemetry) {
            _telemetry.value = update
            currentService?.renderNotification()
        }
    }
}