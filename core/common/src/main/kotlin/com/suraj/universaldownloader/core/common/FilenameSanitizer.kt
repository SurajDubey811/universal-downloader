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

        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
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
        val filenameStar = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;]+)""")
            .find(header)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.trim('"', '\'')
        if (!filenameStar.isNullOrBlank()) {
            val decoded = try {
                URLDecoder.decode(filenameStar, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                filenameStar
            }
            return sanitizeFileName(decoded)
        }

        val filenamePlain = Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\s]+)""")
            .find(header)
            ?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            ?.trim()
        if (!filenamePlain.isNullOrBlank()) {
            return sanitizeFileName(filenamePlain)
        }
        return null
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
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }

    fun extensionForMimeType(mimeType: String?): String? {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return when (base) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/x-matroska" -> "mkv"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "audio/mpeg" -> "mp3"
            "application/zip" -> "zip"
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"
            else -> null
        }
    }
}
