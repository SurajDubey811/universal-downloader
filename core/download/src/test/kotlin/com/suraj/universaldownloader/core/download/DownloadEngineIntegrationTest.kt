package com.suraj.universaldownloader.core.download

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.common.DefaultDispatcherProvider
import com.suraj.universaldownloader.core.common.SystemClock
import com.suraj.universaldownloader.core.database.AlbumPreviewStore
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.database.UniversalDownloaderDatabase
import com.suraj.universaldownloader.core.model.AccessResult
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.DuplicatePolicy
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.OrganisationScheme
import com.suraj.universaldownloader.core.model.ProviderCompatibilityStatus
import com.suraj.universaldownloader.core.model.ProviderDescriptor
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.model.ResolvedMediaItem
import com.suraj.universaldownloader.core.model.VerificationStatus
import com.suraj.universaldownloader.core.network.DeviceConditionChecker
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.network.NetworkSnapshot
import com.suraj.universaldownloader.core.security.InMemoryCredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.StorageManager
import com.suraj.universaldownloader.core.testing.RecordingLogger
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadEngineIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var db: UniversalDownloaderDatabase
    private lateinit var repository: DownloadRepository
    private lateinit var previewStore: AlbumPreviewStore
    private lateinit var storageManager: StorageManager
    private lateinit var settingsStore: SettingsStore
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var conditionChecker: FakeDeviceConditionChecker
    private lateinit var logger: RecordingLogger
    private lateinit var engine: DownloadEngine
    private val clock = SystemClock()
    private val refreshedUrlCount = AtomicInteger(0)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
        db = Room.inMemoryDatabaseBuilder(context, UniversalDownloaderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DownloadRepository(db.downloadDao(), clock)
        previewStore = AlbumPreviewStore(db.albumPreviewDao(), clock)
        logger = RecordingLogger()
        storageManager = StorageManager(context, clock, logger)
        settingsStore = SettingsStore(context)
        credentialStore = InMemoryCredentialStore()
        conditionChecker = FakeDeviceConditionChecker()

        runBlocking {
            settingsStore.update {
                it.copy(
                    destinationTreeUri = Uri.fromFile(tempFolder.root).toString(),
                    destinationLabel = "Temp Root",
                    maxConcurrentDownloads = 1,
                    maxRetries = 2,
                    minFreeSpaceMb = 32L,
                    organisationScheme = OrganisationScheme.FLAT,
                    duplicatePolicy = DuplicatePolicy.RENAME,
                    notificationsEnabled = false,
                )
            }
        }

        engine = buildEngine(
            client = NetworkFactory.buildDownloadClient(logger = logger).newBuilder()
                .readTimeout(400, TimeUnit.MILLISECONDS)
                .connectTimeout(2, TimeUnit.SECONDS)
                .build(),
        )
    }

    @After
    fun tearDown() {
        engine.shutdown()
        db.close()
        server.shutdown()
    }

    private fun buildEngine(client: OkHttpClient): DownloadEngine {
        val fakeDirectProvider = object : DownloadProvider {
            override val id: ProviderId = ProviderId.DIRECT
            override val descriptor = ProviderDescriptor(
                id = ProviderId.DIRECT,
                displayName = "Direct URL",
                status = ProviderCompatibilityStatus.SUPPORTED_AND_TESTED,
                summary = "Direct",
            )
            override fun canHandle(url: String) = true
            override suspend fun validateAccess(url: String) = AccessResult.Accessible
            override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult {
                val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "file.bin" }
                return ProviderResult.SingleFile(
                    ResolvedMediaItem(
                        providerId = ProviderId.DIRECT,
                        originalUrl = url,
                        sourcePageUrl = url,
                        downloadUrl = url,
                        filename = name,
                        mediaType = MediaType.OTHER,
                    ),
                )
            }
            override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult {
                val n = refreshedUrlCount.incrementAndGet()
                return DownloadResult.Refreshed(
                    downloadUrl = server.url("/refreshed_$n/${item.fileName}").toString(),
                )
            }
        }

        return DownloadEngine(
            repository = repository,
            albumPreviewStore = previewStore,
            providerRegistry = ProviderRegistry(setOf(fakeDirectProvider), logger),
            storageManager = storageManager,
            settingsStore = settingsStore,
            credentialStore = credentialStore,
            conditionChecker = conditionChecker,
            httpClient = client,
            notifier = DownloadNotifier(context),
            serviceController = NoOpDownloadServiceController(),
            dispatchers = DefaultDispatcherProvider(),
            clock = clock,
            logger = logger,
        )
    }

    private suspend fun waitUntilTerminal(itemId: String): DownloadItem = withTimeout(10_000L) {
        repository.observeAllItems()
            .first { list ->
                val it = list.firstOrNull { row -> row.id == itemId }
                it != null && it.state in setOf(
                    DownloadState.COMPLETED,
                    DownloadState.FAILED,
                    DownloadState.AMBIGUOUS,
                    DownloadState.CANCELLED,
                )
            }
            .first { it.id == itemId }
    }

    @Test
    fun `test 1 and 2 small and large files complete with size verification and clean staging`() = runBlocking {
        val smallData = "Hello Universal Downloader".toByteArray()
        val largeData = ByteArray(2 * 1024 * 1024) { (it % 197).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(smallData)).addHeader("Content-Length", smallData.size))
        server.enqueue(MockResponse().setBody(Buffer().write(largeData)).addHeader("Content-Length", largeData.size))

        val smallOutcome = engine.enqueueUrl(server.url("/small.txt").toString()) as EnqueueOutcome.Queued
        val smallDone = waitUntilTerminal(smallOutcome.itemIds.first())
        assertEquals(DownloadState.COMPLETED, smallDone.state)
        assertEquals(VerificationStatus.SIZE_VERIFIED, smallDone.verificationStatus)
        assertArrayEquals(smallData, File(Uri.parse(smallDone.destinationUri!!).path!!).readBytes())
        assertFalse(File(smallDone.partFilePath!!).exists())

        val largeOutcome = engine.enqueueUrl(server.url("/large.bin").toString()) as EnqueueOutcome.Queued
        val largeDone = waitUntilTerminal(largeOutcome.itemIds.first())
        assertEquals(DownloadState.COMPLETED, largeDone.state)
        assertEquals(VerificationStatus.SIZE_VERIFIED, largeDone.verificationStatus)
        assertArrayEquals(largeData, File(Uri.parse(largeDone.destinationUri!!).path!!).readBytes())
    }

    @Test
    fun `test 3 and 4 redirect and unknown content length mark transfer completed`() = runBlocking {
        val body = "streamed-unknown-size".toByteArray()
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/target.dat"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(body), 5),
        )

        val out = engine.enqueueUrl(server.url("/redir").toString()) as EnqueueOutcome.Queued
        val done = waitUntilTerminal(out.itemIds.first())
        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals(VerificationStatus.TRANSFER_COMPLETED, done.verificationStatus)
        assertArrayEquals(body, File(Uri.parse(done.destinationUri!!).path!!).readBytes())
    }

    @Test
    fun `test 5 and 8 and 37 and 50 resume with HTTP Range after process death when ETag matches`() = runBlocking {
        val full = ByteArray(1024) { (it % 200).toByte() }
        val firstHalf = full.copyOfRange(0, 512)
        val secondHalf = full.copyOfRange(512, 1024)

        val itemId = "resume-after-death"
        val partFile = storageManager.partFileFor(itemId)
        partFile.writeBytes(firstHalf)

        val interrupted = DownloadItem(
            id = itemId,
            providerId = ProviderId.DIRECT,
            originalUrl = server.url("/video.mp4").toString(),
            canonicalUrl = server.url("/video.mp4").toString(),
            sourcePageUrl = server.url("/video.mp4").toString(),
            resolvedDownloadUrl = server.url("/video.mp4").toString(),
            fileName = "video.mp4",
            mediaType = MediaType.VIDEO,
            expectedSizeBytes = 1024L,
            downloadedBytes = 512L,
            state = DownloadState.DOWNLOADING,
            eTag = "\"etag-v1\"",
            lastModified = "Mon, 07 Dec 2026 10:00:00 GMT",
            supportsRangeResume = true,
            destinationRootUri = Uri.fromFile(tempFolder.root).toString(),
            partFilePath = partFile.absolutePath,
            createdAtMillis = 1000L,
            updatedAtMillis = 1000L,
        )
        repository.insertItem(interrupted)

        // Simulate app restart recovery
        val recovered = repository.recoverInterruptedOnStartup()
        assertEquals(1, recovered)
        assertEquals(DownloadState.AMBIGUOUS, repository.getById(itemId)?.state)

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes 512-1023/1024")
                .addHeader("ETag", "\"etag-v1\"")
                .addHeader("Last-Modified", "Mon, 07 Dec 2026 10:00:00 GMT")
                .setBody(Buffer().write(secondHalf)),
        )

        engine.resumeItem(itemId)
        val done = waitUntilTerminal(itemId)
        assertEquals(DownloadState.COMPLETED, done.state)
        assertArrayEquals(full, File(Uri.parse(done.destinationUri!!).path!!).readBytes())

        val req = server.takeRequest()
        assertEquals("bytes=512-", req.getHeader("Range"))
    }

    @Test
    fun `test 6 server ignores Range with 200 OK restarts cleanly without appending`() = runBlocking {
        val freshBytes = "CLEAN_FULL_PAYLOAD".toByteArray()
        val itemId = "no-range-200"
        val partFile = storageManager.partFileFor(itemId)
        partFile.writeBytes("STALE_PREFIX_".toByteArray())

        repository.insertItem(
            DownloadItem(
                id = itemId,
                providerId = ProviderId.DIRECT,
                originalUrl = server.url("/norange.bin").toString(),
                canonicalUrl = server.url("/norange.bin").toString(),
                resolvedDownloadUrl = server.url("/norange.bin").toString(),
                fileName = "norange.bin",
                mediaType = MediaType.OTHER,
                expectedSizeBytes = freshBytes.size.toLong(),
                downloadedBytes = 13L,
                state = DownloadState.PAUSED,
                supportsRangeResume = true,
                destinationRootUri = Uri.fromFile(tempFolder.root).toString(),
                partFilePath = partFile.absolutePath,
                createdAtMillis = 1000L,
                updatedAtMillis = 1000L,
            ),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Length", freshBytes.size)
                .setBody(Buffer().write(freshBytes)),
        )

        engine.resumeItem(itemId)
        val done = waitUntilTerminal(itemId)
        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals(false, done.supportsRangeResume)
        assertArrayEquals(freshBytes, File(Uri.parse(done.destinationUri!!).path!!).readBytes())
    }

    @Test
    fun `test 9 10 11 ETag changed Last-Modified changed and invalid Content-Range never append bytes`() = runBlocking {
        val v2Bytes = "UPDATED_VERSION_TWO_BYTES".toByteArray()

        suspend fun runMismatchCase(id: String, resp1: MockResponse, storedETag: String?, storedLastMod: String?) {
            val part = storageManager.partFileFor(id)
            part.writeBytes("OLD_PARTIAL_".toByteArray())
            repository.insertItem(
                DownloadItem(
                    id = id,
                    providerId = ProviderId.DIRECT,
                    originalUrl = server.url("/$id.bin").toString(),
                    canonicalUrl = server.url("/$id.bin").toString(),
                    resolvedDownloadUrl = server.url("/$id.bin").toString(),
                    fileName = "$id.bin",
                    mediaType = MediaType.OTHER,
                    downloadedBytes = 12L,
                    state = DownloadState.PAUSED,
                    eTag = storedETag,
                    lastModified = storedLastMod,
                    supportsRangeResume = true,
                    destinationRootUri = Uri.fromFile(tempFolder.root).toString(),
                    partFilePath = part.absolutePath,
                    createdAtMillis = 1000L,
                    updatedAtMillis = 1000L,
                ),
            )
            server.enqueue(resp1)
            server.enqueue(
                MockResponse().setResponseCode(200).addHeader("Content-Length", v2Bytes.size).setBody(Buffer().write(v2Bytes)),
            )
            engine.resumeItem(id)
            val done = waitUntilTerminal(id)
            assertEquals(DownloadState.COMPLETED, done.state)
            assertArrayEquals(v2Bytes, File(Uri.parse(done.destinationUri!!).path!!).readBytes())
        }

        // Test 9: ETag changed
        runMismatchCase(
            id = "etag-changed",
            resp1 = MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 12-24/25").addHeader("ETag", "\"v2\"").setBody("IGNORED"),
            storedETag = "\"v1\"",
            storedLastMod = null,
        )
        // Test 10: Last-Modified changed
        runMismatchCase(
            id = "lastmod-changed",
            resp1 = MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 12-24/25").addHeader("Last-Modified", "Tue, 08 Dec 2026 00:00:00 GMT").setBody("IGNORED"),
            storedETag = null,
            storedLastMod = "Mon, 07 Dec 2026 00:00:00 GMT",
        )
        // Test 11: Invalid Content-Range (start 0 != requested 12)
        runMismatchCase(
            id = "bad-range",
            resp1 = MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-24/25").setBody("IGNORED"),
            storedETag = null,
            storedLastMod = null,
        )
    }

    @Test
    fun `test 7 12 13 14 15 16 17 network disconnect timeout 403 refresh 404 429 and 500`() = runBlocking {
        // Test 7 & 12: disconnect mid-stream then recover on retry
        val full = ByteArray(128 * 1024) { (it % 251).toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Accept-Ranges", "bytes")
                .setBody(Buffer().write(full))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", full.size)
                .setBody(Buffer().write(full)),
        )
        val discOut = engine.enqueueUrl(server.url("/disc.bin").toString()) as EnqueueOutcome.Queued
        val discDone = waitUntilTerminal(discOut.itemIds.first())
        assertEquals(DownloadState.COMPLETED, discDone.state)
        assertArrayEquals(full, File(Uri.parse(discDone.destinationUri!!).path!!).readBytes())

        // Test 14: 403 triggers link refresh
        refreshedUrlCount.set(0)
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(200).setBody("refreshed-ok"))
        val refreshOut = engine.enqueueUrl(server.url("/expiring.bin").toString()) as EnqueueOutcome.Queued
        val refreshDone = waitUntilTerminal(refreshOut.itemIds.first())
        assertEquals(DownloadState.COMPLETED, refreshDone.state)
        assertTrue(refreshedUrlCount.get() >= 1)

        // Test 15: 404 fails cleanly
        server.enqueue(MockResponse().setResponseCode(404))
        val notFoundOut = engine.enqueueUrl(server.url("/missing.bin").toString()) as EnqueueOutcome.Queued
        val notFoundDone = waitUntilTerminal(notFoundOut.itemIds.first())
        assertEquals(DownloadState.FAILED, notFoundDone.state)
        assertTrue(notFoundDone.errorReason!!.contains("404"))

        // Test 16 & 17: 429 + 500 recover on retry
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(200).setBody("recovered"))
        val retryOut = engine.enqueueUrl(server.url("/flaky.bin").toString()) as EnqueueOutcome.Queued
        val retryDone = waitUntilTerminal(retryOut.itemIds.first())
        assertEquals(DownloadState.COMPLETED, retryDone.state)

        // Test 13: Timeout exhausts retries and fails
        repeat(3) {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        }
        val timeoutOut = engine.enqueueUrl(server.url("/hang.bin").toString()) as EnqueueOutcome.Queued
        val timeoutDone = waitUntilTerminal(timeoutOut.itemIds.first())
        assertEquals(DownloadState.FAILED, timeoutDone.state)
    }

    @Test
    fun `test 18 42 43 insufficient storage revoked permission and unavailable destination fail cleanly`() = runBlocking {
        // Test 18: Insufficient storage
        settingsStore.update { it.copy(minFreeSpaceMb = 100_000_000L) }
        val storageOut = engine.enqueueUrl(server.url("/big.bin").toString()) as EnqueueOutcome.Queued
        val storageDone = waitUntilTerminal(storageOut.itemIds.first())
        assertEquals(DownloadState.FAILED, storageDone.state)
        assertTrue(storageDone.errorReason!!.contains("Insufficient storage"))

        // Test 42: Revoked SAF permission
        settingsStore.update {
            it.copy(
                minFreeSpaceMb = 32L,
                destinationTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ARevoked",
            )
        }
        val revokedOut = engine.enqueueUrl(server.url("/revoked.bin").toString()) as EnqueueOutcome.Queued
        val revokedDone = waitUntilTerminal(revokedOut.itemIds.first())
        assertEquals(DownloadState.FAILED, revokedDone.state)
        assertTrue(revokedDone.errorReason!!.contains("revoked", ignoreCase = true))

        // Test 43: Unreachable destination directory
        settingsStore.update {
            it.copy(destinationTreeUri = "file:///proc/invalid_dir/sub")
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("data"))
        val destOut = engine.enqueueUrl(server.url("/bad_dest.bin").toString()) as EnqueueOutcome.Queued
        val destDone = waitUntilTerminal(destOut.itemIds.first())
        assertEquals(DownloadState.FAILED, destDone.state)
    }

    @Test
    fun `test 19 20 46 duplicate file filename collision and duplicate queue insertion`() = runBlocking {
        // Test 20: Filename collision with RENAME policy
        server.enqueue(MockResponse().setBody("first"))
        val first = engine.enqueueUrl(server.url("/a/dup.txt").toString()) as EnqueueOutcome.Queued
        val firstDone = waitUntilTerminal(first.itemIds.first())
        assertEquals("dup.txt", firstDone.fileName)

        server.enqueue(MockResponse().setBody("second"))
        val second = engine.enqueueUrl(server.url("/b/dup.txt").toString()) as EnqueueOutcome.Queued
        val secondDone = waitUntilTerminal(second.itemIds.first())
        assertEquals("dup (1).txt", secondDone.fileName)

        // Previously completed URLs and content hashes do not block a new download.
        server.enqueue(MockResponse().setBody("third"))
        val repeatedUrl = engine.enqueueUrl(server.url("/a/dup.txt").toString()) as EnqueueOutcome.Queued
        val repeatedDone = waitUntilTerminal(repeatedUrl.itemIds.single())
        assertEquals(DownloadState.COMPLETED, repeatedDone.state)
        assertEquals("dup (2).txt", repeatedDone.fileName)

        server.enqueue(MockResponse().setBody("third"))
        val sameContent = engine.enqueueUrl(server.url("/c/other-name.txt").toString()) as EnqueueOutcome.Queued
        val sameContentDone = waitUntilTerminal(sameContent.itemIds.single())
        assertEquals(DownloadState.COMPLETED, sameContentDone.state)
        assertEquals("other-name.txt", sameContentDone.fileName)

        val item = ResolvedMediaItem(
            providerId = ProviderId.DIRECT,
            originalUrl = server.url("/queued/file.bin").toString(),
            downloadUrl = server.url("/queued/file.bin").toString(),
            filename = "file.bin",
            mediaType = MediaType.OTHER,
        )
        conditionChecker.snapshot.value = NetworkSnapshot(isOnline = false, isUnmetered = false, isMetered = false)
        val batch1 = engine.enqueueResolvedItems(listOf(item), null, null)
        val batch2 = engine.enqueueResolvedItems(listOf(item), null, null)
        assertEquals(1, batch1.itemIds.size)
        assertEquals(0, batch2.itemIds.size)
        assertEquals(1, batch2.skippedDuplicates)
    }

    @Test
    fun `test 39 40 44 wifi only pause resume on network change and user cancellation`() = runBlocking {
        settingsStore.update { it.copy(wifiOnly = true, allowMobileData = false) }
        conditionChecker.snapshot.value = NetworkSnapshot(isOnline = true, isUnmetered = false, isMetered = true)

        val out = engine.enqueueUrl(server.url("/wifi.bin").toString()) as EnqueueOutcome.Queued
        val id = out.itemIds.first()
        withTimeout(5_000L) {
            repository.observeAllItems().first { list ->
                list.firstOrNull { it.id == id }?.state == DownloadState.PAUSED
            }
        }
        val pausedItem = repository.getById(id)!!
        assertTrue(pausedItem.pauseReason!!.contains("Wi-Fi-only"))

        // Switch to unmetered Wi-Fi -> auto-resumes!
        server.enqueue(MockResponse().setResponseCode(200).setBody("wifi-bytes"))
        conditionChecker.snapshot.value = NetworkSnapshot(isOnline = true, isUnmetered = true, isMetered = false)
        engine.resumeAutoPausedItems()
        val done = waitUntilTerminal(id)
        assertEquals(DownloadState.COMPLETED, done.state)

        // Test 44: User cancellation deletes .part
        conditionChecker.snapshot.value = NetworkSnapshot(isOnline = false, isUnmetered = false, isMetered = false)
        val cancelOut = engine.enqueueUrl(server.url("/cancel.bin").toString()) as EnqueueOutcome.Queued
        val cid = cancelOut.itemIds.first()
        val part = storageManager.partFileFor(cid)
        part.writeBytes("partial".toByteArray())
        engine.cancelItem(cid)
        val cancelled = repository.getById(cid)!!
        assertEquals(DownloadState.CANCELLED, cancelled.state)
        assertFalse(part.exists())
    }

    @Test
    fun `test 48 bounded concurrency enforcement caps simultaneous HTTP calls`() = runBlocking {
        settingsStore.update { it.copy(maxConcurrentDownloads = 2) }
        val inFlight = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cur = inFlight.incrementAndGet()
                maxObserved.updateAndGet { prev -> maxOf(prev, cur) }
                Thread.sleep(150)
                inFlight.decrementAndGet()
                return MockResponse().setResponseCode(200).setBody("ok")
            }
        }

        val items = (1..5).map { idx ->
            ResolvedMediaItem(
                providerId = ProviderId.DIRECT,
                originalUrl = server.url("/c$idx.bin").toString(),
                downloadUrl = server.url("/c$idx.bin").toString(),
                filename = "c$idx.bin",
                mediaType = MediaType.OTHER,
            )
        }
        val queued = engine.enqueueResolvedItems(items, null, null)
        for (id in queued.itemIds) {
            val done = waitUntilTerminal(id)
            assertEquals(DownloadState.COMPLETED, done.state)
        }
        assertTrue("Max concurrent observed was ${maxObserved.get()}", maxObserved.get() <= 2)
    }

    @Test
    fun `rejects HTML UTF-8 error response and restores MP4 extension from magic bytes`() = runBlocking {
        val mp4Payload = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/fake-html-video" || p.startsWith("/refreshed_") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody("<!DOCTYPE html><html><body>Access denied</body></html>")
                    p == "/fake-html-nomime" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/octet-stream")
                        .setBody("  <html><body>Hotlink blocked</body></html>")
                    p == "/stream-no-ext" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/octet-stream")
                        .setHeader("Content-Disposition", "attachment; filename=\"stream_item\"")
                        .setBody(Buffer().write(mp4Payload))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val htmlItem = ResolvedMediaItem(
            providerId = ProviderId.DIRECT,
            originalUrl = server.url("/fake-html-video").toString(),
            downloadUrl = server.url("/fake-html-video").toString(),
            filename = "broken_video.mp4",
            mediaType = MediaType.VIDEO,
        )
        val htmlQueued = engine.enqueueResolvedItems(listOf(htmlItem), null, null)
        val failedHtml = waitUntilTerminal(htmlQueued.itemIds.first())
        assertEquals(DownloadState.FAILED, failedHtml.state)
        assertTrue(
            "Expected HTML error reason, got: ${failedHtml.errorReason}",
            failedHtml.errorReason?.contains("HTML", ignoreCase = true) == true,
        )

        val htmlMagicItem = ResolvedMediaItem(
            providerId = ProviderId.DIRECT,
            originalUrl = server.url("/fake-html-nomime").toString(),
            downloadUrl = server.url("/fake-html-nomime").toString(),
            filename = "broken_nomime.mp4",
            mediaType = MediaType.VIDEO,
        )
        val htmlMagicQueued = engine.enqueueResolvedItems(listOf(htmlMagicItem), null, null)
        val failedMagic = waitUntilTerminal(htmlMagicQueued.itemIds.first())
        assertEquals(DownloadState.FAILED, failedMagic.state)
        assertTrue(
            "Expected HTML/UTF-8 error reason, got: ${failedMagic.errorReason}",
            failedMagic.errorReason?.contains("HTML", ignoreCase = true) == true,
        )

        val mp4NoExtItem = ResolvedMediaItem(
            providerId = ProviderId.DIRECT,
            originalUrl = server.url("/stream-no-ext").toString(),
            downloadUrl = server.url("/stream-no-ext").toString(),
            filename = "stream_item",
            mediaType = MediaType.VIDEO,
        )
        val mp4Queued = engine.enqueueResolvedItems(listOf(mp4NoExtItem), null, null)
        val doneMp4 = waitUntilTerminal(mp4Queued.itemIds.first())
        assertEquals(DownloadState.COMPLETED, doneMp4.state)
        assertEquals("stream_item.mp4", doneMp4.fileName)
        assertEquals("video/mp4", doneMp4.mimeType)
    }

    @Test
    fun `preserves real filename instead of underscore mp4 when Content-Disposition sends empty quotes`() = runBlocking {
        val mp4Payload = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/real_video_clip.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setHeader("Content-Disposition", "attachment; filename=\"\"")
                    .setBody(Buffer().write(mp4Payload))
                "/another_real_clip.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setHeader("Content-Disposition", "inline; filename=\"_\"")
                    .setBody(Buffer().write(mp4Payload))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val items = listOf(
            ResolvedMediaItem(
                providerId = ProviderId.DIRECT,
                originalUrl = server.url("/real_video_clip.mp4").toString(),
                downloadUrl = server.url("/real_video_clip.mp4").toString(),
                filename = "real_video_clip.mp4",
                mediaType = MediaType.VIDEO,
            ),
            ResolvedMediaItem(
                providerId = ProviderId.DIRECT,
                originalUrl = server.url("/another_real_clip.mp4").toString(),
                downloadUrl = server.url("/another_real_clip.mp4").toString(),
                filename = "another_real_clip.mp4",
                mediaType = MediaType.VIDEO,
            ),
        )
        val queued = engine.enqueueResolvedItems(items, null, null)
        val done1 = waitUntilTerminal(queued.itemIds[0])
        val done2 = waitUntilTerminal(queued.itemIds[1])
        assertEquals("real_video_clip.mp4", done1.fileName)
        assertEquals("another_real_clip.mp4", done2.fileName)
    }

    @Test
    fun `pause all, single pause kicking next queued item, and rapid pause resume cycle work cleanly`() = runBlocking {
        val fullData = ByteArray(128 * 1024) { (it and 0x7F).toByte() }
        val allowFinish = java.util.concurrent.atomic.AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!allowFinish.get()) {
                    // Slow response that stays in flight long enough to pause cleanly
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Length", fullData.size)
                        .setBody(Buffer().write(fullData))
                        .throttleBody(16_384L, 200L, TimeUnit.MILLISECONDS)
                }
                val range = request.getHeader("Range")
                if (range != null && range.startsWith("bytes=")) {
                    val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                    val slice = fullData.copyOfRange(start.coerceAtMost(fullData.size), fullData.size)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-${fullData.lastIndex}/${fullData.size}")
                        .setHeader("Content-Length", slice.size)
                        .setBody(Buffer().write(slice))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Length", fullData.size)
                    .setBody(Buffer().write(fullData))
            }
        }

        val items = (1..2).map { idx ->
            ResolvedMediaItem(
                providerId = ProviderId.DIRECT,
                originalUrl = server.url("/p$idx.bin").toString(),
                downloadUrl = server.url("/p$idx.bin").toString(),
                filename = "p$idx.bin",
                mediaType = MediaType.OTHER,
            )
        }
        val queued = engine.enqueueResolvedItems(items, null, null)
        val id1 = queued.itemIds[0]
        val id2 = queued.itemIds[1]

        // Wait until item 1 starts downloading while item 2 is READY
        withTimeout(5_000L) {
            repository.observeAllItems().first { list ->
                list.firstOrNull { it.id == id1 }?.state == DownloadState.DOWNLOADING
            }
        }

        // Single pause on item 1 must transition item 1 to PAUSED and start item 2 cleanly
        engine.pauseItem(id1)
        withTimeout(5_000L) {
            repository.observeAllItems().first { list ->
                val s1 = list.firstOrNull { it.id == id1 }?.state
                val s2 = list.firstOrNull { it.id == id2 }?.state
                s1 == DownloadState.PAUSED && (s2 == DownloadState.DOWNLOADING || s2 == DownloadState.COMPLETED)
            }
        }

        // Pause All must pause both without item 1 or item 2 leaking back to active
        engine.pauseAllActive()
        withTimeout(5_000L) {
            repository.observeAllItems().first { list ->
                list.all { it.state == DownloadState.PAUSED }
            }
        }

        // Rapid Resume All completes both
        allowFinish.set(true)
        engine.resumeAllPaused()
        assertEquals(DownloadState.COMPLETED, waitUntilTerminal(id1).state)
        assertEquals(DownloadState.COMPLETED, waitUntilTerminal(id2).state)
    }

    private class FakeDeviceConditionChecker : DeviceConditionChecker {
        val snapshot = MutableStateFlow(NetworkSnapshot(isOnline = true, isUnmetered = true, isMetered = false))
        override val networkState = snapshot
        override fun currentNetworkSnapshot() = snapshot.value
        override fun isBatteryLow() = false
        override fun isWithinScheduleWindow(settings: AppSettings) = true
        override fun evaluatePauseReason(settings: AppSettings): String? {
            val net = snapshot.value
            if (!net.isOnline) return "Waiting for network connection"
            if ((settings.wifiOnly || !settings.allowMobileData) && !net.isUnmetered) {
                return "Paused: Wi-Fi-only mode enabled (current connection is metered)"
            }
            return null
        }
    }
}
