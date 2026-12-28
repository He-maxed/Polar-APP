package com.example.ble

import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class RootKeepAliveState(
    val rootAvailable: Boolean = false,
    val managerLabel: String = "Not detected",
    val isEnabled: Boolean = false,
    val statusMessage: String = "Optional — standard Foreground Service active",
    val isBusy: Boolean = false
)

/**
 * Optional Root / KernelSU (KSU) / Magisk background survival manager.
 * Never prompts for superuser automatically on launch — only invokes `su`
 * when the user explicitly opts in via the Survival Permissions Guard dialog.
 */
object RootKeepAliveManager {

    private const val TAG = "RootKeepAlive"
    private const val PREFS_NAME = "polar_holter_prefs"
    private const val KEY_ROOT_ENABLED = "root_keep_alive_enabled"
    private const val KEY_ROOT_STATUS = "root_keep_alive_status"
    private const val CMD_TIMEOUT_SECONDS = 8L

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")

    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/data/adb/ksu/bin/ksud",
        "/data/adb/magisk/magisk"
    )

    internal fun detectRootManagerLabel(pathExists: (String) -> Boolean = { File(it).exists() }): Pair<Boolean, String> {
        return when {
            pathExists("/data/adb/ksu/bin/ksud") || pathExists("/data/adb/ksud") -> true to "KernelSU"
            pathExists("/data/adb/magisk/magisk") || pathExists("/sbin/magisk") -> true to "Magisk"
            SU_PATHS.any { pathExists(it) } -> true to "Root (su)"
            else -> false to "Not detected"
        }
    }

    internal fun buildEnableCommands(packageName: String, pid: Int): List<String> {
        require(PACKAGE_NAME_REGEX.matches(packageName)) { "Invalid package name for root keep-alive command" }
        val cmds = mutableListOf(
            "dumpsys deviceidle whitelist +$packageName",
            "cmd appops set $packageName RUN_IN_BACKGROUND allow",
            "cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $packageName WAKE_LOCK allow",
            "cmd activity set-standby-bucket $packageName active"
        )
        if (pid > 0) {
            cmds.add("echo -900 > /proc/$pid/oom_score_adj 2>/dev/null || true")
        }
        return cmds
    }

    internal fun buildDisableCommands(packageName: String): List<String> {
        require(PACKAGE_NAME_REGEX.matches(packageName)) { "Invalid package name for root keep-alive command" }
        return listOf(
            "dumpsys deviceidle whitelist -$packageName",
            "cmd appops reset $packageName RUN_IN_BACKGROUND",
            "cmd appops reset $packageName RUN_ANY_IN_BACKGROUND"
        )
    }

    fun getCurrentState(context: Context): RootKeepAliveState {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val (available, manager) = detectRootManagerLabel()
        val enabled = prefs.getBoolean(KEY_ROOT_ENABLED, false)
        val savedStatus = prefs.getString(KEY_ROOT_STATUS, null)
        val defaultStatus = when {
            enabled -> "Protected via $manager (Doze, AppOps & OOM guard)"
            available -> "$manager detected — tap Enable for unkillable background mode"
            else -> "Optional (requires rooted device with Magisk, KSU, or su)"
        }
        return RootKeepAliveState(
            rootAvailable = available,
            managerLabel = manager,
            isEnabled = enabled,
            statusMessage = savedStatus ?: defaultStatus
        )
    }

    suspend fun enableRootKeepAlive(context: Context): RootKeepAliveState = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pkg = context.packageName
        if (!PACKAGE_NAME_REGEX.matches(pkg)) {
            return@withContext RootKeepAliveState(
                rootAvailable = false,
                isEnabled = false,
                statusMessage = "Invalid package identifier"
            )
        }

        val (available, manager) = detectRootManagerLabel()
        val script = buildString {
            append("id; ")
            append(buildEnableCommands(pkg, Process.myPid()).joinToString("; "))
        }

        val (ok, output) = runSuCommand(script)
        val granted = ok && output.contains("uid=0")
        val finalState = if (granted) {
            val resolvedManager = when {
                output.contains("ksu", ignoreCase = true) || manager == "KernelSU" -> "KernelSU"
                output.contains("magisk", ignoreCase = true) || manager == "Magisk" -> "Magisk"
                else -> if (manager == "Not detected") "Root (su)" else manager
            }
            val msg = "Active via $resolvedManager — protected against Doze & background kill"
            prefs.edit()
                .putBoolean(KEY_ROOT_ENABLED, true)
                .putString(KEY_ROOT_STATUS, msg)
                .apply()
            RootKeepAliveState(
                rootAvailable = true,
                managerLabel = resolvedManager,
                isEnabled = true,
                statusMessage = msg
            )
        } else {
            val msg = if (!available) {
                "Root / KSU / Magisk not available on this device"
            } else {
                "Superuser permission denied or timed out"
            }
            prefs.edit()
                .putBoolean(KEY_ROOT_ENABLED, false)
                .putString(KEY_ROOT_STATUS, msg)
                .apply()
            RootKeepAliveState(
                rootAvailable = available,
                managerLabel = manager,
                isEnabled = false,
                statusMessage = msg
            )
        }
        finalState
    }

    suspend fun disableRootKeepAlive(context: Context): RootKeepAliveState = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pkg = context.packageName
        val (available, manager) = detectRootManagerLabel()
        if (available && PACKAGE_NAME_REGEX.matches(pkg)) {
            runSuCommand(buildDisableCommands(pkg).joinToString("; "))
        }
        val msg = "Disabled — using standard Foreground Service + WakeLock"
        prefs.edit()
            .putBoolean(KEY_ROOT_ENABLED, false)
            .putString(KEY_ROOT_STATUS, msg)
            .apply()
        RootKeepAliveState(
            rootAvailable = available,
            managerLabel = manager,
            isEnabled = false,
            statusMessage = msg
        )
    }

    /**
     * Best-effort OOM score reinforcement for the active foreground service PID.
     * Runs only if the user explicitly enabled Root / KSU / Magisk guard previously.
     */
    fun applyOomProtectIfEnabled(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_ROOT_ENABLED, false)) return
            val pkg = context.packageName
            if (!PACKAGE_NAME_REGEX.matches(pkg)) return
            val pid = Process.myPid()
            if (pid <= 0) return
            Thread {
                try {
                    runSuCommand("echo -900 > /proc/$pid/oom_score_adj 2>/dev/null || true")
                } catch (e: Exception) {
                    Log.w(TAG, "OOM protection skipped safely: ${e.message}")
                }
            }.start()
        } catch (e: Exception) {
            Log.w(TAG, "Root OOM guard skipped safely: ${e.message}")
        }
    }

    private fun runSuCommand(command: String): Pair<Boolean, String> {
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(CMD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false to "timeout"
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            (process.exitValue() == 0) to output
        } catch (e: Exception) {
            Log.i(TAG, "Root command unavailable/failed safely: ${e.message}")
            false to (e.message ?: "unavailable")
        } finally {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
        }
    }
}
