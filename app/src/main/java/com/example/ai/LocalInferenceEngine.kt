package com.example.ai

import android.app.ActivityManager
import android.content.Context
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InferenceBackendPref
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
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
    val activeBackend: String = "Unloaded",
    val lastLoadTimeMs: Long = 0L,
    val lastTtftMs: Long = 0L,
    val lastTokensPerSec: Float = 0f,
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val errorMessage: String? = null,
    val recentLogs: List<String> = emptyList()
)

data class GenerationOptions(
    val useCodingPreset: Boolean = false,
    val maxOutputChars: Int = 14_000,
    val enableRepetitionGuard: Boolean = true
)

data class GenerationResult(
    val text: String,
    val ttftMs: Long,
    val tokensPerSec: Float,
    val cancelled: Boolean = false,
    val abortedReason: String? = null,
    val error: String? = null
)

/**
 * Genuine on-device inference engine powered by Google's LiteRT-LM (`com.google.ai.edge.litertlm`).
 * Owns Engine and Conversation strictly on a dedicated single-thread executor + Mutex.
 * Never simulates AI responses or silently falls back to cloud APIs.
 */
class LocalInferenceEngine(private val context: Context) {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiteRT-LM-EngineThread").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var activeSystemInstruction: String = ""

    @Volatile
    private var isGeneratingFlag = false

    private val _metrics = MutableStateFlow(readMemorySnapshot(EngineMetrics()))
    val metrics: StateFlow<EngineMetrics> = _metrics.asStateFlow()

    fun refreshSystemMemory() {
        _metrics.update { readMemorySnapshot(it) }
    }

    suspend fun loadModel(
        modelPath: String,
        displayName: String,
        backendPref: InferenceBackendPref
    ): Result<Unit> = withContext(dispatcher) {
        mutex.withLock {
            val current = _metrics.value
            if (current.phase == EnginePhase.READY && current.loadedModelPath == modelPath) {
                return@withLock Result.success(Unit)
            }

            val file = File(modelPath)
            if (!file.exists() || file.length() <= 0L) {
                val msg = "Model file missing at $modelPath"
                appendLog("Load failed: $msg")
                _metrics.update {
                    readMemorySnapshot(it).copy(phase = EnginePhase.ERROR, errorMessage = msg)
                }
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val memInfo = getMemoryInfo()
            val availMb = memInfo.availMem / (1024L * 1024L)
            if (memInfo.lowMemory || availMb < 1200L) {
                appendLog("Low memory warning before load: ${availMb} MB available")
            }

            releaseInternal()
            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = EnginePhase.LOADING,
                    loadedModelName = displayName,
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
                    appendLog("Initializing $displayName on $backendLabel backend...")
                    val config = EngineConfig(
                        modelPath = modelPath,
                        backend = backend,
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
                    appendLog("Model ready on $finalLabel in ${elapsed} ms")
                    _metrics.update {
                        readMemorySnapshot(it).copy(
                            phase = EnginePhase.READY,
                            loadedModelPath = modelPath,
                            loadedModelName = displayName,
                            activeBackend = finalLabel,
                            lastLoadTimeMs = elapsed,
                            errorMessage = null
                        )
                    }
                    return@withLock Result.success(Unit)
                } catch (t: Throwable) {
                    lastError = t
                    appendLog("$backendLabel init failed: ${t.message ?: t::class.simpleName}")
                }
            }

            val failMsg = lastError?.message ?: "Unable to initialize LiteRT-LM engine."
            _metrics.update {
                readMemorySnapshot(it).copy(
                    phase = EnginePhase.ERROR,
                    loadedModelPath = null,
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

            val startMs = System.currentTimeMillis()
            var firstTokenMs = 0L
            var chunkCount = 0
            val accumulated = StringBuilder()
            val guard = RepetitionGuard(maxOutputChars = options.maxOutputChars)
            var abortReason: String? = null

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

            try {
                // Recreate conversation cleanly with token-budgeted system instruction + recent history
                conversation?.close()
                conversation = null

                val fitted = TokenBudget.fitToWindow(
                    systemInstruction = systemInstruction,
                    historyMessages = historyMessages,
                    userPrompt = userPrompt,
                    maxTotalInputTokens = TokenBudget.SAFE_MAX_INPUT_TOKENS
                )
                if (fitted.wasTrimmed) {
                    appendLog("Compacted prompt to ~${fitted.estimatedInputTokens} input tokens to stay safely within 4096 KV limit.")
                }

                val initialHistory = fitted.historyMessages.mapNotNull { (role, text) ->
                    val trimmed = text.trim()
                    if (trimmed.isEmpty()) null
                    else if (role == "user") Message.user(trimmed)
                    else Message.model(trimmed)
                }

                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(fitted.systemInstruction),
                    initialMessages = initialHistory,
                    samplerConfig = SamplerConfig(
                        topK = effectiveTopK,
                        topP = effectiveTopP,
                        temperature = effectiveTemp
                    )
                )

                val activeConv = activeEngine.createConversation(convConfig)
                conversation = activeConv
                activeSystemInstruction = fitted.systemInstruction

                try {
                    activeConv.sendMessageAsync(fitted.userPrompt).collect { chunk ->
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
                    appendLog("Aborted generation: ${abortReason ?: "guard triggered"}")
                }

                val totalDecodeMs = (System.currentTimeMillis() - startMs - firstTokenMs).coerceAtLeast(1L)
                val approxTokens = (accumulated.length / 4.0f).coerceAtLeast(chunkCount.toFloat())
                val tps = (approxTokens * 1000f) / totalDecodeMs.toFloat()

                val presetTag = if (options.useCodingPreset && settings.codingPresetEnabled) "coding(${"%.2f".format(effectiveTemp)})" else "chat(${"%.2f".format(effectiveTemp)})"
                appendLog("Generated ~${approxTokens.toInt()} tok [$presetTag] | TTFT ${firstTokenMs}ms | ${"%.1f".format(tps)} tok/s")
                _metrics.update {
                    readMemorySnapshot(it).copy(
                        phase = EnginePhase.READY,
                        lastTtftMs = firstTokenMs,
                        lastTokensPerSec = tps,
                        errorMessage = null
                    )
                }

                GenerationResult(
                    text = accumulated.toString(),
                    ttftMs = firstTokenMs,
                    tokensPerSec = tps,
                    abortedReason = abortReason
                )
            } catch (e: CancellationException) {
                runCatching { conversation?.cancelProcess() }
                appendLog("Generation cancelled by user")
                _metrics.update { readMemorySnapshot(it).copy(phase = EnginePhase.READY) }
                GenerationResult(
                    text = accumulated.toString(),
                    ttftMs = firstTokenMs,
                    tokensPerSec = 0f,
                    cancelled = true
                )
            } catch (t: Throwable) {
                val msg = t.message ?: "Inference error"
                appendLog("Inference error: $msg")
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
                    error = msg
                )
            } finally {
                isGeneratingFlag = false
            }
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
            appendLog("Model unloaded safely")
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
                activeBackend = "Unloaded"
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

    private fun appendLog(entry: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        _metrics.update {
            val updated = (listOf("[$stamp] $entry") + it.recentLogs).take(40)
            it.copy(recentLogs = updated)
        }
    }
}
