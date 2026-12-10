package com.example.ai

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class CatalogModel(
    val id: String,
    val displayName: String,
    val family: String,
    val fileName: String,
    val repoId: String,
    val downloadUrl: String,
    val expectedSizeLabel: String,
    val approxBytes: Long,
    val recommendedRamGb: Int,
    val description: String,
    val expectedSha256: String? = null,
    val isRecommendedForS25Ultra: Boolean = false
)

enum class ChecksumStatus {
    VERIFIED_MATCH,
    COMPUTED_UNVERIFIED,
    MISMATCH,
    INVALID_PAYLOAD
}

data class ModelIntegrityResult(
    val filePath: String,
    val sha256Full: String,
    val expectedSha256: String?,
    val sizeBytes: Long,
    val headerValid: Boolean,
    val status: ChecksumStatus,
    val message: String
) {
    val isAcceptable: Boolean
        get() = headerValid && status != ChecksumStatus.MISMATCH && status != ChecksumStatus.INVALID_PAYLOAD
}

data class InstalledModelInfo(
    val id: String,
    val displayName: String,
    val fileName: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val sha256Short: String = "",
    val sha256Full: String = "",
    val isCatalogModel: Boolean
)

data class ModelDownloadState(
    val modelId: String? = null,
    val fileName: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val isDownloading: Boolean = false,
    val isImporting: Boolean = false,
    val error: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

class ModelManager(
    private val context: Context,
    private val httpClient: OkHttpClient
) {
    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }

    val catalog: List<CatalogModel> = listOf(
        CatalogModel(
            id = "gemma-4-e4b-it",
            displayName = "Gemma 4 E4B Instruct",
            family = "Gemma 4 (.litertlm)",
            fileName = "gemma-4-E4B-it.litertlm",
            repoId = "litert-community/gemma-4-E4B-it-litert-lm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            expectedSizeLabel = "~3.65 GB",
            approxBytes = 3_650_000_000L,
            recommendedRamGb = 8,
            description = "Primary offline model for Galaxy S25 Ultra (12 GB RAM). Strong reasoning, coding, HTML5 game generation, and instruction following.",
            isRecommendedForS25Ultra = true
        ),
        CatalogModel(
            id = "gemma-4-e2b-it",
            displayName = "Gemma 4 E2B Instruct",
            family = "Gemma 4 (.litertlm)",
            fileName = "gemma-4-E2B-it.litertlm",
            repoId = "litert-community/gemma-4-E2B-it-litert-lm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            expectedSizeLabel = "~2.60 GB",
            approxBytes = 2_600_000_000L,
            recommendedRamGb = 6,
            description = "Lighter Gemma 4 sibling with faster load time and lower memory footprint."
        ),
        CatalogModel(
            id = "qwen3-0.6b",
            displayName = "Qwen3 0.6B",
            family = "Qwen3 (.litertlm)",
            fileName = "Qwen3-0.6B.litertlm",
            repoId = "litert-community/Qwen3-0.6B",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            expectedSizeLabel = "~0.61 GB",
            approxBytes = 610_000_000L,
            recommendedRamGb = 3,
            description = "Compact model useful for rapid smoke tests and low-memory fallback."
        )
    )

    private val _installedModels = MutableStateFlow<List<InstalledModelInfo>>(emptyList())
    val installedModels: StateFlow<List<InstalledModelInfo>> = _installedModels.asStateFlow()

    private val _downloadState = MutableStateFlow(ModelDownloadState())
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private var activeDownloadJob: Job? = null

    init {
        refreshInstalledModels()
    }

    fun refreshInstalledModels() {
        // Clean up orphaned interrupted .importing temp files (> 5 min old or on startup)
        modelsDir.listFiles { file ->
            file.isFile && file.name.endsWith(".importing") &&
                (System.currentTimeMillis() - file.lastModified() > 300_000L || !_downloadState.value.isImporting)
        }?.forEach { it.delete() }

        val files = modelsDir.listFiles { file ->
            file.isFile && file.name.endsWith(".litertlm", ignoreCase = true) && file.length() > 0L
        }?.sortedByDescending { it.lastModified() } ?: emptyList()

        _installedModels.value = files.map { file ->
            val catalogMatch = catalog.firstOrNull { it.fileName.equals(file.name, ignoreCase = true) }
            val sidecarSha = readShaSidecar(file.absolutePath).orEmpty()
            InstalledModelInfo(
                id = catalogMatch?.id ?: "custom:${file.name}",
                displayName = catalogMatch?.displayName ?: file.name.removeSuffix(".litertlm"),
                fileName = file.name,
                absolutePath = file.absolutePath,
                sizeBytes = file.length(),
                sha256Short = sidecarSha.take(16),
                sha256Full = sidecarSha,
                isCatalogModel = catalogMatch != null
            )
        }
    }

    fun resolveModelPath(activeModelId: String, customModelPath: String): String? {
        if (customModelPath.isNotBlank() && File(customModelPath).exists()) {
            return customModelPath
        }
        val match = _installedModels.value.firstOrNull { it.id == activeModelId }
        if (match != null && File(match.absolutePath).exists()) {
            return match.absolutePath
        }
        return _installedModels.value.firstOrNull()?.absolutePath
    }

    fun getAvailableStorageBytes(): Long {
        val stat = StatFs(modelsDir.absolutePath)
        return stat.availableBytes
    }

    suspend fun importModelFromUri(
        uri: Uri,
        expectedSha256: String? = null
    ): Result<InstalledModelInfo> = withContext(Dispatchers.IO) {
        val tempHolder = mutableListOf<File>()
        try {
            val rawName = queryDisplayName(uri) ?: "imported_model_${System.currentTimeMillis()}.litertlm"
            val fileName = rawName.substringAfterLast('/').substringAfterLast('\\').replace("..", "_")
            if (!fileName.endsWith(".litertlm", ignoreCase = true)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Unsupported model file '$fileName'. Please select a .litertlm bundle.")
                )
            }

            val reportedSize = queryFileSize(uri)
            val avail = getAvailableStorageBytes()
            if (reportedSize > 0L && reportedSize + 100_000_000L > avail) {
                return@withContext Result.failure(
                    IllegalStateException("Insufficient internal storage. Need ${(reportedSize / (1024 * 1024))} MB, available ${(avail / (1024 * 1024))} MB.")
                )
            }

            _downloadState.value = ModelDownloadState(
                modelId = "custom:$fileName",
                fileName = fileName,
                downloadedBytes = 0L,
                totalBytes = reportedSize,
                isImporting = true
            )

            val destFile = File(modelsDir, fileName)
            val tempFile = File(modelsDir, "$fileName.importing")
            tempHolder.add(tempFile)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var copied = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        copied += read
                        _downloadState.update { it.copy(downloadedBytes = copied) }
                    }
                    output.flush()
                }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to read selected file URI."))

            if (tempFile.length() < 1024L * 1024L) {
                tempFile.delete()
                return@withContext Result.failure(IllegalArgumentException("Imported file is too small to be a valid .litertlm model."))
            }

            val catalogExpected = catalog.firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }?.expectedSha256
            val targetExpected = normalizeSha256OrNull(expectedSha256) ?: normalizeSha256OrNull(catalogExpected)
            val integrity = verifyModelIntegrity(tempFile.absolutePath, targetExpected)
            if (!integrity.isAcceptable) {
                tempFile.delete()
                return@withContext Result.failure(SecurityException(integrity.message))
            }

            if (destFile.exists()) destFile.delete()
            val moved = tempFile.renameTo(destFile) || runCatching {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
                true
            }.getOrDefault(false)
            if (!moved) {
                tempFile.delete()
                return@withContext Result.failure(IllegalStateException("Failed to finalize model file in storage."))
            }

            writeShaSidecar(destFile.absolutePath, integrity.sha256Full)
            refreshInstalledModels()
            _downloadState.value = ModelDownloadState()
            val info = _installedModels.value.first { it.fileName == fileName }
            Result.success(info)
        } catch (e: CancellationException) {
            tempHolder.forEach { it.delete() }
            _downloadState.value = ModelDownloadState(error = "Import cancelled.")
            throw e
        } catch (e: Exception) {
            tempHolder.forEach { it.delete() }
            _downloadState.value = ModelDownloadState(error = e.message ?: "Import failed.")
            Result.failure(e)
        }
    }

    suspend fun downloadCatalogModel(model: CatalogModel): Result<InstalledModelInfo> = coroutineScope {
        val job = coroutineContext[Job]
        activeDownloadJob = job
        withContext(Dispatchers.IO) {
            val partFile = File(modelsDir, "${model.fileName}.part")
            val finalFile = File(modelsDir, model.fileName)
            try {
                val avail = getAvailableStorageBytes()
                if (model.approxBytes + 200_000_000L > avail) {
                    val err = "Not enough storage for ${model.displayName}. Available: ${avail / (1024 * 1024)} MB."
                    _downloadState.value = ModelDownloadState(error = err)
                    return@withContext Result.failure(IllegalStateException(err))
                }

                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val requestBuilder = Request.Builder().url(model.downloadUrl)
                if (existingBytes > 0L) {
                    requestBuilder.addHeader("Range", "bytes=$existingBytes-")
                }

                _downloadState.value = ModelDownloadState(
                    modelId = model.id,
                    fileName = model.fileName,
                    downloadedBytes = existingBytes,
                    totalBytes = model.approxBytes,
                    isDownloading = true
                )

                var remoteExpectedSha: String? = null
                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        val msg = "Download failed (HTTP ${response.code}). Ensure internet is connected or import the .litertlm file locally."
                        _downloadState.value = ModelDownloadState(error = msg)
                        return@withContext Result.failure(IllegalStateException(msg))
                    }

                    // Hugging Face LFS responses provide exact file SHA-256 in x-linked-etag / etag
                    remoteExpectedSha = normalizeSha256OrNull(response.header("x-linked-etag"))
                        ?: normalizeSha256OrNull(response.header("ETag"))

                    val isResume = response.code == 206
                    val contentLen = response.body?.contentLength() ?: -1L
                    val total = if (isResume && contentLen > 0) existingBytes + contentLen else if (contentLen > 0) contentLen else model.approxBytes
                    var downloaded = if (isResume) existingBytes else 0L

                    _downloadState.update { it.copy(totalBytes = total, downloadedBytes = downloaded) }

                    val body = response.body ?: return@withContext Result.failure(IllegalStateException("Empty response body"))
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, isResume).use { output ->
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                _downloadState.update { it.copy(downloadedBytes = downloaded) }
                            }
                            output.flush()
                        }
                    }
                }

                val expectedHash = normalizeSha256OrNull(model.expectedSha256) ?: remoteExpectedSha
                val integrity = verifyModelIntegrity(partFile.absolutePath, expectedHash)
                if (!integrity.isAcceptable) {
                    partFile.delete()
                    _downloadState.value = ModelDownloadState(error = integrity.message)
                    return@withContext Result.failure(SecurityException(integrity.message))
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    return@withContext Result.failure(IllegalStateException("Could not save downloaded model file."))
                }

                writeShaSidecar(finalFile.absolutePath, integrity.sha256Full)
                refreshInstalledModels()
                _downloadState.value = ModelDownloadState()
                val installed = _installedModels.value.first { it.fileName == model.fileName }
                Result.success(installed)
            } catch (e: CancellationException) {
                _downloadState.update { it.copy(isDownloading = false, error = "Download paused/cancelled (partial file kept for resume).") }
                throw e
            } catch (e: Exception) {
                _downloadState.update { it.copy(isDownloading = false, error = e.message ?: "Download error") }
                Result.failure(e)
            } finally {
                activeDownloadJob = null
            }
        }
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
    }

    suspend fun verifyModelIntegrity(
        filePath: String,
        expectedSha256: String? = null
    ): ModelIntegrityResult = withContext(Dispatchers.IO) {
        val file = File(filePath)
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return@withContext ModelIntegrityResult(
                filePath = filePath,
                sha256Full = "",
                expectedSha256 = expectedSha256,
                sizeBytes = 0L,
                headerValid = false,
                status = ChecksumStatus.INVALID_PAYLOAD,
                message = "Model file missing or empty at $filePath"
            )
        }

        val headerValid = hasPlausibleModelHeader(file)
        if (!headerValid) {
            return@withContext ModelIntegrityResult(
                filePath = filePath,
                sha256Full = computeSha256Full(filePath),
                expectedSha256 = expectedSha256,
                sizeBytes = file.length(),
                headerValid = false,
                status = ChecksumStatus.INVALID_PAYLOAD,
                message = "Rejected corrupt or non-model payload (HTML/JSON error response detected)."
            )
        }

        val actualSha = computeSha256Full(filePath)
        val normalizedExpected = normalizeSha256OrNull(expectedSha256)
            ?: normalizeSha256OrNull(
                catalog.firstOrNull { it.fileName.equals(file.name, ignoreCase = true) }?.expectedSha256
            )

        if (normalizedExpected != null) {
            val matched = actualSha.equals(normalizedExpected, ignoreCase = true)
            return@withContext ModelIntegrityResult(
                filePath = filePath,
                sha256Full = actualSha,
                expectedSha256 = normalizedExpected,
                sizeBytes = file.length(),
                headerValid = true,
                status = if (matched) ChecksumStatus.VERIFIED_MATCH else ChecksumStatus.MISMATCH,
                message = if (matched) {
                    "SHA-256 verified match (${actualSha.take(16)}…)"
                } else {
                    "SHA-256 checksum mismatch! Expected ${normalizedExpected.take(16)}…, got ${actualSha.take(16)}…"
                }
            )
        }

        writeShaSidecar(filePath, actualSha)
        ModelIntegrityResult(
            filePath = filePath,
            sha256Full = actualSha,
            expectedSha256 = null,
            sizeBytes = file.length(),
            headerValid = true,
            status = ChecksumStatus.COMPUTED_UNVERIFIED,
            message = "Payload header valid • SHA-256 computed (${actualSha.take(16)}…), no published hash to compare against."
        )
    }

    suspend fun computeSha256Full(filePath: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            FileInputStream(File(filePath)).use { input ->
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("unavailable")
    }

    suspend fun computeSha256Prefix(filePath: String): String {
        val full = computeSha256Full(filePath)
        return if (full == "unavailable") full else full.take(16)
    }

    fun deleteModel(fileName: String): Boolean {
        val target = File(modelsDir, fileName)
        val part = File(modelsDir, "$fileName.part")
        val sidecar = File(modelsDir, "$fileName.sha256")
        part.delete()
        sidecar.delete()
        val deleted = !target.exists() || target.delete()
        refreshInstalledModels()
        return deleted
    }

    private fun hasPlausibleModelHeader(file: File): Boolean {
        if (file.length() < 16L) return false
        val prefixBytes = ByteArray(minOf(256, file.length().toInt()))
        FileInputStream(file).use { input ->
            val read = input.read(prefixBytes)
            if (read <= 0) return false
        }
        val text = String(prefixBytes, Charsets.UTF_8).trimStart().lowercase()
        if (text.startsWith("<!doctype") || text.startsWith("<html") || text.startsWith("{\"error") || text.startsWith("access denied")) {
            return false
        }
        return true
    }

    private fun normalizeSha256OrNull(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removeSurrounding("\"").removePrefix("W/").removeSurrounding("\"").lowercase()
        return if (cleaned.length == 64 && cleaned.all { it in '0'..'9' || it in 'a'..'f' }) cleaned else null
    }

    private fun writeShaSidecar(modelPath: String, sha256Full: String) {
        if (sha256Full.length == 64) {
            runCatching { File("$modelPath.sha256").writeText(sha256Full, Charsets.UTF_8) }
        }
    }

    private fun readShaSidecar(modelPath: String): String? {
        val f = File("$modelPath.sha256")
        if (!f.exists()) return null
        return normalizeSha256OrNull(runCatching { f.readText(Charsets.UTF_8) }.getOrNull())
    }

    private fun queryDisplayName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun queryFileSize(uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0) return cursor.getLong(idx)
            }
        }
        return -1L
    }
}
