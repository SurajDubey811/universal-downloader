package com.suraj.universaldownloader.providers.bunkr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.ItemResolutionStatus
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderId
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
class BunkrDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: BunkrDownloadProvider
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
                chain.proceed(req.newBuilder().url(routed).header("X-Orig-Host", req.url.host).build())
            }
            .build()

        provider = BunkrDownloadProvider(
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
    fun `test 21 recognise valid bunkr urls`() {
        assertTrue(provider.canHandle("https://bunkr.cr/a/abc123"))
        assertTrue(provider.canHandle("https://bunkr.black/v/xyz987"))
        assertTrue(provider.canHandle("https://dl.bunkr.cr/file/41348624"))
        assertTrue(provider.canHandle("https://cdn9.bunkr.ru/video-123.mp4"))
        assertFalse(provider.canHandle("https://gofile.io/d/abc123"))
    }

    @Test
    fun `test 22 and 24 enumerate bunkr album with partial extraction failure and pagination`() = runTest(dispatcher) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/a/album1") && path.contains("page=1") -> MockResponse().setBody(
                        """
                        <html><head><meta property="og:title" content="Test Album"></head>
                        <body>
                          <script>
                            window.albumFiles = [
                              { slug: "itemOk1", name: "clip.mp4", original: "Summer Clip.mp4", size: 2048 },
                              { slug: "itemMaint2", name: "broken.mp4", original: "Maintenance File.mp4", size: 1024 }
                            ];
                          </script>
                          <nav class="pagination"><a href="?page=1">1</a><a href="?page=2">2</a></nav>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.startsWith("/a/album1") && path.contains("page=2") -> MockResponse().setBody(
                        """
                        <html><head><meta property="og:title" content="Test Album"></head>
                        <body>
                          <script>
                            window.albumFiles = [
                              { slug: "itemPage2", name: "pic.jpg", original: "Sunset.jpg", size: 512 }
                            ];
                          </script>
                          <nav class="pagination"><a href="?page=1">1</a><a href="?page=2">2</a></nav>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.startsWith("/f/itemOk1") -> MockResponse().setBody(
                        """
                        <html><body>
                          <h1 class="text-subs">Summer Clip.mp4</h1>
                          <script>
                            var jsCDN = "https:\/\/cdn9.bunkr.ru\/clip.mp4";
                            var signUrl = "https:\/\/glb-apisign.cdn.cr\/sign";
                          </script>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.startsWith("/f/itemMaint2") -> MockResponse().setBody(
                        """<html><body><h2>Server under maintenance</h2><p>Download unavailable for maintenance</p></body></html>""",
                    )
                    path.startsWith("/f/itemPage2") -> MockResponse().setBody(
                        """
                        <html><body>
                          <h1 class="text-subs">Sunset.jpg</h1>
                          <script>
                            var jsCDN = "https:\/\/i-burger.bunkr.ru\/Sunset.jpg";
                            var signUrl = "https:\/\/glb-apisign.cdn.cr\/sign";
                          </script>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.startsWith("/sign") -> MockResponse().setBody(
                        """{"token":"freshToken123","ex":1899999999}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val page1 = provider.resolve("https://bunkr.cr/a/album1")
        assertTrue(page1 is ProviderResult.Collection)
        val preview = (page1 as ProviderResult.Collection).preview
        assertEquals("Test Album", preview.title)
        assertTrue(preview.hasMorePages)
        assertEquals("2", preview.nextCursor)
        assertEquals(2, preview.entries.size)
        assertEquals(1, preview.partialFailures.size)

        val okItem = preview.entries[0]
        assertEquals(ItemResolutionStatus.RESOLVED, okItem.resolutionStatus)
        assertTrue(okItem.downloadUrl!!.contains("token=freshToken123"))
        assertEquals("Summer Clip.mp4", okItem.filename)

        val maintItem = preview.entries[1]
        assertEquals(ItemResolutionStatus.MAINTENANCE, maintItem.resolutionStatus)

        val page2 = provider.resolvePage("https://bunkr.cr/a/album1", "2")
        assertTrue(page2 is ProviderResult.Collection)
        val p2 = (page2 as ProviderResult.Collection).preview
        assertEquals(1, p2.entries.size)
        assertEquals("Sunset.jpg", p2.entries[0].filename)
        assertFalse(p2.hasMorePages)
    }

    @Test
    fun `test 23 refresh expired bunkr link returns new token and expiry`() = runTest(dispatcher) {
        server.enqueue(
            MockResponse().setBody(
                """
                <html><body>
                  <h1 class="text-subs">Video.mp4</h1>
                  <script>
                    var jsCDN = "https://cdn4.bunkr.ru/Video.mp4";
                    var signUrl = "https://glb-apisign.cdn.cr/sign";
                  </script>
                </body></html>
                """.trimIndent(),
            ),
        )
        server.enqueue(MockResponse().setBody("""{"token":"refreshed999","ex":1900001234}"""))

        val item = DownloadItem(
            id = "b1",
            providerId = ProviderId.BUNKR,
            originalUrl = "https://bunkr.cr/f/slug1",
            canonicalUrl = "https://bunkr.cr/f/slug1",
            sourcePageUrl = "https://bunkr.cr/f/slug1",
            resolvedDownloadUrl = "https://cdn4.bunkr.ru/Video.mp4?token=expired&ex=100",
            fileName = "Video.mp4",
            mediaType = MediaType.VIDEO,
            createdAtMillis = 0L,
            updatedAtMillis = 0L,
        )

        val refreshed = provider.refreshDownloadUrl(item)
        assertTrue(refreshed is DownloadResult.Refreshed)
        val r = refreshed as DownloadResult.Refreshed
        assertTrue(r.downloadUrl.contains("token=refreshed999"))
        assertEquals(1900001234_000L, r.expiresAtEpochMillis)
    }

    @Test
    fun `bunkr challenge page returns honest ChallengeRequired error`() = runTest(dispatcher) {
        server.enqueue(
            MockResponse().setResponseCode(403).setBody("<html><title>Just a moment...</title><div class='cf-turnstile'></div></html>"),
        )
        val res = provider.resolve("https://bunkr.cr/f/blocked")
        assertTrue(res is ProviderResult.Failure && res.error is ProviderError.ChallengeRequired)
    }
}
