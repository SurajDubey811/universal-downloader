package com.suraj.universaldownloader.core.common

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Filename, folder path, and MIME/extension helpers preventing path traversal
 * and filesystem-unsafe characters.
 */
object FilenameSanitizer {
    private const val MAX_FILENAME_LENGTH = 120
    private val ILLEGAL_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]""")
    private val MULTI_UNDERSCORE = Regex("""_+""")

    fun sanitizeFileName(rawName: String?, fallback: String = "download"): String {
        val candidate = repairLatin1Mojibake(rawName.orEmpty())
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        val baseOnly = candidate.substringAfterLast('/').substringAfterLast('\\')
        var cleaned = ILLEGAL_CHARS.replace(baseOnly, "_")
            .replace(MULTI_UNDERSCORE, "_")
            .trim(' ', '.')

        if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || !hasMeaningfulChars(cleaned)) {
            cleaned = fallback
        }

        if (cleaned.length > MAX_FILENAME_LENGTH) {
            val dotIdx = cleaned.lastIndexOf('.')
            if (dotIdx > 0 && cleaned.length - dotIdx <= 12) {
                val ext = cleaned.substring(dotIdx)
                val stem = cleaned.substring(0, (MAX_FILENAME_LENGTH - ext.length).coerceAtLeast(1))
                cleaned = stem + ext
            } else {
                cleaned = cleaned.take(MAX_FILENAME_LENGTH)
            }
        }
        return cleaned
    }

    fun sanitizeFolderSegment(rawSegment: String?, fallback: String = "Folder"): String {
        val cleaned = sanitizeFileName(rawSegment, fallback = fallback)
        return if (cleaned == "." || cleaned == "..") fallback else cleaned
    }

    /**
     * Sanitizes a relative sub-path (e.g. "SubA/SubB") into safe path segments,
     * rejecting any traversal segments (`..` or `.`).
     */
    fun sanitizeRelativePath(rawRelativePath: String?): String {
        if (rawRelativePath.isNullOrBlank()) return ""
        return rawRelativePath
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/") { sanitizeFolderSegment(it) }
    }

    /**
     * Repairs common Latin-1 -> UTF-8 mojibake from HTTP servers missing charset headers,
     * falling back safely if the text already contains genuine Latin-1 characters.
     */
    fun repairLatin1Mojibake(value: String): String {
        if (value.isEmpty()) return value
        return try {
            val bytes = value.toByteArray(StandardCharsets.ISO_8859_1)
            val roundTrip = String(bytes, StandardCharsets.ISO_8859_1)
            if (roundTrip != value) {
                value
            } else {
                val decoded = String(bytes, StandardCharsets.UTF_8)
                if (decoded.contains('\uFFFD')) value else decoded
            }
        } catch (_: Exception) {
            value
        }
    }

    fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val filenameStarMatch = Regex("""filename\*\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
            .find(header)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.trim('"', '\'')
        if (!filenameStarMatch.isNullOrBlank()) {
            // Strip RFC 5987 charset'language'value prefix (e.g., UTF-8''foo.mp4 or utf-8'en'foo.mp4)
            val withoutCharset = Regex("""^[A-Za-z0-9._-]+'[A-Za-z0-9._-]*'(.*)$""")
                .find(filenameStarMatch)
                ?.groupValues
                ?.getOrNull(1)
                ?: filenameStarMatch
            val decoded = try {
                URLDecoder.decode(withoutCharset, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                withoutCharset
            }.trim().trim('"', '\'')
            if (isMeaningfulFilename(decoded)) {
                return sanitizeFileName(decoded)
            }
        }

        val filenameQuoted = Regex("""filename\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
            .find(header)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
        if (!filenameQuoted.isNullOrBlank() && isMeaningfulFilename(filenameQuoted)) {
            return sanitizeFileName(filenameQuoted)
        }

        val filenameUnquoted = Regex("""filename\s*=\s*([^";\s][^;\s]*)""", RegexOption.IGNORE_CASE)
            .find(header)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.trim('"', '\'')
        if (!filenameUnquoted.isNullOrBlank() && isMeaningfulFilename(filenameUnquoted)) {
            return sanitizeFileName(filenameUnquoted)
        }
        return null
    }

    fun hasMeaningfulChars(value: String): Boolean {
        val stem = value.substringBeforeLast('.').ifEmpty { value }
        return stem.any { it.isLetterOrDigit() }
    }

    fun isMeaningfulFilename(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val trimmed = value.trim().trim('"', '\'', '.', ' ')
        if (trimmed.isEmpty() || isCharsetToken(trimmed)) return false
        val sanitized = sanitizeFileName(trimmed, fallback = "")
        return sanitized.isNotEmpty() && hasMeaningfulChars(sanitized)
    }

    fun isGenericPlaceholderName(value: String?): Boolean {
        if (value.isNullOrBlank()) return true
        val stem = value.substringBeforeLast('.').trim().lowercase()
        return stem in setOf("download", "file", "video", "image", "media", "stream", "unknown", "item", "index") ||
            !hasMeaningfulChars(stem)
    }

    private fun isCharsetToken(value: String): Boolean {
        val norm = value.trim().lowercase()
        return norm in setOf("utf-8", "utf8", "iso-8859-1", "us-ascii", "ascii")
    }

    fun fileNameFromUrl(url: String, fallback: String = "download"): String {
        val segment = try {
            URI(url).rawPath?.split('/')?.lastOrNull { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        } ?: return fallback
        val decoded = try {
            URLDecoder.decode(segment, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            segment
        }
        return sanitizeFileName(decoded, fallback = fallback)
    }

    fun uniqueFileName(existingNames: Set<String>, desiredName: String): String {
        if (desiredName !in existingNames) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$base ($index)$ext"
            if (candidate !in existingNames) return candidate
            index++
        }
    }

    fun extensionOf(fileNameOrUrl: String): String {
        val clean = fileNameOrUrl.substringBefore('?').substringBefore('#')
        val lastSeg = clean.substringAfterLast('/')
        val dot = lastSeg.lastIndexOf('.')
        return if (dot > 0 && dot < lastSeg.length - 1) {
            lastSeg.substring(dot + 1).lowercase()
        } else {
            ""
        }
    }

    fun mimeTypeForExtension(extension: String): String =
        when (extension.lowercase().removePrefix(".")) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
            "ts" -> "video/mp2t"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "heic" -> "image/heic"
            "bmp" -> "image/bmp"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "pdf" -> "application/pdf"
            "html", "htm" -> "text/html"
            "txt" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }

    fun extensionForMimeType(mimeType: String?): String? {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return when (base) {
            "video/mp4", "video/x-m4v" -> "mp4"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/x-matroska" -> "mkv"
            "video/x-msvideo", "video/avi" -> "avi"
            "video/3gpp" -> "3gp"
            "video/mp2t" -> "ts"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/avif" -> "avif"
            "image/heic" -> "heic"
            "image/bmp" -> "bmp"
            "audio/mpeg" -> "mp3"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            "audio/aac" -> "aac"
            "audio/ogg" -> "ogg"
            "audio/flac" -> "flac"
            "audio/wav" -> "wav"
            "application/zip" -> "zip"
            "application/vnd.rar", "application/x-rar-compressed" -> "rar"
            "application/x-7z-compressed" -> "7z"
            "application/pdf" -> "pdf"
            "text/html", "application/xhtml+xml" -> "html"
            "text/plain" -> "txt"
            "application/json" -> "json"
            else -> null
        }
    }

    fun isRecognizedExtension(extension: String?): Boolean {
        val clean = extension?.trim()?.lowercase()?.removePrefix(".") ?: return false
        if (clean.isEmpty()) return false
        return clean in RECOGNIZED_EXTENSIONS
    }

    fun isGenericBinaryMime(mimeType: String?): Boolean {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return base.isEmpty() ||
            base == "application/octet-stream" ||
            base == "binary/octet-stream" ||
            base == "*/*" ||
            base == "application/x-download"
    }

    fun isHtmlMime(mimeType: String?): Boolean {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return base == "text/html" || base == "application/xhtml+xml"
    }

    data class SniffedContent(
        val extension: String,
        val mimeType: String,
        val isHtmlOrTextError: Boolean = false,
    )

    /**
     * Inspects magic bytes from the start of a downloaded file to catch HTML error pages
     * saved under HTTP 200 and to restore missing extensions/MIME types for binary media.
     */
    fun sniffMagicBytes(headerBytes: ByteArray, length: Int): SniffedContent? {
        if (length <= 0) return null
        val n = length.coerceAtMost(headerBytes.size)
        if (n >= 12 &&
            headerBytes[4] == 'f'.code.toByte() &&
            headerBytes[5] == 't'.code.toByte() &&
            headerBytes[6] == 'y'.code.toByte() &&
            headerBytes[7] == 'p'.code.toByte()
        ) {
            val brand = String(headerBytes, 8, 4, StandardCharsets.US_ASCII)
            return if (brand == "qt  ") {
                SniffedContent("mov", "video/quicktime")
            } else {
                SniffedContent("mp4", "video/mp4")
            }
        }
        if (n >= 4 &&
            headerBytes[0] == 0x1A.toByte() &&
            headerBytes[1] == 0x45.toByte() &&
            headerBytes[2] == 0xDF.toByte() &&
            headerBytes[3] == 0xA3.toByte()
        ) {
            return SniffedContent("webm", "video/webm")
        }
        if (n >= 3 &&
            headerBytes[0] == 0xFF.toByte() &&
            headerBytes[1] == 0xD8.toByte() &&
            headerBytes[2] == 0xFF.toByte()
        ) {
            return SniffedContent("jpg", "image/jpeg")
        }
        if (n >= 8 &&
            headerBytes[0] == 0x89.toByte() &&
            headerBytes[1] == 'P'.code.toByte() &&
            headerBytes[2] == 'N'.code.toByte() &&
            headerBytes[3] == 'G'.code.toByte()
        ) {
            return SniffedContent("png", "image/png")
        }
        if (n >= 6 &&
            headerBytes[0] == 'G'.code.toByte() &&
            headerBytes[1] == 'I'.code.toByte() &&
            headerBytes[2] == 'F'.code.toByte() &&
            headerBytes[3] == '8'.code.toByte()
        ) {
            return SniffedContent("gif", "image/gif")
        }
        if (n >= 12 &&
            headerBytes[0] == 'R'.code.toByte() &&
            headerBytes[1] == 'I'.code.toByte() &&
            headerBytes[2] == 'F'.code.toByte() &&
            headerBytes[3] == 'F'.code.toByte() &&
            headerBytes[8] == 'W'.code.toByte() &&
            headerBytes[9] == 'E'.code.toByte() &&
            headerBytes[10] == 'B'.code.toByte() &&
            headerBytes[11] == 'P'.code.toByte()
        ) {
            return SniffedContent("webp", "image/webp")
        }
        if (n >= 4 &&
            headerBytes[0] == 'P'.code.toByte() &&
            headerBytes[1] == 'K'.code.toByte() &&
            headerBytes[2] == 0x03.toByte() &&
            headerBytes[3] == 0x04.toByte()
        ) {
            return SniffedContent("zip", "application/zip")
        }
        if (n >= 5 && String(headerBytes, 0, 5, StandardCharsets.US_ASCII) == "%PDF-") {
            return SniffedContent("pdf", "application/pdf")
        }
        val asciiPrefix = String(headerBytes, 0, n.coerceAtMost(256), StandardCharsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase()
        if (asciiPrefix.startsWith("<!doctype html") ||
            asciiPrefix.startsWith("<html") ||
            asciiPrefix.startsWith("<head") ||
            asciiPrefix.startsWith("<?xml")
        ) {
            return SniffedContent("html", "text/html", isHtmlOrTextError = true)
        }
        return null
    }

    private val RECOGNIZED_EXTENSIONS = setOf(
        "mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "ts",
        "jpg", "jpeg", "png", "gif", "webp", "avif", "heic", "bmp",
        "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
        "zip", "rar", "7z", "pdf", "html", "htm", "txt", "json",
    )
}
