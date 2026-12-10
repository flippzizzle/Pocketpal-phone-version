package com.example.studio

import com.example.ai.RepetitionGuard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Maps bundled Preview HTML line numbers back to the originating project source file & line
 * (e.g., line 143 -> game.js:12), filters irrelevant /favicon.ico errors, deduplicates noisy
 * runtime loop logs, and formats downloadable error_log.txt reports.
 */
object SourceMapper {

    data class MappedLocation(
        val fileName: String,
        val line: Int?
    )

    fun mapBundledLine(
        rawLine: Int?,
        rawSource: String,
        mappings: List<SourceLineMapping>
    ): MappedLocation {
        if (rawLine == null || rawLine <= 0) {
            return MappedLocation(fileName = inferFileFromSource(rawSource), line = null)
        }
        // Prefer exact non-internal match first (style.css / game.js over index.html wrapper)
        val match = mappings.firstOrNull {
            !it.isInternalBridge && rawLine in it.bundledStartLine..it.bundledEndLine
        } ?: mappings.firstOrNull { rawLine in it.bundledStartLine..it.bundledEndLine }

        if (match != null) {
            if (match.isInternalBridge) {
                return MappedLocation(fileName = "debug_bridge", line = rawLine - match.bundledStartLine + 1)
            }
            val originalLine = (rawLine - match.bundledStartLine) + match.originalStartLine
            return MappedLocation(fileName = match.fileName, line = originalLine.coerceAtLeast(1))
        }
        return MappedLocation(fileName = "index.html", line = rawLine)
    }

