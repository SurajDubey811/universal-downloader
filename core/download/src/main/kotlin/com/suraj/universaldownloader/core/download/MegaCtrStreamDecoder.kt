package com.suraj.universaldownloader.core.download

import com.suraj.universaldownloader.core.model.ContentTransformSpec
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Streaming AES-128-CTR decryption and MEGA chunked CBC-MAC integrity verifier
 * using standard Android/JVM JCA [Cipher] primitives (zero custom cipher code).
 */
class MegaCtrStreamDecoder(
    private val spec: ContentTransformSpec.MegaAesCtr,
) {
    private val keyBytes: ByteArray = Base64.getUrlDecoder().decode(spec.keyBase64.padBase64())
    private val nonceBytes: ByteArray = hexToBytes(spec.ivHex)

    init {
        require(keyBytes.size == 16) { "AES-128 key must be 16 bytes" }
        require(nonceBytes.size == 8) { "MEGA CTR nonce must be 8 bytes" }
    }

    fun decryptAndWrite(
        input: InputStream,
        output: OutputStream,
        onBytesWritten: (Long) -> Unit,
        isCancelledOrPaused: () -> Boolean,
    ): MegaDecryptSummary {
        val fullIv = ByteArray(16)
        System.arraycopy(nonceBytes, 0, fullIv, 0, 8)
        // Lower 8 bytes of IV remain 0 (big-endian 64-bit block counter starting at 0)
        val ctrCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(fullIv))
        }

        val ecbCipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        }

        val chunkMacInit = ByteArray(16).also {
            System.arraycopy(nonceBytes, 0, it, 0, 8)
            System.arraycopy(nonceBytes, 0, it, 8, 8)
        }
        val fileMac = ByteArray(16)
        var chunkIndex = 1
        var chunkTargetSize = megaChunkSize(chunkIndex)
        var chunkBytesRemaining = chunkTargetSize
        var currentChunkMac = chunkMacInit.copyOf()
        val macBlock = ByteArray(16)
        var macBlockFill = 0

        fun finishChunkMac() {
            if (macBlockFill > 0) {
                for (i in macBlockFill until 16) macBlock[i] = 0
                for (i in 0 until 16) currentChunkMac[i] = (currentChunkMac[i].toInt() xor macBlock[i].toInt()).toByte()
                currentChunkMac = ecbCipher.doFinal(currentChunkMac)
                macBlockFill = 0
            }
            for (i in 0 until 16) fileMac[i] = (fileMac[i].toInt() xor currentChunkMac[i].toInt()).toByte()
            val updated = ecbCipher.doFinal(fileMac)
            System.arraycopy(updated, 0, fileMac, 0, 16)
            chunkIndex++
            chunkTargetSize = megaChunkSize(chunkIndex)
            chunkBytesRemaining = chunkTargetSize
            currentChunkMac = chunkMacInit.copyOf()
        }

        val buffer = ByteArray(16 * 1024)
        var totalBytes = 0L
        while (true) {
            if (isCancelledOrPaused()) {
                throw InterruptedByControlException()
            }
            val read = input.read(buffer)
            if (read == -1) break
            val plain = ctrCipher.update(buffer, 0, read) ?: ByteArray(0)
            if (plain.isNotEmpty()) {
                output.write(plain)
                totalBytes += plain.size

                var offset = 0
                while (offset < plain.size) {
                    val step = minOf(plain.size - offset, chunkBytesRemaining)
                    var pos = offset
                    val end = offset + step
                    while (pos < end) {
                        val copyLen = minOf(16 - macBlockFill, end - pos)
                        System.arraycopy(plain, pos, macBlock, macBlockFill, copyLen)
                        macBlockFill += copyLen
                        pos += copyLen
                        if (macBlockFill == 16) {
                            for (i in 0 until 16) {
                                currentChunkMac[i] = (currentChunkMac[i].toInt() xor macBlock[i].toInt()).toByte()
                            }
                            currentChunkMac = ecbCipher.doFinal(currentChunkMac)
                            macBlockFill = 0
                        }
                    }
                    chunkBytesRemaining -= step
                    offset += step
                    if (chunkBytesRemaining == 0) {
                        finishChunkMac()
                    }
                }
                onBytesWritten(totalBytes)
            }
        }
        val finalBytes = ctrCipher.doFinal()
        if (finalBytes != null && finalBytes.isNotEmpty()) {
            output.write(finalBytes)
            totalBytes += finalBytes.size
            for (b in finalBytes) {
                macBlock[macBlockFill++] = b
                if (macBlockFill == 16) {
                    for (i in 0 until 16) {
                        currentChunkMac[i] = (currentChunkMac[i].toInt() xor macBlock[i].toInt()).toByte()
                    }
                    currentChunkMac = ecbCipher.doFinal(currentChunkMac)
                    macBlockFill = 0
                }
            }
        }
        if (macBlockFill > 0 || chunkBytesRemaining < chunkTargetSize) {
            finishChunkMac()
        }

        val computedMetaMac = computeMetaMac(fileMac)
        val computedHex = computedMetaMac.joinToString("") { "%02x".format(it) }
        val expected = spec.expectedMetaMacHex?.lowercase()
        val macVerified = expected != null && expected == computedHex
        if (expected != null && !macVerified) {
            throw IOException("MEGA integrity MAC mismatch: expected $expected, got $computedHex")
        }
        return MegaDecryptSummary(
            totalPlainBytes = totalBytes,
            computedMetaMacHex = computedHex,
            macVerified = macVerified,
        )
    }

    private fun computeMetaMac(fileMac: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(fileMac).order(ByteOrder.BIG_ENDIAN)
        val a = buf.int
        val b = buf.int
        val c = buf.int
        val d = buf.int
        val out = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        out.putInt(a xor b)
        out.putInt(c xor d)
        return out.array()
    }

    private fun megaChunkSize(index: Int): Int =
        if (index <= 8) index * 131_072 else 1_048_576

    private fun String.padBase64(): String {
        val rem = length % 4
        return if (rem == 0) this else this + "=".repeat(4 - rem)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex string" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

data class MegaDecryptSummary(
    val totalPlainBytes: Long,
    val computedMetaMacHex: String,
    val macVerified: Boolean,
)

internal class InterruptedByControlException : IOException("Transfer paused or cancelled")
