package com.suraj.universaldownloader.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommonUtilitiesTest {
    @Test
    fun `log redactor strips secrets tokens cookies and mega keys`() {
        val raw = "Authorization: Bearer secret_abc123; Cookie: accountToken=tok_999; " +
            "url=https://mega.nz/file/AbCdEfGh#MySecretKey123456; \"password\":\"hunter2\""
        val redacted = LogRedactor.redact(raw)

        assertFalse(redacted.contains("secret_abc123"))
        assertFalse(redacted.contains("tok_999"))
        assertFalse(redacted.contains("MySecretKey123456"))
        assertFalse(redacted.contains("hunter2"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertTrue(redacted.contains("[KEY_REDACTED]"))
    }

    @Test
    fun `filename sanitizer prevents traversal and strips unsafe characters`() {
        assertEquals("evil.mp4", FilenameSanitizer.sanitizeFileName("../../etc/evil.mp4"))
        assertEquals("a_b_c_.jpg", FilenameSanitizer.sanitizeFileName("a:b*c?.jpg"))
        assertEquals("SubA/SubB", FilenameSanitizer.sanitizeRelativePath("../SubA/./SubB/.."))
        assertEquals(
            "report (1).pdf",
            FilenameSanitizer.uniqueFileName(setOf("report.pdf"), "report.pdf"),
        )
    }

    @Test
    fun `content disposition parser handles utf8 filename star and quoted filename`() {
        assertEquals(
            "video clip.mp4",
            FilenameSanitizer.parseContentDispositionFilename("attachment; filename*=UTF-8''video%20clip.mp4"),
        )
        assertEquals(
            "clip.mp4",
            FilenameSanitizer.parseContentDispositionFilename("attachment; filename*=utf-8'en'clip.mp4"),
        )
        assertEquals(
            "photo.png",
            FilenameSanitizer.parseContentDispositionFilename("inline; filename=\"photo.png\""),
        )
        assertNull(
            FilenameSanitizer.parseContentDispositionFilename("attachment; filename=\"UTF-8\""),
        )
        assertNull(
            FilenameSanitizer.parseContentDispositionFilename("attachment; filename=\"\""),
        )
        assertNull(
            FilenameSanitizer.parseContentDispositionFilename("attachment; filename=\"???\""),
        )
        assertEquals("fallback.mp4", FilenameSanitizer.sanitizeFileName("???///\"\"", fallback = "fallback.mp4"))
        assertFalse(FilenameSanitizer.isMeaningfulFilename("_.mp4"))
    }

    @Test
    fun `magic byte sniffer identifies binary media and rejects html pages`() {
        val mp4Header = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        val sniffMp4 = FilenameSanitizer.sniffMagicBytes(mp4Header, mp4Header.size)
        assertNotNull(sniffMp4)
        assertEquals("mp4", sniffMp4?.extension)
        assertEquals("video/mp4", sniffMp4?.mimeType)
        assertFalse(sniffMp4?.isHtmlOrTextError == true)

        val htmlBytes = "  <!DOCTYPE html><html><body>blocked</body></html>".toByteArray()
        val sniffHtml = FilenameSanitizer.sniffMagicBytes(htmlBytes, htmlBytes.size)
        assertNotNull(sniffHtml)
        assertTrue(sniffHtml?.isHtmlOrTextError == true)
    }

    @Test
    fun `url validator blocks ssrf loopback and private addresses for provider signing endpoints`() {
        assertTrue(
            UrlValidator.isTrustedPublicHttpsUrl(
                "https://glb-apisign.cdn.cr/sign?path=/a.mp4",
                allowedHostSuffixes = setOf("cdn.cr"),
            ),
        )
        assertFalse(
            UrlValidator.isTrustedPublicHttpsUrl(
                "http://glb-apisign.cdn.cr/sign",
                allowedHostSuffixes = setOf("cdn.cr"),
            ),
        )
        assertFalse(UrlValidator.isTrustedPublicHttpsUrl("https://127.0.0.1/sign"))
        assertFalse(UrlValidator.isTrustedPublicHttpsUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(UrlValidator.isTrustedPublicHttpsUrl("https://192.168.1.5/admin"))
        assertFalse(UrlValidator.isValidHttpUrl("javascript:alert(1)"))
    }
}
