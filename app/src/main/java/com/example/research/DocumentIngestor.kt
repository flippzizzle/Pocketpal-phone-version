package com.example.research

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater

data class IngestedDocument(
    val fileName: String,
    val mimeType: String,
    val extractedText: String,
    val chunks: List<String>,
    val sizeBytes: Long
)

object DocumentIngestor {

    private const val MAX_RAW_BYTES = 1_500_000
    private const val MAX_EXTRACTED_CHARS = 24_000

    fun ingestFromUri(context: Context, uri: Uri): Result<IngestedDocument> {
        return runCatching {
            val resolver = context.contentResolver
            val mimeType = resolver.getType(uri) ?: "text/plain"
            val displayName = queryDisplayName(context, uri) ?: "uploaded_document.txt"

            val rawBytes = resolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0
                while (total < MAX_RAW_BYTES) {
                    val read = input.read(buffer, 0, minOf(buffer.size, MAX_RAW_BYTES - total))
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    total += read
                }
                out.toByteArray()
            } ?: error("Could not open selected file.")

            if (rawBytes.isEmpty()) error("Selected file is empty.")

            val lowerName = displayName.lowercase()
            val extracted = when {
                lowerName.endsWith(".pdf") || mimeType.equals("application/pdf", ignoreCase = true) -> {
                    extractReadableTextFromPdfBytes(rawBytes).also {
                        if (it.isBlank()) {
                            error("No selectable text found in PDF '$displayName' (it may be scanned images or encrypted).")
                        }
                    }
                }
                lowerName.endsWith(".html") || lowerName.endsWith(".htm") || mimeType.contains("html", ignoreCase = true) -> {
                    val (title, body) = extractReadableTextFromHtml(String(rawBytes, StandardCharsets.UTF_8))
                    if (title.isNotBlank()) "$title\n\n$body" else body
                }
                else -> {
                    val decoded = String(rawBytes, StandardCharsets.UTF_8)
                    val printableRatio = decoded.take(1000).count { !it.isISOControl() || it == '\n' || it == '\r' || it == '\t' }
                        .toFloat() / decoded.take(1000).length.coerceAtLeast(1)
                    if (printableRatio < 0.75f) {
                        error("File '$displayName' appears to be a binary format. Supported formats include TXT, MD, HTML, JSON, CSV, JS/PY/C code, and text PDFs.")
                    }
                    decoded.trim()
                }
            }.take(MAX_EXTRACTED_CHARS).trim()

            if (extracted.isBlank()) error("No readable text content found in '$displayName'.")

            val chunks = chunkForMemory(extracted)
            IngestedDocument(
                fileName = displayName,
                mimeType = mimeType,
                extractedText = extracted,
                chunks = chunks,
                sizeBytes = rawBytes.size.toLong()
            )
        }
    }

    fun chunkForMemory(text: String, maxChunkChars: Int = 1100): List<String> {
        val clean = text.replace("\r\n", "\n").trim()
        if (clean.length <= maxChunkChars) return listOf(clean)

        val paragraphs = clean.split(Regex("\\n{2,}"))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (para in paragraphs) {
            val trimmed = para.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.length > maxChunkChars) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                var idx = 0
                while (idx < trimmed.length) {
                    val end = (idx + maxChunkChars).coerceAtMost(trimmed.length)
                    chunks.add(trimmed.substring(idx, end).trim())
                    idx = end
                }
            } else if (current.length + trimmed.length + 2 > maxChunkChars) {
                chunks.add(current.toString().trim())
                current.clear()
                current.append(trimmed)
            } else {
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(trimmed)
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }
        return chunks
    }

    fun extractReadableTextFromHtml(html: String): Pair<String, String> {
        val titleMatch = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(html)
        val rawTitle = titleMatch?.groupValues?.get(1).orEmpty()
        val cleanTitle = decodeHtmlEntities(rawTitle).replace(Regex("\\s+"), " ").trim()

        var stripped = html
            .replace(Regex("(?is)<script[^>]*>[\\s\\S]*?</script>"), " ")
            .replace(Regex("(?is)<style[^>]*>[\\s\\S]*?</style>"), " ")
            .replace(Regex("(?is)<noscript[^>]*>[\\s\\S]*?</noscript>"), " ")
            .replace(Regex("(?is)<svg[^>]*>[\\s\\S]*?</svg>"), " ")
            .replace(Regex("(?is)</?(?:p|div|li|h[1-6]|tr|br|section|article)[^>]*>"), "\n")
            .replace(Regex("<[^>]+>"), " ")

        stripped = decodeHtmlEntities(stripped)
            .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
            .replace(Regex("\\n[ \\t]*\\n+"), "\n\n")
            .trim()

        return cleanTitle to stripped
    }

    fun extractReadableTextFromPdfBytes(bytes: ByteArray): String {
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        val collected = StringBuilder()

        // 1. Scan direct uncompressed content streams and any FlateDecode compressed streams
        val streamRegex = Regex("stream\\r?\\n([\\s\\S]*?)\\r?\\n?endstream")
        for (match in streamRegex.findAll(latin)) {
            val streamText = match.groupValues[1]
            val candidateContent = if (streamText.contains("BT") && streamText.contains("ET")) {
                streamText
            } else {
                tryInflateStream(streamText.toByteArray(StandardCharsets.ISO_8859_1)) ?: continue
            }
            extractPdfTextOperators(candidateContent, collected)
            if (collected.length >= MAX_EXTRACTED_CHARS) break
        }

        // 2. Fallback: scan top-level BT..ET blocks if stream headers weren't matched
        if (collected.isBlank()) {
            extractPdfTextOperators(latin, collected)
        }

        return collected.toString()
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_EXTRACTED_CHARS)
    }

    private fun tryInflateStream(compressed: ByteArray): String? {
        return runCatching {
            val inflater = Inflater()
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished() && total < 256_000) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, count)
                    total += count
                }
            }
            inflater.end()
            if (out.size() > 0) String(out.toByteArray(), StandardCharsets.ISO_8859_1) else null
        }.getOrNull()
    }

    private fun extractPdfTextOperators(content: String, out: StringBuilder) {
        val btRegex = Regex("BT([\\s\\S]*?)ET")
        val litRegex = Regex("\\(([^()\\\\]*(?:\\\\.[^()\\\\]*)*)\\)\\s*(?:Tj|'|\"|\\]|TJ)?")
        for (bt in btRegex.findAll(content)) {
            val block = bt.groupValues[1]
            var appendedLine = false
            for (lit in litRegex.findAll(block)) {
                val decoded = unescapePdfString(lit.groupValues[1])
                if (decoded.isNotBlank()) {
                    out.append(decoded)
                    if (!decoded.endsWith(" ")) out.append(' ')
                    appendedLine = true
                }
            }
            if (appendedLine) out.append('\n')
        }
    }

    private fun unescapePdfString(raw: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append(' '); i += 2 }
                    't' -> { sb.append(' '); i += 2 }
                    '(', ')', '\\' -> { sb.append(next); i += 2 }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                if (c.code in 32..126 || c == '\n') sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun decodeHtmlEntities(text: String): String {
        return text
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }
}
