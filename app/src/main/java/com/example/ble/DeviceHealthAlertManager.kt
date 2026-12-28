package com.example.ble

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity

enum class HealthAlertType(
    val notificationId: Int,
    val title: String,
    val cooldownMs: Long
) {
    SENSOR_DISCONNECTED(
        notificationId = 2001,
        title = "Polar H10 Disconnected",
        cooldownMs = 15L * 60L * 1000L
    ),
    POOR_SKIN_CONTACT(
        notificationId = 2002,
        title = "Poor Strap Skin Contact",
        cooldownMs = 15L * 60L * 1000L
    ),
    LOW_SENSOR_BATTERY(
        notificationId = 2003,
        title = "Polar H10 Battery Low",
        cooldownMs = 30L * 60L * 1000L
    ),
    LOW_PHONE_STORAGE(
        notificationId = 2004,
        title = "Low Phone Storage",
        cooldownMs = 30L * 60L * 1000L
    )
}

/**
 * Pure-Kotlin alert state machine ensuring high-priority device health alerts fire once
 * when a threshold is crossed and never repeat constantly (strict per-type cooldown + hysteresis).
 */
class HealthAlertTracker(
    val disconnectThresholdMs: Long = DISCONNECT_THRESHOLD_MS,
    val poorContactThresholdMs: Long = POOR_CONTACT_THRESHOLD_MS,
    val lowBatteryThresholdPercent: Int = LOW_BATTERY_THRESHOLD_PERCENT,
    val batteryRecoverThresholdPercent: Int = BATTERY_RECOVER_THRESHOLD_PERCENT,
    val lowStorageThresholdBytes: Long = LOW_STORAGE_THRESHOLD_BYTES,
    val storageRecoverThresholdBytes: Long = STORAGE_RECOVER_THRESHOLD_BYTES
) {
    private val lastAlertSentMs = HashMap<HealthAlertType, Long>()
    private val activeCondition = HashSet<HealthAlertType>()

    var disconnectedSinceMs: Long = 0L
        private set
    var poorContactSinceMs: Long = 0L
        private set

    fun evaluateDisconnect(
        monitorDisconnect: Boolean,
        isConnected: Boolean,
        nowMs: Long
    ): Boolean {
        if (!monitorDisconnect || isConnected) {
            disconnectedSinceMs = 0L
            activeCondition.remove(HealthAlertType.SENSOR_DISCONNECTED)
            return false
        }
        if (disconnectedSinceMs == 0L) {
            disconnectedSinceMs = nowMs
            return false
        }
        if (nowMs - disconnectedSinceMs < disconnectThresholdMs) return false
        return shouldEmit(HealthAlertType.SENSOR_DISCONNECTED, nowMs)
    }

    fun evaluatePoorContact(
        isConnected: Boolean,
        hasPoorContact: Boolean,
        nowMs: Long
    ): Boolean {
        if (!isConnected || !hasPoorContact) {
            poorContactSinceMs = 0L
            activeCondition.remove(HealthAlertType.POOR_SKIN_CONTACT)
            return false
        }
        if (poorContactSinceMs == 0L) {
            poorContactSinceMs = nowMs
            return false
        }
        if (nowMs - poorContactSinceMs < poorContactThresholdMs) return false
        return shouldEmit(HealthAlertType.POOR_SKIN_CONTACT, nowMs)
    }

    fun evaluateSensorBattery(
        isConnected: Boolean,
        batteryPercent: Int,
        nowMs: Long
    ): Boolean {
        if (!isConnected || batteryPercent <= 0) return false
        if (batteryPercent >= batteryRecoverThresholdPercent) {
            activeCondition.remove(HealthAlertType.LOW_SENSOR_BATTERY)
            return false
        }
        if (batteryPercent > lowBatteryThresholdPercent) return false
        return shouldEmit(HealthAlertType.LOW_SENSOR_BATTERY, nowMs)
    }

    fun evaluatePhoneStorage(
        availableBytes: Long,
        nowMs: Long
    ): Boolean {
        if (availableBytes <= 0L) return false
        if (availableBytes >= storageRecoverThresholdBytes) {
            activeCondition.remove(HealthAlertType.LOW_PHONE_STORAGE)
            return false
        }
        if (availableBytes >= lowStorageThresholdBytes) return false
        return shouldEmit(HealthAlertType.LOW_PHONE_STORAGE, nowMs)
    }

    fun isConditionActive(type: HealthAlertType): Boolean = activeCondition.contains(type)

    fun reset() {
        lastAlertSentMs.clear()
        activeCondition.clear()
        disconnectedSinceMs = 0L
        poorContactSinceMs = 0L
    }

    private fun shouldEmit(type: HealthAlertType, nowMs: Long): Boolean {
        val last = lastAlertSentMs[type]
        if (activeCondition.contains(type) && last != null && (nowMs - last) < type.cooldownMs) {
            return false
        }
        if (last != null && (nowMs - last) < type.cooldownMs) {
            return false
        }
        activeCondition.add(type)
        lastAlertSentMs[type] = nowMs
        return true
    }

    companion object {
        const val DISCONNECT_THRESHOLD_MS = 30_000L
        const val POOR_CONTACT_THRESHOLD_MS = 30_000L
        const val LOW_BATTERY_THRESHOLD_PERCENT = 15
        const val BATTERY_RECOVER_THRESHOLD_PERCENT = 20
        const val LOW_STORAGE_THRESHOLD_BYTES = 200L * 1024L * 1024L // 200 MB
        const val STORAGE_RECOVER_THRESHOLD_BYTES = 300L * 1024L * 1024L // 300 MB
    }
}

/**
 * Manages the high-priority vibrating notification channel for Holter recording integrity alerts:
 * - Polar H10 disconnected > 30 s
 * - Sustained poor skin contact / lead-off
 * - Low Polar H10 battery
 * - Low phone storage
 */
object DeviceHealthAlertManager {
    private const val TAG = "DeviceHealthAlertMgr"
    const val ALERT_CHANNEL_ID = "polar_ecg_high_priority_alerts"
    private val VIBRATION_PATTERN = longArrayOf(0L, 350L, 150L, 350L)

    fun ensureAlertChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Holter Critical Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority vibrating alerts for disconnects (>30s), poor skin contact, low battery, and low storage"
                enableVibration(true)
                vibrationPattern = VIBRATION_PATTERN
                setShowBadge(true)
            }
            nm.createNotificationChannel(channel)
        } catch (e: Exception) {
            Log.w(TAG, "Alert channel creation failed safely: ${e.message}")
        }
    }

    fun getAvailableStorageBytes(context: Context): Long {
        return try {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading available storage safely: ${e.message}")
            Long.MAX_VALUE
        }
    }

    fun postAlert(context: Context, type: HealthAlertType, message: String) {
        ensureAlertChannel(context)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val pendingIntent = PendingIntent.getActivity(
                context,
                type.notificationId,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(type.title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVibrate(VIBRATION_PATTERN)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setContentIntent(pendingIntent)
                .build()
            nm.notify(type.notificationId, notification)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                triggerVibration(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "postAlert(${type.name}) failed safely: ${e.message}")
        }
    }

    fun clearAlert(context: Context, type: HealthAlertType) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(type.notificationId)
        } catch (_: Exception) {
        }
    }

    private fun triggerVibration(context: Context) {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(VIBRATION_PATTERN, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(VIBRATION_PATTERN, -1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "triggerVibration skipped safely: ${e.message}")
        }
    }
}
