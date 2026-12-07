package com.suraj.universaldownloader.providers.cyberdrop

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.network.HostRateLimiter
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.testing.RecordingLogger
import com.suraj.universaldownloader.core.testing.TestDispatcherProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CyberdropDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: CyberdropDownloadProvider
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logger = RecordingLogger()
        val routingClient = NetworkFactory.buildScraperClient(logger = logger).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val routed = req.url.newBuilder()
                    .scheme("http")
                    .host(server.hostName)
                    .port(server.port)
                    .build()
                chain.proceed(req.newBuilder().url(routed).build())
            }
            .build()

        provider = CyberdropDownloadProvider(
            httpClient = routingClient,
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
    fun `test 25 recognise cyberdrop urls`() {
        assertTrue(provider.canHandle("https://cyberdrop.cr/a/eEwua7SZ"))
        assertTrue(provider.canHandle("https://cyberdrop.me/f/de155Wa0Z7OV59"))
        assertTrue(provider.canHandle("https://api.cyberdrop.cr/api/file/d/abc"))
        assertFalse(provider.canHandle("https://erome.com/a/123"))
    }

    @Test
    fun `test 26 enumerate cyberdrop album via nojs and api`() = runTest(dispatcher) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/a/alb123?nojs" -> MockResponse().setBody(
                        """
                        <html><body>
                          <h1 id="title">Sample Cyberdrop</h1>
                          <a id="file" href="https://cyberdrop.cr/f/file1">f1</a>
                          <a id="file" href="https://cyberdrop.cr/f/file2">f2</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    "/api/file/info/file1" -> MockResponse().setBody("""{"name":"clip.mp4","size":4096}""")
                    "/api/file/auth/file1" -> MockResponse().setBody("""{"url":"https://cdn.cyberdrop.cr/clip.mp4?token=t1"}""")
                    "/api/file/info/file2" -> MockResponse().setBody("""{"name":"shot.png","size":1024}""")
                    "/api/file/auth/file2" -> MockResponse().setBody("""{"url":"https://cdn.cyberdrop.cr/shot.png?token=t2"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val res = provider.resolve("https://cyberdrop.cr/a/alb123")
        assertTrue(res is ProviderResult.Collection)
        val preview = (res as ProviderResult.Collection).preview
        assertEquals("Sample Cyberdrop", preview.title)
        assertEquals(2, preview.entries.size)
        assertEquals("clip.mp4", preview.entries[0].filename)
        assertEquals("shot.png", preview.entries[1].filename)
    }

    @Test
    fun `test 27 handle cyberdrop unavailable and ddos-guard challenge responses`() = runTest(dispatcher) {
        server.enqueue(MockResponse().setResponseCode(403).setBody("<html><title>DDoS-Guard</title></html>"))
        val challenge = provider.resolve("https://cyberdrop.cr/a/protected")
        assertTrue(challenge is ProviderResult.Failure && challenge.error is ProviderError.ChallengeRequired)

        server.enqueue(MockResponse().setResponseCode(404))
        val notFound = provider.resolve("https://cyberdrop.cr/a/missing")
        assertTrue(notFound is ProviderResult.Failure && notFound.error is ProviderError.NotFound)
    }
}
