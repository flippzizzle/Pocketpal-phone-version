package com.example.ai

import android.app.ActivityManager
import android.content.Context
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InferenceBackendPref
import com.example.diagnostics.DiagnosticLogger
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class EnginePhase {
    UNLOADED,
    LOADING,
    READY,
    GENERATING,
    ERROR
}

data class EngineMetrics(
    val phase: EnginePhase = EnginePhase.UNLOADED,
    val loadedModelPath: String? = null,
    val loadedModelName: String = "None",
    val loadedBackendPref: InferenceBackendPref? = null,
    val activeBackend: String = "Unloaded",
    val contextWindowTokens: Int = TokenBudget.DEFAULT_WINDOW_TOKENS,
    val lastLoadTimeMs: Long = 0L,
    val lastTtftMs: Long = 0L,
    val lastTokensPerSec: Float = 0f,
    val lastPrefillTokens: Int = 0,
    val lastDecodeTokens: Int = 0,
    val telemetrySource: String = "Idle",
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val errorMessage: String? = null,
    val recentLogs: List<String> = emptyList()
)

data class GenerationOptions(
    val useCodingPreset: Boolean = false,
    val maxOutputChars: Int = 20_000,
    val reservedOutputTokens: Int = TokenBudget.DEFAULT_RESERVED_OUTPUT_TOKENS,
    val enableRepetitionGuard: Boolean = true
)

data class GenerationResult(
    val text: String,
    val ttftMs: Long,
    val tokensPerSec: Float,
    val prefillTokens: Int = 0,
    val decodeTokens: Int = 0,
    val cancelled: Boolean = false,
    val abortedReason: String? = null,
    val error: String? = null,
    val overflowRetriesUsed: Int = 0
)

/**
 * Genuine on-device inference engine powered by Google's LiteRT-LM (`com.google.ai.edge.litertlm`).
 * Owns Engine and Conversation strictly on a dedicated single-thread executor + Mutex.
 * Supports runtime token accounting, output space reservation, automatic context-overflow retry,
 * backend reloading on preference change, and crash-resilient diagnostic logging.
 * Never simulates AI responses or silently falls back to cloud APIs.
 */
