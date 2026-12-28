package com.example

import android.app.Application
import android.util.Log
import io.reactivex.rxjava3.exceptions.UndeliverableException
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application entry point providing global crash protection for RxJava BLE streams
 * and safe exception logging for 24/7 clinical Holter operation.
 */
class PolarEcgApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        installRxJavaErrorHandler()
        installUncaughtExceptionLogger()
    }

    private fun installRxJavaErrorHandler() {
        RxJavaPlugins.setErrorHandler { throwable ->
            val actual = if (throwable is UndeliverableException) throwable.cause ?: throwable else throwable
            Log.w(TAG, "Safely intercepted undeliverable RxJava error: ${actual.message}", actual)
        }
    }

    private fun installUncaughtExceptionLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val crashFile = File(filesDir, "last_crash.log")
                crashFile.writeText("[$timestamp] Thread=${thread.name}\n$sw")
                Log.e(TAG, "Uncaught exception on ${thread.name}: ${throwable.message}", throwable)
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val TAG = "PolarEcgApplication"
    }
}
