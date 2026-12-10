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
    val isRecommendedForS25Ultra: Boolean = false
)

data class InstalledModelInfo(
    val id: String,
    val displayName: String,
    val fileName: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val sha256Short: String = "",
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
            InstalledModelInfo(
                id = catalogMatch?.id ?: "custom:${file.name}",
                displayName = catalogMatch?.displayName ?: file.name.removeSuffix(".litertlm"),
                fileName = file.name,
                absolutePath = file.absolutePath,
                sizeBytes = file.length(),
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

    suspend fun importModelFromUri(uri: Uri): Result<InstalledModelInfo> = withContext(Dispatchers.IO) {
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

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        val msg = "Download failed (HTTP ${response.code}). Ensure internet is connected or import the .litertlm file locally."
                        _downloadState.value = ModelDownloadState(error = msg)
                        return@withContext Result.failure(IllegalStateException(msg))
                    }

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

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    return@withContext Result.failure(IllegalStateException("Could not save downloaded model file."))
                }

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

    suspend fun computeSha256Prefix(filePath: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            FileInputStream(File(filePath)).use { input ->
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().take(8).joinToString("") { "%02x".format(it) }
        }.getOrDefault("unavailable")
    }

    fun deleteModel(fileName: String): Boolean {
        val target = File(modelsDir, fileName)
        val part = File(modelsDir, "$fileName.part")
        part.delete()
        val deleted = !target.exists() || target.delete()
        refreshInstalledModels()
        return deleted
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
