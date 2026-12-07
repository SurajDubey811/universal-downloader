package com.suraj.universaldownloader.core.common

/**
 * Redacts sensitive authentication tokens, passwords, cookies, and authorization
 * headers before strings reach Logcat or persistent diagnostic logs.
 */
object LogRedactor {
    private val headerPattern = Regex(
        """(?i)\b(Authorization|Cookie|Set-Cookie|X-Website-Token|X-Api-Key|Proxy-Authorization)\s*[:=]\s*([^\r\n,;]+)""",
    )
    private val bearerPattern = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{6,}""")
    private val queryOrFieldPattern = Regex(
        """(?i)\b(token|accountToken|password|pass|api_key|apiKey|secret|session|auth|sid)=([^&\s"'\],}]+)""",
    )
    private val jsonFieldPattern = Regex(
        """(?i)"(token|accountToken|password|apiKey|api_key|secret|sessionId|refreshToken)"\s*:\s*"([^"]+)"""",
    )
    private val megaKeyFragmentPattern = Regex("""(https?://mega\.(?:nz|co\.nz|io)/(?:file|folder)/[^#\s]+#)([A-Za-z0-9_-]{8,})""")

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        var out = headerPattern.replace(input) { "${it.groupValues[1]}=[REDACTED]" }
        out = bearerPattern.replace(out, "Bearer [REDACTED]")
        out = queryOrFieldPattern.replace(out) { "${it.groupValues[1]}=[REDACTED]" }
        out = jsonFieldPattern.replace(out) { "\"${it.groupValues[1]}\":\"[REDACTED]\"" }
        out = megaKeyFragmentPattern.replace(out) { "${it.groupValues[1]}[KEY_REDACTED]" }
        return out
    }
}

enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

interface AppLogger {
    fun log(level: LogLevel, tag: String, message: String, source: String? = null, throwable: Throwable? = null)

    fun d(tag: String, message: String, source: String? = null) =
        log(LogLevel.DEBUG, tag, message, source)

    fun i(tag: String, message: String, source: String? = null) =
        log(LogLevel.INFO, tag, message, source)

    fun w(tag: String, message: String, source: String? = null, throwable: Throwable? = null) =
        log(LogLevel.WARN, tag, message, source, throwable)

    fun e(tag: String, message: String, source: String? = null, throwable: Throwable? = null) =
        log(LogLevel.ERROR, tag, message, source, throwable)
}
