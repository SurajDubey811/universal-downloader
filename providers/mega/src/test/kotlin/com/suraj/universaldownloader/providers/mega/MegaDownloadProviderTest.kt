package com.suraj.universaldownloader.providers.mega

import com.suraj.universaldownloader.core.model.ContentTransformSpec
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.network.HostRateLimiter
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.security.InMemoryCredentialStore
import com.suraj.universaldownloader.core.testing.RecordingLogger
import com.suraj.universaldownloader.core.testing.TestDispatcherProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MegaDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: MegaDownloadProvider
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val logger = RecordingLogger()
        provider = MegaDownloadProvider(
            httpClient = NetworkFactory.buildScraperClient(logger = logger),
            rateLimiter = HostRateLimiter(),
            credentialStore = InMemoryCredentialStore(),
            dispatchers = TestDispatcherProvider(dispatcher),
            logger = logger,
            apiEndpointOverride = server.url("/cs").toString(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `test 28 resolve public mega file decrypts filename and produces MegaAesCtr spec`() = runTest(dispatcher) {
        val rawKey32 = ByteArray(32) { (it + 1).toByte() }
        val shareKeyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey32)
        val aesKey = ByteArray(16) { i -> (rawKey32[i].toInt() xor rawKey32[i + 16].toInt()).toByte() }
        val attrPlain = "MEGA{\"n\":\"secret_movie.mp4\"}".toByteArray(StandardCharsets.UTF_8)
        val paddedLen = ((attrPlain.size + 15) / 16) * 16
        val paddedAttr = attrPlain.copyOf(paddedLen)
        val encAttr = Cipher.getInstance("AES/CBC/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(ByteArray(16)))
            doFinal(paddedAttr)
        }
        val atB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(encAttr)

        server.enqueue(
            MockResponse().setBody("""[{"s":123456,"at":"$atB64","g":"https://cdn.mega.test/dl1"}]"""),
        )

        val res = provider.resolve("https://mega.nz/file/AbCd1234#$shareKeyB64")
        assertTrue(res is ProviderResult.SingleFile)
        val item = (res as ProviderResult.SingleFile).item
        assertEquals("secret_movie.mp4", item.filename)
        assertEquals(123456L, item.expectedSizeBytes)
        assertEquals("https://cdn.mega.test/dl1", item.downloadUrl)
        assertTrue(item.contentTransform is ContentTransformSpec.MegaAesCtr)
        assertTrue(!item.supportsRangeResume)
    }

    @Test
    fun `test 29 enumerate mega folder unwraps nested node keys and paths`() = runTest(dispatcher) {
        val folderKey16 = ByteArray(16) { (0x10 + it).toByte() }
        val folderKeyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(folderKey16)

        fun encryptAttr(name: String, key16: ByteArray): String {
            val raw = "MEGA{\"n\":\"$name\"}".toByteArray(StandardCharsets.UTF_8)
            val padded = raw.copyOf(((raw.size + 15) / 16) * 16)
            val enc = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(ByteArray(16)))
                doFinal(padded)
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(enc)
        }

        fun wrapKey(nodeKey: ByteArray): String {
            val enc = Cipher.getInstance("AES/ECB/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(folderKey16, "AES"))
                doFinal(nodeKey)
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(enc)
        }

        val rootAttr = encryptAttr("Shared Pack", folderKey16)
        val subFolderKey = ByteArray(16) { (0x20 + it).toByte() }
        val subAttr = encryptAttr("Extras", subFolderKey)
        val fileKey32 = ByteArray(32) { (0x30 + it).toByte() }
        val fileAesKey = ByteArray(16) { i -> (fileKey32[i].toInt() xor fileKey32[i + 16].toInt()).toByte() }
        val fileAttr = encryptAttr("track.flac", fileAesKey)

        server.enqueue(
            MockResponse().setBody(
                """
                [{
                  "f": [
                    {"h":"rootH","p":"","t":1,"a":"$rootAttr","k":"rootH:${wrapKey(folderKey16)}"},
                    {"h":"subH","p":"rootH","t":1,"a":"$subAttr","k":"rootH:${wrapKey(subFolderKey)}"},
                    {"h":"fileH","p":"subH","t":0,"s":98765,"a":"$fileAttr","k":"rootH:${wrapKey(fileKey32)}"}
                  ]
                }]
                """.trimIndent(),
            ),
        )

        val res = provider.resolve("https://mega.nz/folder/fld123#$folderKeyB64")
        assertTrue(res is ProviderResult.Collection)
        val preview = (res as ProviderResult.Collection).preview
        assertEquals("Shared Pack", preview.title)
        assertTrue(preview.isNestedTree)
        assertEquals(1, preview.entries.size)
        assertEquals("track.flac", preview.entries[0].filename)
        assertEquals("Extras", preview.entries[0].relativeFolderPath)
        assertEquals(98765L, preview.entries[0].expectedSizeBytes)
    }

    @Test
    fun `test 30 handle mega authentication failure and sdk limitation honestly`() = runTest(dispatcher) {
        val loginRes = provider.verifyAccountLoginAttempt("user@example.com", "pw")
        assertTrue(loginRes is ProviderResult.Failure && loginRes.error is ProviderError.RequiresOfficialSdk)

        val accountUrlRes = provider.resolve("https://mega.nz/login")
        assertTrue(accountUrlRes is ProviderResult.Failure && accountUrlRes.error is ProviderError.RequiresOfficialSdk)

        server.enqueue(MockResponse().setBody("[-9]"))
        val key32 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val missingRes = provider.resolve("https://mega.nz/file/deadbeef#$key32")
        assertTrue(missingRes is ProviderResult.Failure && missingRes.error is ProviderError.NotFound)
    }
}