class LocalInferenceEngine(
    private val context: Context,
    private val diagnosticLogger: DiagnosticLogger = DiagnosticLogger(context)
) {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiteRT-LM-EngineThread").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var modelMaxContextTokens: Int = TokenBudget.DEFAULT_WINDOW_TOKENS

    @Volatile
    private var isGeneratingFlag = false

    private val _metrics = MutableStateFlow(
        readMemorySnapshot(
            EngineMetrics(recentLogs = diagnosticLogger.readRecentLogs(40))
        )
    )
    val metrics: StateFlow<EngineMetrics> = _metrics.asStateFlow()

    fun refreshSystemMemory() {
        _metrics.update {
            readMemorySnapshot(it).copy(recentLogs = diagnosticLogger.readRecentLogs(40))
        }
    }

    suspend fun loadModel(
        modelPath: String,
        displayName: String,
        backendPref: InferenceBackendPref
    ): Result<Unit> = withContext(dispatcher) {
        mutex.withLock {
            val current = _metrics.value
            if (current.phase == EnginePhase.READY &&
                current.loadedModelPath == modelPath &&
                current.loadedBackendPref == backendPref
            ) {
                return@withLock Result.success(Unit)
            }

            val file = File(modelPath)
            if (!file.exists() || file.length() <= 0L) {
                val msg = "Model file missing at $modelPath"
                appendLog("ERROR", msg)
                _metrics.update {
                    readMemorySnapshot(it).copy(phase = EnginePhase.ERROR, errorMessage = msg)
                }
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val memInfo = getMemoryInfo()
            val availMb = memInfo.availMem / (1024L * 1024L)
            if (memInfo.lowMemory || availMb < 1200L) {
                appendLog("WARN", "Low memory warning before load: ${availMb} MB available")
            }

            // Query model metadata for real context window if supported
            val detectedWindow = runCatching {
                ModelInfo.from(modelPath).use { info -> info.maxContextTokens() }
            }.getOrNull()?.takeIf { it in 1024..65_536 } ?: TokenBudget.DEFAULT_WINDOW_TOKENS
            modelMaxContextTokens = detectedWindow

            releaseInternal()
            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = EnginePhase.LOADING,
                    loadedModelName = displayName,
                    loadedBackendPref = backendPref,
                    contextWindowTokens = modelMaxContextTokens,
                    errorMessage = null
                )
            }

            val loadStart = System.currentTimeMillis()
            val attemptedBackends = when (backendPref) {
                InferenceBackendPref.GPU -> listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())
                InferenceBackendPref.CPU -> listOf("CPU" to Backend.CPU())
            }

            var lastError: Throwable? = null
            for ((backendLabel, backend) in attemptedBackends) {
                try {
                    appendLog("INFO", "Initializing $displayName on $backendLabel backend (window=${modelMaxContextTokens} tok)...")
                    val config = EngineConfig(
                        modelPath = modelPath,
                        backend = backend,
                        maxNumTokens = modelMaxContextTokens,
                        cacheDir = context.cacheDir.path
                    )
                    val newEngine = Engine(config)
                    newEngine.initialize()
                    engine = newEngine
                    val elapsed = System.currentTimeMillis() - loadStart
                    val finalLabel = if (backendPref == InferenceBackendPref.GPU && backendLabel == "CPU") {
                        "CPU (Fallback from GPU)"
                    } else {
                        backendLabel
                    }
                    appendLog("INFO", "Model ready on $finalLabel in ${elapsed} ms")
                    _metrics.update {
                        readMemorySnapshot(it).copy(
                            phase = EnginePhase.READY,
                            loadedModelPath = modelPath,
                            loadedModelName = displayName,
                            loadedBackendPref = backendPref,
                            activeBackend = finalLabel,
                            contextWindowTokens = modelMaxContextTokens,
                            lastLoadTimeMs = elapsed,
                            errorMessage = null
                        )
                    }
                    return@withLock Result.success(Unit)
                } catch (t: Throwable) {
                    lastError = t
                    appendLog("WARN", "$backendLabel init failed: ${t.message ?: t::class.simpleName}")
                }
            }

            val failMsg = lastError?.message ?: "Unable to initialize LiteRT-LM engine."
            appendLog("ERROR", "Engine load failed: $failMsg")
            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = EnginePhase.ERROR,
                    loadedModelPath = null,
                    loadedBackendPref = null,
                    activeBackend = "Unloaded",
                    errorMessage = failMsg
                )
            }
            Result.failure(lastError ?: IllegalStateException(failMsg))
        }
    }

    suspend fun generateStreaming(
        systemInstruction: String,
        historyMessages: List<Pair<String, String>>,
        userPrompt: String,
        settings: AppSettings,
        options: GenerationOptions = GenerationOptions(),
        onChunk: suspend (String) -> Unit
    ): GenerationResult = withContext(dispatcher) {
        mutex.withLock {
            val activeEngine = engine
            if (activeEngine == null) {
                return@withLock GenerationResult(
                    text = "",
                    ttftMs = 0L,
                    tokensPerSec = 0f,
                    error = "No offline model is loaded. Open Settings -> Model Manager to import or download Gemma 4 E4B."
                )
            }

            isGeneratingFlag = true
            _metrics.update { readMemorySnapshot(it).copy(phase = EnginePhase.GENERATING, errorMessage = null) }

            val effectiveTemp = if (options.useCodingPreset && settings.codingPresetEnabled) {
                settings.codingTemperature.toDouble()
            } else {
                settings.temperature.toDouble()
            }
            val effectiveTopK = if (options.useCodingPreset && settings.codingPresetEnabled) {
                settings.codingTopK
            } else {
                settings.topK
            }
            val effectiveTopP = if (options.useCodingPreset && settings.codingPresetEnabled) {
                settings.codingTopP.toDouble()
            } else {
                settings.topP.toDouble()
            }
            val samplerConfig = SamplerConfig(
                topK = effectiveTopK,
                topP = effectiveTopP,
                temperature = effectiveTemp
            )

            try {
                runAttemptLoopWithOverflowRetry(
                    windowTokens = modelMaxContextTokens,
                    reservedOutputTokens = options.reservedOutputTokens,
                    systemInstruction = systemInstruction,
                    historyMessages = historyMessages,
                    userPrompt = userPrompt,
                    onAttempt = { attempt, fitted, attemptOutputReserve ->
                        executeSingleNativeAttempt(
                            activeEngine = activeEngine,
                            fitted = fitted,
                            samplerConfig = samplerConfig,
                            maxOutputTokens = attemptOutputReserve,
                            options = options,
                            codingPresetActive = options.useCodingPreset && settings.codingPresetEnabled,
                            effectiveTemp = effectiveTemp,
                            attemptIndex = attempt,
                            onChunk = onChunk
                        )
                    }
                )
            } catch (e: CancellationException) {
                runCatching { conversation?.cancelProcess() }
                appendLog("INFO", "Generation cancelled by user")
                _metrics.update { readMemorySnapshot(it).copy(phase = EnginePhase.READY) }
                GenerationResult(
                    text = "",
                    ttftMs = 0L,
                    tokensPerSec = 0f,
                    cancelled = true
                )
            } finally {
                isGeneratingFlag = false
            }
        }
    }

    @OptIn(ExperimentalApi::class)
    private suspend fun executeSingleNativeAttempt(
        activeEngine: Engine,
        fitted: TokenBudget.FittedConversation,
        samplerConfig: SamplerConfig,
        maxOutputTokens: Int,
        options: GenerationOptions,
        codingPresetActive: Boolean,
        effectiveTemp: Double,
        attemptIndex: Int,
        onChunk: suspend (String) -> Unit
    ): GenerationResult {
        val startMs = System.currentTimeMillis()
        var firstTokenMs = 0L
        var chunkCount = 0
        val accumulated = StringBuilder()
        val guard = RepetitionGuard(maxOutputChars = options.maxOutputChars)
        var abortReason: String? = null

        conversation?.close()
        conversation = null

        var activeFitted = fitted
        val initialHistory = activeFitted.historyMessages.mapNotNull { (role, text) ->
            val trimmed = text.trim()
            if (trimmed.isEmpty()) null
            else if (role == "user") Message.user(trimmed)
            else Message.model(trimmed)
        }

        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(activeFitted.systemInstruction),
            initialMessages = initialHistory,
            samplerConfig = samplerConfig
        )

        var activeConv = activeEngine.createConversation(convConfig)
        conversation = activeConv

        // Runtime token check when Conversation.getTokenCount() is available:
        val runtimeBaseTokens = runCatching { activeConv.getTokenCount() }.getOrElse { -1 }
        val estPromptTokens = TokenBudget.estimateTokens(activeFitted.userPrompt)
        val inputCap = TokenBudget.computeEffectiveInputLimit(modelMaxContextTokens, maxOutputTokens)
        if (runtimeBaseTokens > 0 && runtimeBaseTokens + estPromptTokens > inputCap) {
            appendLog(
                "WARN",
                "Runtime token check ($runtimeBaseTokens + ~$estPromptTokens > $inputCap); dropping old history & tightening prompt."
            )
            activeConv.close()
            conversation = null
            activeFitted = TokenBudget.fitToWindow(
                systemInstruction = activeFitted.systemInstruction,
                historyMessages = emptyList(),
                userPrompt = activeFitted.userPrompt,
                maxTotalInputTokens = (inputCap - 160).coerceAtLeast(600)
            )
            activeConv = activeEngine.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(activeFitted.systemInstruction),
                    initialMessages = emptyList(),
                    samplerConfig = samplerConfig
                )
            )
            conversation = activeConv
        }

        val usedInputTokens = if (runtimeBaseTokens > 0) {
            runtimeBaseTokens + TokenBudget.estimateTokens(activeFitted.userPrompt) + 20
        } else {
            activeFitted.estimatedInputTokens
        }
        val dynamicOutputBudget = if (attemptIndex == 0) {
            TokenBudget.computeDynamicOutputBudget(
                contextWindowTokens = modelMaxContextTokens,
                estimatedUsedInputTokens = usedInputTokens,
                requestedOutputTokens = maxOutputTokens,
                useCodingHeadroom = codingPresetActive || options.maxOutputChars >= 20_000
            )
        } else {
            maxOutputTokens.coerceAtMost((modelMaxContextTokens - usedInputTokens - 96).coerceAtLeast(384))
        }

        return try {
            try {
                activeConv.sendMessageAsync(
                    text = activeFitted.userPrompt,
                    maxOutputToken = dynamicOutputBudget
                ).collect { chunk ->
                    val piece = chunk.toString()
                    if (piece.isNotEmpty()) {
                        if (firstTokenMs == 0L) {
                            firstTokenMs = System.currentTimeMillis() - startMs
                        }
                        chunkCount++
                        accumulated.append(piece)
                        if (options.enableRepetitionGuard) {
                            val verdict = guard.check(accumulated.toString())
                            if (verdict.shouldAbort) {
                                abortReason = verdict.reason
                                runCatching { activeConv.cancelProcess() }
                                throw GuardAbortException(verdict.reason ?: "Generation halted by guard")
                            }
                        }
                        onChunk(accumulated.toString())
                    }
                }
            } catch (_: GuardAbortException) {
                appendLog("WARN", "Aborted generation: ${abortReason ?: "guard triggered"}")
            }

            val benchmark = runCatching { activeConv.getBenchmarkInfo() }.getOrNull()
            val realTtftMs = if (benchmark != null && benchmark.timeToFirstTokenInSecond > 0.0) {
                (benchmark.timeToFirstTokenInSecond * 1000.0).toLong()
            } else {
                firstTokenMs
            }

            val measuredDecodeMs = (System.currentTimeMillis() - startMs - firstTokenMs).coerceAtLeast(1L)
            val realDecodeTokens = benchmark?.lastDecodeTokenCount?.takeIf { it > 0 } ?: 0
            val realPrefillTokens = benchmark?.lastPrefillTokenCount?.takeIf { it > 0 }
                ?: runtimeBaseTokens.takeIf { it > 0 }
                ?: activeFitted.estimatedInputTokens

            val tps: Float
            val telemetrySrc: String
            if (benchmark != null && benchmark.lastDecodeTokensPerSecond > 0.0) {
                tps = benchmark.lastDecodeTokensPerSecond.toFloat()
                telemetrySrc = "LiteRT-LM BenchmarkInfo"
            } else if (realDecodeTokens > 0) {
                tps = (realDecodeTokens * 1000f) / measuredDecodeMs.toFloat()
                telemetrySrc = "LiteRT-LM TokenCount"
            } else {
                tps = (chunkCount * 1000f) / measuredDecodeMs.toFloat()
                telemetrySrc = "Measured Chunks (Token count unavailable)"
            }

            val presetTag = if (codingPresetActive) {
                "coding(${"%.2f".format(effectiveTemp)})"
            } else {
                "chat(${"%.2f".format(effectiveTemp)})"
            }
            appendLog(
                "INFO",
                "Done [$presetTag, try=${attemptIndex + 1}] prefill=$realPrefillTokens decode=$realDecodeTokens | TTFT ${realTtftMs}ms | ${"%.1f".format(tps)} tok/s [$telemetrySrc]"
            )

            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = EnginePhase.READY,
                    lastTtftMs = realTtftMs,
                    lastTokensPerSec = tps,
                    lastPrefillTokens = realPrefillTokens,
                    lastDecodeTokens = realDecodeTokens,
                    telemetrySource = telemetrySrc,
                    errorMessage = null
                )
            }

            GenerationResult(
                text = accumulated.toString(),
                ttftMs = realTtftMs,
                tokensPerSec = tps,
                prefillTokens = realPrefillTokens,
                decodeTokens = realDecodeTokens,
                abortedReason = abortReason,
                overflowRetriesUsed = attemptIndex
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val msg = t.message ?: "Inference error"
            appendLog("ERROR", "Inference attempt ${attemptIndex + 1} failed: $msg")
            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = if (engine != null) EnginePhase.READY else EnginePhase.ERROR,
                    errorMessage = msg
                )
            }
            GenerationResult(
                text = accumulated.toString(),
                ttftMs = firstTokenMs,
                tokensPerSec = 0f,
                error = msg,
                overflowRetriesUsed = attemptIndex
            )
        }
    }

    private class GuardAbortException(message: String) : RuntimeException(message)

    fun cancelActiveGeneration() {
        engineScope.launch {
            runCatching { conversation?.cancelProcess() }
        }
    }

    suspend fun unloadModel() = withContext(dispatcher) {
        mutex.withLock {
            releaseInternal()
            appendLog("INFO", "Model unloaded safely")
        }
    }

    private suspend fun releaseInternal() {
        while (isGeneratingFlag) {
            runCatching { conversation?.cancelProcess() }
            delay(80)
        }
        runCatching { conversation?.close() }
        conversation = null
        runCatching { engine?.close() }
        engine = null
        _metrics.update {
            readMemorySnapshot(it).copy(
                phase = EnginePhase.UNLOADED,
                loadedModelPath = null,
                loadedModelName = "None",
                loadedBackendPref = null,
                activeBackend = "Unloaded",
                telemetrySource = "Idle"
            )
        }
    }

    fun shutdown() {
        engineScope.launch {
            mutex.withLock { releaseInternal() }
            executor.shutdown()
        }.invokeOnCompletion {
            engineScope.cancel()
        }
    }

    private fun getMemoryInfo(): ActivityManager.MemoryInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }

    private fun readMemorySnapshot(current: EngineMetrics): EngineMetrics {
        val mi = getMemoryInfo()
        return current.copy(
            availableRamMb = mi.availMem / (1024L * 1024L),
            totalRamMb = mi.totalMem / (1024L * 1024L)
        )
    }

    private fun appendLog(level: String, entry: String) {
        diagnosticLogger.log(level, "InferenceEngine", entry)
        _metrics.update {
            it.copy(recentLogs = diagnosticLogger.readRecentLogs(40))
        }
    }

    companion object {
        /**
         * Shared overflow-retry orchestrator used by LocalInferenceEngine and testable cleanly offline.
         * Automatically compacts prompts and drops stale history on context-overflow failures.
         */
        suspend fun runAttemptLoopWithOverflowRetry(
            windowTokens: Int,
            reservedOutputTokens: Int,
            systemInstruction: String,
            historyMessages: List<Pair<String, String>>,
            userPrompt: String,
            maxOverflowRetries: Int = 2,
            onAttempt: suspend (
                attemptIndex: Int,
                fitted: TokenBudget.FittedConversation,
                attemptOutputReserve: Int
            ) -> GenerationResult
        ): GenerationResult {
            var lastResult = GenerationResult(text = "", ttftMs = 0L, tokensPerSec = 0f, error = "No attempt executed")
            val baseInputLimit = TokenBudget.computeEffectiveInputLimit(windowTokens, reservedOutputTokens)

            for (attempt in 0..maxOverflowRetries) {
                val scale = when (attempt) {
                    0 -> 1.0f
                    1 -> 0.65f
                    else -> 0.42f
                }
                val attemptInputCap = (baseInputLimit * scale).toInt().coerceAtLeast(520)
                val attemptHistory = if (attempt == 0) historyMessages else emptyList()
                val attemptOutputReserve = if (attempt == 0) {
                    reservedOutputTokens
                } else {
                    (reservedOutputTokens * 0.75f).toInt().coerceAtLeast(384)
                }

                val fitted = TokenBudget.fitToWindow(
                    systemInstruction = systemInstruction,
                    historyMessages = attemptHistory,
                    userPrompt = userPrompt,
                    maxTotalInputTokens = attemptInputCap
                )
                val res = onAttempt(attempt, fitted, attemptOutputReserve)
                lastResult = res.copy(overflowRetriesUsed = attempt)

                if (res.cancelled || res.error == null || !TokenBudget.isContextOverflowError(res.error)) {
                    return lastResult
                }
            }
            return lastResult
        }
    }
}
