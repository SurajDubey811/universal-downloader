package com.suraj.universaldownloader.core.common

import java.net.InetAddress
import java.net.URI
import java.util.Locale

object UrlValidator {
    private val ALLOWED_SCHEMES = setOf("http", "https")

    fun parseHttpUri(rawUrl: String): URI? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (scheme !in ALLOWED_SCHEMES || host.isBlank()) return null
            uri
        } catch (_: Exception) {
            null
        }
    }

    fun isValidHttpUrl(rawUrl: String): Boolean = parseHttpUri(rawUrl) != null

    /**
     * Checks whether a URL points to a public HTTPS endpoint (SSRF protection for
     * provider-extracted signing or metadata URLs).
     */
    fun isTrustedPublicHttpsUrl(
        rawUrl: String,
        allowedHostSuffixes: Set<String> = emptySet(),
    ): Boolean {
        val uri = parseHttpUri(rawUrl) ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (isPrivateOrLoopbackHostName(host)) return false
        if (allowedHostSuffixes.isEmpty()) return true
        return allowedHostSuffixes.any { suffix ->
            val normalized = suffix.lowercase(Locale.ROOT)
            host == normalized || host.endsWith(".$normalized")
        }
    }

    fun isPrivateOrLoopbackHostName(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT).trim('[', ']')
        if (lower == "localhost" || lower.endsWith(".local") || lower.endsWith(".internal")) {
            return true
        }
        // Reject literal private/loopback/link-local IPv4 or IPv6 without performing blocking DNS lookup.
        if (lower == "::1" || lower == "0.0.0.0" || lower.startsWith("127.") ||
            lower.startsWith("10.") || lower.startsWith("192.168.") ||
            lower.startsWith("169.254.") || lower.startsWith("fe80:") ||
            lower.startsWith("fc") || lower.startsWith("fd")
        ) {
            return true
        }
        if (lower.startsWith("172.")) {
            val second = lower.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        return try {
            val parts = lower.split('.')
            if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
                val addr = InetAddress.getByName(lower)
                addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isAnyLocalAddress
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun normalizeForDedupe(rawUrl: String): String {
        val uri = parseHttpUri(rawUrl) ?: return rawUrl.trim()
        return try {
            URI(
                uri.scheme?.lowercase(Locale.ROOT),
                uri.userInfo,
                uri.host?.lowercase(Locale.ROOT),
                uri.port,
                uri.rawPath?.ifEmpty { "/" },
                uri.rawQuery,
                null, // fragment is usually client-side except for MEGA; providers supply canonical keys separately
            ).toString()
        } catch (_: Exception) {
            rawUrl.trim()
        }
    }
}

object Formatters {
    fun formatBytes(bytes: Long?): String {
        if (bytes == null || bytes < 0L) return "Unknown size"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024.0
        var unitIdx = 0
        while (value >= 1024.0 && unitIdx < units.lastIndex) {
            value /= 1024.0
            unitIdx++
        }
        return String.format(Locale.US, "%.2f %s", value, units[unitIdx])
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L) return "0 B/s"
        return "${formatBytes(bytesPerSecond)}/s"
    }

    fun formatEta(remainingBytes: Long?, bytesPerSecond: Long): String {
        if (remainingBytes == null || remainingBytes <= 0L || bytesPerSecond <= 0L) return "--"
        val totalSeconds = (remainingBytes / bytesPerSecond).coerceAtLeast(1L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L -> String.format(Locale.US, "%dh %02dm", hours, minutes)
            minutes > 0L -> String.format(Locale.US, "%dm %02ds", minutes, seconds)
            else -> String.format(Locale.US, "%ds", seconds)
        }
    }
}
