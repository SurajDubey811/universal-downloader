package com.suraj.universaldownloader.providers.direct

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.AccessResult
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.security.InMemoryCredentialStore
import com.suraj.universaldownloader.core.testing.RecordingLogger
import com.suraj.universaldownloader.core.testing.TestDispatcherProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DirectDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: DirectDownloadProvider
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val logger = RecordingLogger()
        provider = DirectDownloadProvider(
            httpClient = NetworkFactory.buildScraperClient(logger = logger),
            credentialStore = InMemoryCredentialStore(),
            dispatchers = TestDispatcherProvider(dispatcher),
            logger = logger,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `resolve follows redirects extracts Content-Disposition and size`() = runTest(dispatcher) {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/cdn/final.bin"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Disposition", "attachment; filename=\"movie_clip.mp4\"")
                .addHeader("Content-Type", "video/mp4")
                .addHeader("Content-Length", "1048576")
                .addHeader("Accept-Ranges", "bytes"),
        )

        val result = provider.resolve(server.url("/redirect").toString())
        assertTrue(result is ProviderResult.SingleFile)
        val item = (result as ProviderResult.SingleFile).item
        assertEquals("movie_clip.mp4", item.filename)
        assertEquals(MediaType.VIDEO, item.mediaType)
        assertEquals(1048576L, item.expectedSizeBytes)
        assertTrue(item.supportsRangeResume)
        assertTrue(item.downloadUrl!!.endsWith("/cdn/final.bin"))
    }

    @Test
    fun `resolve falls back to Range 0-0 when HEAD returns 405 and detects 401 auth`() = runTest(dispatcher) {
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(401))

        val res = provider.resolve(server.url("/private.zip").toString(), ResolveOptions())
        assertTrue(res is ProviderResult.RequiresAuthentication)

        server.enqueue(MockResponse().setResponseCode(404))
        val access = provider.validateAccess(server.url("/missing.zip").toString())
        assertTrue(access is AccessResult.Unavailable)

        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("ETag", "\"abc\"").addHeader("Content-Length", "512"),
        )
        val refresh = provider.refreshDownloadUrl(
            com.suraj.universaldownloader.core.model.DownloadItem(
                id = "1",
                providerId = com.suraj.universaldownloader.core.model.ProviderId.DIRECT,
                originalUrl = server.url("/file.bin").toString(),
                canonicalUrl = server.url("/file.bin").toString(),
                resolvedDownloadUrl = server.url("/file.bin").toString(),
                fileName = "file.bin",
                mediaType = MediaType.OTHER,
                createdAtMillis = 0L,
                updatedAtMillis = 0L,
            ),
        )
        assertTrue(refresh is DownloadResult.Refreshed)
        assertEquals("\"abc\"", (refresh as DownloadResult.Refreshed).eTag)
    }

    @Test
    fun `resolve rejects non-http url`() = runTest(dispatcher) {
        val res = provider.resolve("ftp://example.com/file.zip")
        assertTrue(res is ProviderResult.Failure && res.error is ProviderError.InvalidUrl)
    }
}
