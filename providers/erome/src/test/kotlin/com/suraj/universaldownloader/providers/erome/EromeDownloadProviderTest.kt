package com.suraj.universaldownloader.providers.erome

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.network.HostRateLimiter
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.security.SettingsStore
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
class EromeDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: EromeDownloadProvider
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logger = RecordingLogger()
        provider = EromeDownloadProvider(
            httpClient = NetworkFactory.buildScraperClient(logger = logger),
            rateLimiter = HostRateLimiter(),
            settingsStore = SettingsStore(context),
            dispatchers = TestDispatcherProvider(dispatcher),
            logger = logger,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `test 34 and 35 resolve erome album with mixed video image and gif content`() = runTest(dispatcher) {
        val base = server.url("").toString().trimEnd('/')
        server.enqueue(
            MockResponse().setBody(
                """
                <!DOCTYPE html>
                <html>
                <head><meta property="og:title" content="Sample Collection - EroMe"></head>
                <body>
                  <div class="media-group">
                    <div class="video">
                      <video poster="https://s19.erome.com/1/thumb.jpg">
                        <source src="https://v19.erome.com/1/clip.mp4" type="video/mp4">
                      </video>
                    </div>
                    <img class="img-front" src="https://s19.erome.com/1/photo.jpg" />
                    <div class="img" data-src="https://s19.erome.com/1/anim.gif"></div>
                  </div>
                </body>
                </html>
                """.trimIndent(),
            ),
        )

        // Note: MockWebServer runs on localhost; invoke resolve via erome host? canHandle checks host, so verify via URL with erome or direct test:
        // Actually canHandle checks erome.com; let's verify domain check AND test via OkHttp URL interception if needed.
        assertTrue(provider.canHandle("https://www.erome.com/a/abc123"))
        assertTrue(provider.canHandle("https://erome.com/a/abc123"))

        // Configure client interceptor to redirect www.erome.com -> MockWebServer for realistic host test
        val logger = RecordingLogger()
        val routingClient = NetworkFactory.buildScraperClient(logger = logger).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val redirectedUrl = req.url.newBuilder()
                    .scheme("http")
                    .host(server.hostName)
                    .port(server.port)
                    .build()
                chain.proceed(req.newBuilder().url(redirectedUrl).build())
            }
            .build()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val routingProvider = EromeDownloadProvider(
            httpClient = routingClient,
            rateLimiter = HostRateLimiter(),
            settingsStore = SettingsStore(context),
            dispatchers = TestDispatcherProvider(dispatcher),
            logger = logger,
        )

        val res = routingProvider.resolve("https://erome.com/a/JSXnUS4Y")
        assertTrue(res is ProviderResult.Collection)
        val preview = (res as ProviderResult.Collection).preview
        assertEquals("Sample Collection", preview.title)
        assertEquals(3, preview.entries.size)
        assertEquals(MediaType.VIDEO, preview.entries[0].mediaType)
        assertEquals("https://s19.erome.com/1/thumb.jpg", preview.entries[0].thumbnailUrl)
        assertEquals(MediaType.IMAGE, preview.entries[1].mediaType)
        assertEquals(MediaType.GIF, preview.entries[2].mediaType)
        assertEquals("https://www.erome.com/a/JSXnUS4Y", preview.entries[0].headers["Referer"])
    }

    @Test
    fun `test 36 handle unavailable erome album`() = runTest(dispatcher) {
        val logger = RecordingLogger()
        val routingClient = NetworkFactory.buildScraperClient(logger = logger).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val redirectedUrl = req.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                chain.proceed(req.newBuilder().url(redirectedUrl).build())
            }
            .build()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val routingProvider = EromeDownloadProvider(
            httpClient = routingClient,
            rateLimiter = HostRateLimiter(),
            settingsStore = SettingsStore(context),
            dispatchers = TestDispatcherProvider(dispatcher),
            logger = logger,
        )

        server.enqueue(MockResponse().setResponseCode(404))
        val missing = routingProvider.resolve("https://www.erome.com/a/gone")
        assertTrue(missing is ProviderResult.Failure && missing.error is ProviderError.NotFound)
    }
}
