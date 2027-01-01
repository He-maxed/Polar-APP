package com.example.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Thread-safe bounded ring buffer capturing live BLE, Polar SDK, PMD, and GATT diagnostics
 * so connection issues on physical phones can be inspected and copied right from Advanced Settings.
 */
object BleDiagnosticsLog {

    const val MAX_ENTRIES = 150
    private const val MAX_MESSAGE_LENGTH = 220

    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    fun append(tag: String, message: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanTag = tag.trim().ifEmpty { "BLE" }.take(18)
        val cleanMsg = message
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(MAX_MESSAGE_LENGTH)
        if (cleanMsg.isEmpty()) return

        val snapshot = synchronized(lock) {
            val ts = timeFormat.format(Date(nowMs))
            val line = "$ts [$cleanTag] $cleanMsg"
            while (ring.size >= MAX_ENTRIES) {
                ring.removeFirst()
            }
            ring.addLast(line)
            ring.toList()
        }
        _entries.value = snapshot
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
        _entries.value = emptyList()
    }

    fun exportText(): String = synchronized(lock) {
        if (ring.isEmpty()) {
            "(no BLE events recorded yet)"
        } else {
            ring.joinToString(separator = "\n")
        }
    }
}
