package com.suraj.universaldownloader.core.download

import com.suraj.universaldownloader.core.model.ContentTransformSpec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MegaCtrStreamDecoderTest {

    @Test
    fun `decrypts AES-CTR stream and verifies MEGA chunked CBC-MAC`() {
        val aesKey = ByteArray(16) { (it + 0x11).toByte() }
        val nonce = ByteArray(8) { (it + 0x41).toByte() }
        val plaintext = ByteArray(300_000) { (it % 251).toByte() } // spans 2 MEGA chunks (128 KiB + remainder)

        val fullIv = ByteArray(16).also { System.arraycopy(nonce, 0, it, 0, 8) }
        val ciphertext = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(fullIv))
            doFinal(plaintext)
        }
        val expectedMac = computeExpectedMetaMac(plaintext, aesKey, nonce)

        val decoder = MegaCtrStreamDecoder(
            ContentTransformSpec.MegaAesCtr(
                keyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(aesKey),
                ivHex = nonce.joinToString("") { "%02x".format(it) },
                expectedMetaMacHex = expectedMac,
            ),
        )
        val out = ByteArrayOutputStream()
        val summary = decoder.decryptAndWrite(
            input = ByteArrayInputStream(ciphertext),
            output = out,
            onBytesWritten = {},
            isCancelledOrPaused = { false },
        )

        assertTrue(summary.macVerified)
        assertArrayEquals(plaintext, out.toByteArray())
    }

    @Test(expected = IOException::class)
    fun `corrupted ciphertext fails MEGA CBC-MAC integrity check`() {
        val aesKey = ByteArray(16) { 0x22.toByte() }
        val nonce = ByteArray(8) { 0x33.toByte() }
        val plaintext = "Hello MEGA integrity check!".toByteArray()

        val fullIv = ByteArray(16).also { System.arraycopy(nonce, 0, it, 0, 8) }
        val ciphertext = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(fullIv))
            doFinal(plaintext)
        }
        val expectedMac = computeExpectedMetaMac(plaintext, aesKey, nonce)
        ciphertext[0] = (ciphertext[0].toInt() xor 0xFF).toByte() // tamper 1 byte

        val decoder = MegaCtrStreamDecoder(
            ContentTransformSpec.MegaAesCtr(
                keyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(aesKey),
                ivHex = nonce.joinToString("") { "%02x".format(it) },
                expectedMetaMacHex = expectedMac,
            ),
        )
        decoder.decryptAndWrite(
            input = ByteArrayInputStream(ciphertext),
            output = ByteArrayOutputStream(),
            onBytesWritten = {},
            isCancelledOrPaused = { false },
        )
    }

    private fun computeExpectedMetaMac(plaintext: ByteArray, key: ByteArray, nonce: ByteArray): String {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        val chunkInit = ByteArray(16).also {
            System.arraycopy(nonce, 0, it, 0, 8)
            System.arraycopy(nonce, 0, it, 8, 8)
        }
        val fileMac = ByteArray(16)
        var offset = 0
        var idx = 1
        while (offset < plaintext.size) {
            val chunkSize = if (idx <= 8) idx * 131_072 else 1_048_576
            val end = minOf(plaintext.size, offset + chunkSize)
            var chunkMac = chunkInit.copyOf()
            var pos = offset
            while (pos < end) {
                val block = ByteArray(16)
                val len = minOf(16, end - pos)
                System.arraycopy(plaintext, pos, block, 0, len)
                for (i in 0 until 16) chunkMac[i] = (chunkMac[i].toInt() xor block[i].toInt()).toByte()
                chunkMac = ecb.doFinal(chunkMac)
                pos += len
            }
            for (i in 0 until 16) fileMac[i] = (fileMac[i].toInt() xor chunkMac[i].toInt()).toByte()
            System.arraycopy(ecb.doFinal(fileMac), 0, fileMac, 0, 16)
            offset = end
            idx++
        }
        val buf = ByteBuffer.wrap(fileMac).order(ByteOrder.BIG_ENDIAN)
        val a = buf.int
        val b = buf.int
        val c = buf.int
        val d = buf.int
        val out = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(a xor b).putInt(c xor d).array()
        return out.joinToString("") { "%02x".format(it) }
    }
}