    fun extractLineFromMessageOrSource(message: String, rawSource: String): Int? {
        Regex("""\(line\s+(\d+)\)""", RegexOption.IGNORE_CASE).find(message)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("""line\s+(\d+)""", RegexOption.IGNORE_CASE).find(rawSource)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    fun isIrrelevantFaviconError(message: String, rawSource: String): Boolean {
        val combined = "$message $rawSource".lowercase()
        return combined.contains("favicon.ico")
    }

    private fun inferFileFromSource(rawSource: String): String {
        val lower = rawSource.lowercase()
        return when {
            lower.endsWith(".js") -> rawSource.substringAfterLast('/')
            lower.endsWith(".css") -> rawSource.substringAfterLast('/')
            lower.endsWith(".html") -> rawSource.substringAfterLast('/')
            else -> ""
        }
    }
}

class ConsoleErrorDeduplicator(
    private val maxEntries: Int = 150
) {
    private val entries = mutableListOf<DeduplicatedLogEntry>()
    private var idCounter = 0L

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun snapshot(): List<DeduplicatedLogEntry> = entries.toList()

    @Synchronized
    fun record(
        severity: ConsoleSeverity,
        rawMessage: String,
        rawSource: String,
        lineMappings: List<SourceLineMapping>,
        explicitLine: Int? = null
    ): List<DeduplicatedLogEntry> {
        if (SourceMapper.isIrrelevantFaviconError(rawMessage, rawSource)) {
            return entries.toList()
        }

        val lineHint = explicitLine ?: SourceMapper.extractLineFromMessageOrSource(rawMessage, rawSource)
        val mapped = SourceMapper.mapBundledLine(lineHint, rawSource, lineMappings)

        // Strip trailing "(line 123)" suffix from message once mapped so identical errors merge cleanly
        val cleanedMsg = rawMessage
            .replace(Regex("""\s*\(line\s+\d+\)$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { rawMessage.trim() }

        val sig = buildSignature(severity, cleanedMsg, mapped.fileName, mapped.line)
        val nowStamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

        val existingIndex = entries.indexOfFirst { it.signature == sig }
        if (existingIndex >= 0) {
            val prev = entries[existingIndex]
            entries[existingIndex] = prev.copy(
                occurrenceCount = prev.occurrenceCount + 1,
                lastTimestamp = nowStamp
            )
        } else {
            entries.add(
                DeduplicatedLogEntry(
                    id = ++idCounter,
                    signature = sig,
                    severity = severity,
                    message = cleanedMsg,
                    mappedFile = mapped.fileName,
                    mappedLine = mapped.line,
                    rawSource = rawSource,
                    occurrenceCount = 1,
                    firstTimestamp = nowStamp,
                    lastTimestamp = nowStamp
                )
            )
            if (entries.size > maxEntries) {
                entries.removeAt(0)
            }
        }
        return entries.toList()
    }

    companion object {
        fun buildSignature(
            severity: ConsoleSeverity,
            message: String,
            mappedFile: String,
            mappedLine: Int?
        ): String {
            val normalizedMsg = message
                .replace(Regex("""\s+"""), " ")
                .trim()
                .lowercase()
            return "${severity.name}|$mappedFile:${mappedLine ?: -1}|$normalizedMsg"
        }
    }
}

object ErrorLogFormatter {
    fun buildErrorLogText(
        projectName: String,
        targetPlatformLabel: String,
        logs: List<DeduplicatedLogEntry>,
        validationReport: ValidationReport?,
        lastVerification: PreviewVerificationResult?,
        history: PersistentDebugHistory?,
        includeSensitiveLogs: Boolean = false
    ): String {
        val rawText = buildString {
            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
            appendLine("=== PocketPal Studio Error & Verification Log ===")
            appendLine("Generated: $dateStr")
            appendLine("Project: $projectName")
            appendLine("Target Platform: $targetPlatformLabel")
            appendLine()

            appendLine("--- Static Validation ---")
            if (validationReport != null) {
                appendLine(validationReport.summaryText())
            } else {
                appendLine("Not yet executed.")
            }
            appendLine()

            appendLine("--- Latest Live Preview Functional Verification ---")
            if (lastVerification != null) {
                appendLine("Status: ${if (lastVerification.passed) "PASSED" else "FAILED"}")
                appendLine("DOM readyState=${lastVerification.readyState}, nodes=${lastVerification.domNodeCount}, canvases=${lastVerification.nonZeroCanvasCount}/${lastVerification.canvasCount}, frameTick=${lastVerification.frameTickOk}")
                lastVerification.functionalCheckNotes.forEach { appendLine("  * $it") }
            } else {
                appendLine("Preview functional verification not yet recorded.")
            }
            appendLine()

            appendLine("--- Deduplicated Console & Runtime Events (${logs.size}) ---")
            if (logs.isEmpty()) {
                appendLine("(No console events)")
            } else {
                logs.forEach { entry ->
                    val countBadge = if (entry.occurrenceCount > 1) " [x${entry.occurrenceCount}]" else ""
                    val loc = entry.displayLocation.ifBlank { "runtime" }
                    appendLine("[${entry.lastTimestamp}] ${entry.severity.name} ($loc)$countBadge: ${entry.message}")
                }
            }
            appendLine()

            if (history != null && history.repairAttempts.isNotEmpty()) {
                appendLine("--- Repair Attempt History (${history.repairAttempts.size}) ---")
                history.repairAttempts.takeLast(20).forEach { attempt ->
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(attempt.timestamp))
                    appendLine("[$stamp] ${attempt.status.label} (${attempt.iterationCount} iter, tools=${attempt.toolsExecuted.joinToString(",")})")
                    appendLine("  Prompt: ${attempt.prompt.take(180)}")
                    appendLine("  Before errors (${attempt.preErrorSignatures.size}): ${attempt.preErrorSignatures.joinToString("; ").ifBlank { "none" }}")
                    appendLine("  After errors (${attempt.postErrorSignatures.size}): ${attempt.postErrorSignatures.joinToString("; ").ifBlank { "none" }}")
                    appendLine("  Summary: ${attempt.summary}")
                }
            }
        }
        return if (includeSensitiveLogs) rawText else RepetitionGuard.redactSecrets(rawText)
    }
}
