package com.example.diagnostics

import android.content.Context
import android.os.Build
import com.example.ai.RepetitionGuard
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe, crash-resilient diagnostic log store on internal app storage.
 * Persists engine/repair logs across process crashes and installs a chaining
 * UncaughtExceptionHandler to capture fatal crashes without leaking secrets.
 */
class DiagnosticLogger(
    private val context: Context,
    private val logDir: File = File(context.filesDir, "diagnostics")
) {
    private val logLock = Any()
    private val logFile: File get() = File(logDir, "engine_diagnostics.log")
    private val crashFile: File get() = File(logDir, "last_crash.txt")

    @Volatile
    var includeSensitiveLogs: Boolean = false

    init {
        logDir.mkdirs()
    }

    fun log(level: String, tag: String, message: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val safeMsg = if (includeSensitiveLogs) message else RepetitionGuard.redactSecrets(message)
        val line = "[$stamp] [$level/$tag] $safeMsg"
        synchronized(logLock) {
            runCatching {
                logDir.mkdirs()
                logFile.appendText(line + "\n", Charsets.UTF_8)
                trimIfOversizedLocked()
            }
        }
    }

    fun info(tag: String, message: String) = log("INFO", tag, message)
    fun warn(tag: String, message: String) = log("WARN", tag, message)
    fun error(tag: String, message: String) = log("ERROR", tag, message)

    fun readRecentLogs(limit: Int = 50): List<String> {
        synchronized(logLock) {
            if (!logFile.exists()) return emptyList()
            return runCatching {
                logFile.readLines(Charsets.UTF_8)
                    .filter { it.isNotBlank() }
                    .takeLast(limit.coerceAtLeast(1))
                    .asReversed()
            }.getOrDefault(emptyList())
        }
    }

    fun readCrashSummary(): String? {
        synchronized(logLock) {
            if (!crashFile.exists()) return null
            return runCatching { crashFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() } }
                .getOrNull()
        }
    }

    fun clearCrashSummary() {
        synchronized(logLock) {
            runCatching { crashFile.delete() }
        }
    }

    fun recordFatalException(threadName: String, throwable: Throwable, stateSummary: String = "") {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rawTrace = sw.toString().take(6000)
        val safeTrace = if (includeSensitiveLogs) rawTrace else RepetitionGuard.redactSecrets(rawTrace)
        val safeState = if (includeSensitiveLogs) stateSummary else RepetitionGuard.redactSecrets(stateSummary)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val report = buildString {
            appendLine("=== PocketPal Crash Report ($stamp) ===")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Thread: $threadName")
            if (safeState.isNotBlank()) appendLine("State: $safeState")
            appendLine(safeTrace)
        }
        synchronized(logLock) {
            runCatching {
                logDir.mkdirs()
                val tmp = File(logDir, "last_crash.txt.tmp")
                tmp.writeText(report, Charsets.UTF_8)
                if (crashFile.exists()) crashFile.delete()
                if (!tmp.renameTo(crashFile)) {
                    crashFile.writeText(report, Charsets.UTF_8)
                    tmp.delete()
                }
                logFile.appendText("[$stamp] [FATAL/$threadName] ${throwable::class.simpleName}: ${throwable.message}\n", Charsets.UTF_8)
                trimIfOversizedLocked()
            }
        }
    }

    fun exportReport(metricsSummary: String): String {
        val crash = readCrashSummary()
        val recent = readRecentLogs(80).asReversed()
        return buildString {
            appendLine("PocketPal Diagnostics Report")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            appendLine(metricsSummary)
            if (!crash.isNullOrBlank()) {
                appendLine()
                appendLine(crash)
            }
            appendLine()
            appendLine("--- Persistent Diagnostic Log (${recent.size} lines) ---")
            recent.forEach { appendLine(it) }
        }
    }

    private fun trimIfOversizedLocked() {
        if (!logFile.exists() || logFile.length() <= MAX_LOG_BYTES) return
        val lines = runCatching { logFile.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        val kept = lines.takeLast(MAX_KEPT_LINES).joinToString("\n") + "\n"
        val tmp = File(logDir, "engine_diagnostics.log.tmp")
        tmp.writeText(kept, Charsets.UTF_8)
        logFile.delete()
        if (!tmp.renameTo(logFile)) {
            logFile.writeText(kept, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        private const val MAX_LOG_BYTES = 240_000L
        private const val MAX_KEPT_LINES = 800

        @Volatile
        private var installedHandler = false

        fun installCrashHandler(logger: DiagnosticLogger, stateProvider: () -> String) {
            if (installedHandler) return
            synchronized(this) {
                if (installedHandler) return
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    runCatching {
                        logger.recordFatalException(thread.name, throwable, stateProvider())
                    }
                    previous?.uncaughtException(thread, throwable)
                }
                installedHandler = true
            }
        }
    }
}
