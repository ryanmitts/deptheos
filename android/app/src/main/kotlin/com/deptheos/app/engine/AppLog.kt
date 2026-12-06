package com.deptheos.app.engine

import android.content.Context
import android.util.Log
import java.io.File
import uniffi.deptheos_ffi.LogLevel
import uniffi.deptheos_ffi.installLogging
import uniffi.deptheos_ffi.logLine

/**
 * The app's logger: each line goes to logcat and into the engine's log
 * file (what Send Diagnostics zips), under its category. A line is built
 * twice: in full for logcat, and with each `private(…)` part written
 * `<private>` for the file, which users send.
 */
class AppLog(private val category: String) {
    /** Builds a line; `private` marks what stays out of the file. */
    class Line internal constructor(private val redact: Boolean) {
        fun private(value: Any?): String = if (redact) "<private>" else value.toString()
    }

    fun debug(line: Line.() -> String) = write(LogLevel.DEBUG, Log.DEBUG, line)
    fun info(line: Line.() -> String) = write(LogLevel.INFO, Log.INFO, line)
    fun warning(line: Line.() -> String) = write(LogLevel.WARNING, Log.WARN, line)
    fun error(line: Line.() -> String) = write(LogLevel.ERROR, Log.ERROR, line)

    private fun write(level: LogLevel, priority: Int, line: Line.() -> String) {
        Log.println(priority, "Deptheos", "$category: ${Line(false).line()}")
        toFile(level, category, Line(true).line())
    }

    companion object {
        /** Where a line for the file goes: the engine, or nowhere in the JVM tests. */
        internal var toFile: (LogLevel, String, String) -> Unit = ::logLine

        /**
         * Start the log file in the cache's `Logs` (Android empties a
         * cache only when storage runs low), headed with the version.
         * Once at launch, before the engine; earlier lines reach only
         * logcat.
         */
        suspend fun install(context: Context) {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            installLogging(
                File(context.cacheDir, "Logs").path,
                info.versionName ?: "?",
                info.longVersionCode.toString(),
            )
        }
    }
}
