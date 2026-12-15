package com.example.studio

enum class ConsoleSeverity { LOG, WARN, ERROR }

data class DeduplicatedLogEntry(
    val id: Long,
    val signature: String,
    val severity: ConsoleSeverity,
    val message: String,
    val mappedFile: String,
    val mappedLine: Int?,
    val rawSource: String,
    val occurrenceCount: Int = 1,
    val firstTimestamp: String,
    val lastTimestamp: String
) {
    val displayLocation: String
        get() = when {
            mappedFile.isNotBlank() && mappedLine != null -> "$mappedFile:$mappedLine"
            mappedFile.isNotBlank() -> mappedFile
            else -> rawSource
        }
}

data class SourceLineMapping(
    val fileName: String,
    val bundledStartLine: Int, // 1-indexed inclusive
    val bundledEndLine: Int,   // 1-indexed inclusive
    val originalStartLine: Int = 1,
    val isInternalBridge: Boolean = false
)

data class PreviewBundleResult(
    val html: String,
    val lineMappings: List<SourceLineMapping>,
    val verificationToken: String = ""
)

enum class ValidationSeverity { ERROR, WARNING }

data class ValidationIssue(
    val fileName: String,
    val line: Int?,
    val severity: ValidationSeverity,
    val code: String,
    val message: String
)

data class ValidationReport(
    val issues: List<ValidationIssue>
) {
    val errors: List<ValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.ERROR }
    val warnings: List<ValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.WARNING }
    val isValid: Boolean get() = errors.isEmpty()

    fun summaryText(): String {
        if (issues.isEmpty()) return "Static validation passed (0 errors, 0 warnings)."
        return buildString {
            appendLine("Static validation: ${errors.size} error(s), ${warnings.size} warning(s)")
            issues.take(15).forEach { issue ->
                val loc = if (issue.line != null) "${issue.fileName}:${issue.line}" else issue.fileName
                appendLine("- [${issue.severity.name}] $loc (${issue.code}): ${issue.message}")
            }
        }.trim()
    }
}

data class ProjectCheckpoint(
    val id: String,
    val createdAt: Long,
    val reason: String,
    val fileCount: Int,
    val files: Map<String, String>
)

data class PreviewVerificationResult(
    val executedAt: Long = System.currentTimeMillis(),
    val readyState: String = "unknown",
    val domNodeCount: Int = 0,
    val canvasCount: Int = 0,
    val nonZeroCanvasCount: Int = 0,
    val context2dOk: Boolean = true,
    val canvasPainted: Boolean = true,
    val frameTickOk: Boolean = false,
    val bridgeTokenValid: Boolean = true,
    val rafFrameCount: Int = 0,
    val interactionCount: Int = 0,
    val controlsTestedCount: Int = 0,
    val canvasPixelDelta: Boolean = false,
    val domStateDelta: Boolean = false,
    val instantGameOver: Boolean = false,
    val durationMs: Long = 0L,
    val runtimeErrors: List<DeduplicatedLogEntry> = emptyList(),
    val functionalCheckNotes: List<String> = emptyList(),
    val passed: Boolean = false
)

enum class RepairPipelinePhase {
    INSPECT, PLAN, PATCH, VALIDATE, EXECUTE, TEST, COMPARE, RECOVER, RETRY, COMPLETED, FAILED
}

data class PersistentRepairTaskState(
    val taskId: String = "",
    val taskPrompt: String = "",
    val phase: RepairPipelinePhase = RepairPipelinePhase.INSPECT,
    val readIterationsUsed: Int = 0,
    val maxReadIterations: Int = 6,
    val repairAttemptsUsed: Int = 0,
    val maxRepairAttempts: Int = 4,
    val checkpointId: String = "",
    val targetErrorSignatures: List<String> = emptyList(),
    val resolvedSignatures: List<String> = emptyList(),
    val attemptedPatchHashes: List<String> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis()
)

enum class RepairOutcomeStatus(val label: String) {
    VERIFIED_FIXED("Verified Fixed"),
    IMPROVED_PARTIAL("Partially Improved"),
    ROLLED_BACK_REGRESSION("Rolled Back (Regression)"),
    ROLLED_BACK_VALIDATION("Rolled Back (Syntax/Type Error)"),
    BLOCKED_OR_FAILED("Blocked / Incomplete"),
    APPLIED_UNVERIFIED("Applied (Static Verified, Native Runtime N/A)")
}

data class RepairAttemptRecord(
    val id: String,
    val timestamp: Long,
    val prompt: String,
    val iterationCount: Int,
    val toolsExecuted: List<String>,
    val preErrorSignatures: List<String>,
    val postErrorSignatures: List<String>,
    val status: RepairOutcomeStatus,
    val checkpointId: String,
    val summary: String
)

data class PersistentErrorRecord(
    val signature: String,
    val mappedFile: String,
    val mappedLine: Int?,
    val message: String,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
    val totalOccurrences: Int,
    val resolved: Boolean
)

data class PersistentDebugHistory(
    val projectId: Long,
    val errorHistory: List<PersistentErrorRecord> = emptyList(),
    val repairAttempts: List<RepairAttemptRecord> = emptyList()
)

data class SelfTestScenarioResult(
    val name: String,
    val description: String,
    val passed: Boolean,
    val outcomeStatus: RepairOutcomeStatus,
    val preErrorsCount: Int,
    val postErrorsCount: Int,
    val details: String
)
