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
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.MediaType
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
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseAndPaginationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `test 45 file-backed Room database survives close and reopen recovery`() = runBlocking {
        val dbFile = tempFolder.newFile("persist_test.db")
        val clock = SystemClock()
        val db1 = Room.databaseBuilder(context, UniversalDownloaderDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        val repo1 = DownloadRepository(db1.downloadDao(), clock)
        repo1.insertItem(
            DownloadItem(
                id = "persist-1",
                providerId = ProviderId.DIRECT,
                originalUrl = "https://example.com/file.zip",
                canonicalUrl = "https://example.com/file.zip",
                resolvedDownloadUrl = "https://example.com/file.zip",
                fileName = "file.zip",
                mediaType = MediaType.ARCHIVE,
                state = DownloadState.DOWNLOADING,
                downloadedBytes = 1024L,
                createdAtMillis = 1000L,
                updatedAtMillis = 1000L,
            ),
        )
        db1.close()

        val db2 = Room.databaseBuilder(context, UniversalDownloaderDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        val repo2 = DownloadRepository(db2.downloadDao(), clock)
        val count = repo2.recoverInterruptedOnStartup()
        assertEquals(1, count)
        val recovered = repo2.getById("persist-1")
        assertEquals(DownloadState.AMBIGUOUS, recovered?.state)
        assertEquals(1024L, recovered?.downloadedBytes)
        db2.close()
    }

    @Test
    fun `test 47 large album pagination appends incremental pages to AlbumPreviewStore`() = runBlocking {
        val clock = SystemClock()
        val db = Room.inMemoryDatabaseBuilder(context, UniversalDownloaderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val logger = RecordingLogger()
        val previewStore = AlbumPreviewStore(db.albumPreviewDao(), clock)
        val repo = DownloadRepository(db.downloadDao(), clock)
        val settingsStore = SettingsStore(context)

        val pagedProvider = object : DownloadProvider {
            override val id = ProviderId.BUNKR
            override val descriptor = ProviderDescriptor(
                id = ProviderId.BUNKR,
                displayName = "Bunkr",
                status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
                summary = "Paged mock",
                supportsAlbums = true,
            )
            override fun canHandle(url: String) = url.contains("paged.test")
            override suspend fun validateAccess(url: String) = AccessResult.Accessible
            override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult {
                val page1 = (1..50).map { i ->
                    ResolvedMediaItem(
                        providerId = ProviderId.BUNKR,
                        providerFileId = "p1_$i",
                        originalUrl = "https://paged.test/f/p1_$i",
                        downloadUrl = "https://paged.test/dl/p1_$i.jpg",
                        filename = "p1_$i.jpg",
                        mediaType = MediaType.IMAGE,
                    )
                }
                return ProviderResult.Collection(
                    AlbumPreview(
                        previewId = "prev-large",
                        albumId = "largeAlb",
                        providerId = ProviderId.BUNKR,
                        title = "Large Album",
                        sourceUrl = url,
                        entries = page1,
                        hasMorePages = true,
                        nextCursor = "2",
                    ),
                )
            }
            override suspend fun resolvePage(url: String, cursor: String, options: ResolveOptions): ProviderResult {
                val page2 = (51..100).map { i ->
                    ResolvedMediaItem(
                        providerId = ProviderId.BUNKR,
                        providerFileId = "p2_$i",
                        originalUrl = "https://paged.test/f/p2_$i",
                        downloadUrl = "https://paged.test/dl/p2_$i.jpg",
                        filename = "p2_$i.jpg",
                        mediaType = MediaType.IMAGE,
                    )
                }
                return ProviderResult.Collection(
                    AlbumPreview(
                        previewId = "prev-large",
                        albumId = "largeAlb",
                        providerId = ProviderId.BUNKR,
                        title = "Large Album",
                        sourceUrl = url,
                        entries = page2,
                        hasMorePages = false,
                        nextCursor = null,
                    ),
                )
            }
            override suspend fun refreshDownloadUrl(item: DownloadItem) = DownloadResult.Expired("unused")
        }

        val checker = object : DeviceConditionChecker {
            override val networkState = MutableStateFlow(NetworkSnapshot(true, true, false))
            override fun currentNetworkSnapshot() = networkState.value
            override fun isBatteryLow() = false
            override fun isWithinScheduleWindow(settings: AppSettings) = true
            override fun evaluatePauseReason(settings: AppSettings): String? = null
        }

        val engine = DownloadEngine(
            repository = repo,
            albumPreviewStore = previewStore,
            providerRegistry = ProviderRegistry(setOf(pagedProvider), logger),
            storageManager = StorageManager(context, clock, logger),
            settingsStore = settingsStore,
            credentialStore = InMemoryCredentialStore(),
            conditionChecker = checker,
            httpClient = NetworkFactory.buildDownloadClient(logger = logger),
            notifier = DownloadNotifier(context),
            serviceController = NoOpDownloadServiceController(),
            dispatchers = DefaultDispatcherProvider(),
            clock = clock,
            logger = logger,
        )

        val out = engine.enqueueUrl("https://paged.test/a/largeAlb") as EnqueueOutcome.NeedsAlbumPreview
        assertEquals(50, out.preview.entries.size)
        assertTrue(out.preview.hasMorePages)

        engine.loadNextPreviewPage(out.preview)
        val combined = previewStore.observePreview("prev-large").first { it != null && it.entries.size == 100 }!!
        assertEquals(100, combined.entries.size)
        assertTrue(!combined.hasMorePages)

        engine.shutdown()
        db.close()
    }

    @Test
    fun `checksum verification marks CHECKSUM_VERIFIED on match and FAILED on mismatch`() = runBlocking {
        val clock = SystemClock()
        val db = Room.inMemoryDatabaseBuilder(context, UniversalDownloaderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val logger = RecordingLogger()
        val repo = DownloadRepository(db.downloadDao(), clock)
        val settingsStore = SettingsStore(context)
        settingsStore.update {
            it.copy(
                destinationTreeUri = Uri.fromFile(tempFolder.root).toString(),
                minFreeSpaceMb = 32L,
                maxRetries = 0,
                notificationsEnabled = false,
            )
        }
        val checker = object : DeviceConditionChecker {
            override val networkState = MutableStateFlow(NetworkSnapshot(true, true, false))
            override fun currentNetworkSnapshot() = networkState.value
            override fun isBatteryLow() = false
            override fun isWithinScheduleWindow(settings: AppSettings) = true
            override fun evaluatePauseReason(settings: AppSettings): String? = null
        }

        val engine = DownloadEngine(
            repository = repo,
            albumPreviewStore = AlbumPreviewStore(db.albumPreviewDao(), clock),
            providerRegistry = ProviderRegistry(emptySet(), logger),
            storageManager = StorageManager(context, clock, logger),
            settingsStore = settingsStore,
            credentialStore = InMemoryCredentialStore(),
            conditionChecker = checker,
            httpClient = NetworkFactory.buildDownloadClient(logger = logger),
            notifier = DownloadNotifier(context),
            serviceController = NoOpDownloadServiceController(),
            dispatchers = DefaultDispatcherProvider(),
            clock = clock,
            logger = logger,
        )

        val payload = "verified-md5-payload".toByteArray()
        val md5 = MessageDigest.getInstance("MD5").digest(payload).joinToString("") { "%02x".format(it) }

        server.enqueue(MockResponse().setBody(String(payload)))
        val okQueued = engine.enqueueResolvedItems(
            listOf(
                ResolvedMediaItem(
                    providerId = ProviderId.GOFILE,
                    originalUrl = server.url("/ok.bin").toString(),
                    downloadUrl = server.url("/ok.bin").toString(),
                    filename = "ok.bin",
                    mediaType = MediaType.OTHER,
                    expectedSizeBytes = payload.size.toLong(),
                    expectedChecksum = md5,
                    checksumAlgorithm = "MD5",
                ),
            ),
            null,
            null,
        )
        val okId = okQueued.itemIds.first()
        val okDone = withTimeout(5_000L) {
            repo.observeAllItems().first { list -> list.firstOrNull { it.id == okId }?.state == DownloadState.COMPLETED }
        }.first { it.id == okId }
        assertEquals(VerificationStatus.CHECKSUM_VERIFIED, okDone.verificationStatus)

        server.enqueue(MockResponse().setBody("corrupted-bytes"))
        val badQueued = engine.enqueueResolvedItems(
            listOf(
                ResolvedMediaItem(
                    providerId = ProviderId.GOFILE,
                    originalUrl = server.url("/bad.bin").toString(),
                    downloadUrl = server.url("/bad.bin").toString(),
                    filename = "bad.bin",
                    mediaType = MediaType.OTHER,
                    expectedChecksum = md5,
                    checksumAlgorithm = "MD5",
                ),
            ),
            null,
            null,
        )
        val badId = badQueued.itemIds.first()
        val badDone = withTimeout(5_000L) {
            repo.observeAllItems().first { list -> list.firstOrNull { it.id == badId }?.state == DownloadState.FAILED }
        }.first { it.id == badId }
        assertTrue(badDone.errorReason!!.contains("verification failed", ignoreCase = true))

        engine.shutdown()
        db.close()
    }
}
