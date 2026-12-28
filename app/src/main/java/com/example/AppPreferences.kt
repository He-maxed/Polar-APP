package com.example

import android.content.Context
import com.example.ui.components.EcgDisplayMode
import com.example.ui.components.EcgTimeScale
import com.example.ui.components.EcgVoltageScale

/**
 * Small SharedPreferences facade for user-selected UI settings that must survive
 * tab switches, activity recreation, and app restarts.
 *
 * Light clinical high-contrast mode and the standard monitor Tools defaults are
 * always used until the user explicitly changes them.
 */
object AppPreferences {

    private const val PREFS_NAME = "polar_holter_prefs"
    private const val KEY_DARK_MODE = "dark_mode_enabled"
    private const val KEY_MONITOR_DISPLAY_MODE = "monitor_display_mode"
    private const val KEY_MONITOR_TIME_SCALE = "monitor_time_scale"
    private const val KEY_MONITOR_VOLTAGE_SCALE = "monitor_voltage_scale"
    private const val KEY_MONITOR_CALIPERS = "monitor_calipers_enabled"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isDarkMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DARK_MODE, false)

    fun setDarkMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DARK_MODE, enabled).apply()
    }

    fun getMonitorDisplayMode(context: Context): EcgDisplayMode =
        runCatching {
            EcgDisplayMode.valueOf(
                prefs(context).getString(KEY_MONITOR_DISPLAY_MODE, EcgDisplayMode.SINGLE_SWEEP.name)
                    ?: EcgDisplayMode.SINGLE_SWEEP.name
            )
        }.getOrDefault(EcgDisplayMode.SINGLE_SWEEP)

    fun setMonitorDisplayMode(context: Context, mode: EcgDisplayMode) {
        prefs(context).edit().putString(KEY_MONITOR_DISPLAY_MODE, mode.name).apply()
    }

    fun getMonitorTimeScale(context: Context): EcgTimeScale =
        runCatching {
            EcgTimeScale.valueOf(
                prefs(context).getString(KEY_MONITOR_TIME_SCALE, EcgTimeScale.SPEED_25.name)
                    ?: EcgTimeScale.SPEED_25.name
            )
        }.getOrDefault(EcgTimeScale.SPEED_25)

    fun setMonitorTimeScale(context: Context, scale: EcgTimeScale) {
        prefs(context).edit().putString(KEY_MONITOR_TIME_SCALE, scale.name).apply()
    }

    fun getMonitorVoltageScale(context: Context): EcgVoltageScale =
        runCatching {
            EcgVoltageScale.valueOf(
                prefs(context).getString(KEY_MONITOR_VOLTAGE_SCALE, EcgVoltageScale.GAIN_10.name)
                    ?: EcgVoltageScale.GAIN_10.name
            )
        }.getOrDefault(EcgVoltageScale.GAIN_10)

    fun setMonitorVoltageScale(context: Context, scale: EcgVoltageScale) {
        prefs(context).edit().putString(KEY_MONITOR_VOLTAGE_SCALE, scale.name).apply()
    }

    fun isMonitorCalipersEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MONITOR_CALIPERS, false)

    fun setMonitorCalipersEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MONITOR_CALIPERS, enabled).apply()
    }
}
