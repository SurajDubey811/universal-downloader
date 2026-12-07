package com.suraj.universaldownloader.providers.gofile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.network.HostRateLimiter
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.security.InMemoryCredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.testing.FakeClock
import com.suraj.universaldownloader.core.testing.RecordingLogger
import com.suraj.universaldownloader.core.testing.TestDispatcherProvider
import java.security.MessageDigest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GoFileDownloadProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: GoFileDownloadProvider
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logger = RecordingLogger()
        provider = GoFileDownloadProvider(
            httpClient = NetworkFactory.buildScraperClient(logger = logger),
            rateLimiter = HostRateLimiter(),
            credentialStore = InMemoryCredentialStore(),
            settingsStore = SettingsStore(context),
            dispatchers = TestDispatcherProvider(dispatcher),
            clock = FakeClock(),
            logger = logger,
            apiBaseOverride = server.url("").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `test 31 and 32 enumerate gofile folder and nested subfolders`() = runTest(dispatcher) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/accounts" -> MockResponse().setBody(
                        """{"status":"ok","data":{"token":"guestTok123"}}""",
                    )
                    path == "/accounts/website" -> MockResponse().setBody("""{"status":"ok","data":{}}""")
                    path.startsWith("/contents/rootFolder") -> {
                        assertEquals("Bearer guestTok123", request.getHeader("Authorization"))
                        assertTrue(!request.getHeader("X-Website-Token").isNullOrBlank())
                        MockResponse().setBody(
                            """
                            {
                              "status": "ok",
                              "metadata": { "hasNextPage": false },
                              "data": {
                                "id": "root-uuid",
                                "type": "folder",
                                "name": "Root Share",
                                "canAccess": true,
                                "children": {
                                  "f1": {
                                    "id": "f1",
                                    "type": "file",
                                    "name": "readme.txt",
                                    "size": 128,
                                    "md5": "d41d8cd98f00b204e9800998ecf8427e",
                                    "link": "https://store1.gofile.io/download/f1/readme.txt"
                                  },
                                  "sub1": {
                                    "id": "sub1",
                                    "code": "subCode",
                                    "type": "folder",
                                    "name": "Nested Clips"
                                  }
                                }
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/contents/subCode") -> MockResponse().setBody(
                        """
                        {
                          "status": "ok",
                          "metadata": { "hasNextPage": false },
                          "data": {
                            "id": "sub1",
                            "type": "folder",
                            "name": "Nested Clips",
                            "canAccess": true,
                            "children": {
                              "f2": {
                                "id": "f2",
                                "type": "file",
                                "name": "clip.mp4",
                                "size": 4096,
                                "md5": "098f6bcd4621d373cade4e832627b4f6",
                                "link": "https://store2.gofile.io/download/f2/clip.mp4"
                              }
                            }
                          }
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val res = provider.resolve("https://gofile.io/d/rootFolder")
        assertTrue(res is ProviderResult.Collection)
        val preview = (res as ProviderResult.Collection).preview
        assertTrue(preview.isNestedTree)
        assertEquals("Root Share", preview.title)
        assertEquals(2, preview.entries.size)
        val nested = preview.entries.first { it.filename == "clip.mp4" }
        assertEquals("Nested Clips", nested.relativeFolderPath)
        assertEquals("MD5", nested.checksumAlgorithm)
        assertEquals("098f6bcd4621d373cade4e832627b4f6", nested.expectedChecksum)
    }

    @Test
    fun `test 33 handle gofile password requirement wrong password and valid unlock`() = runTest(dispatcher) {
        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest("secret99".toByteArray())
            .joinToString("") { "%02x".format(it) }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/accounts" -> MockResponse().setBody("""{"status":"ok","data":{"token":"t1"}}""")
                    path == "/accounts/website" -> MockResponse().setBody("""{"status":"ok","data":{}}""")
                    path.startsWith("/contents/locked") && !path.contains("password=") -> MockResponse().setBody(
                        """{"status":"ok","metadata":{"hasNextPage":false},"data":{"id":"locked","type":"folder","name":"Locked","canAccess":false,"password":true,"passwordStatus":"passwordRequired"}}""",
                    )
                    path.startsWith("/contents/locked") && path.contains("password=$expectedHash") -> MockResponse().setBody(
                        """{"status":"ok","metadata":{"hasNextPage":false},"data":{"id":"locked","type":"folder","name":"Locked","canAccess":true,"children":{"f1":{"id":"f1","type":"file","name":"unlocked.zip","size":100,"link":"https://store.gofile.io/f1/unlocked.zip"}}}}""",
                    )
                    path.startsWith("/contents/locked") -> MockResponse().setBody(
                        """{"status":"ok","metadata":{"hasNextPage":false},"data":{"id":"locked","type":"folder","name":"Locked","canAccess":false,"password":true,"passwordStatus":"passwordWrong"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val req = provider.resolve("https://gofile.io/d/locked")
        assertTrue(req is ProviderResult.RequiresPassword)

        val wrong = provider.resolve("https://gofile.io/d/locked", ResolveOptions(password = "bad"))
        assertTrue(wrong is ProviderResult.Failure && wrong.error is ProviderError.WrongPassword)

        val ok = provider.resolve("https://gofile.io/d/locked", ResolveOptions(password = "secret99"))
        assertTrue(ok is ProviderResult.SingleFile)
        assertEquals("unlocked.zip", (ok as ProviderResult.SingleFile).item.filename)
    }
}
