package com.suraj.universaldownloader.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.suraj.universaldownloader.core.common.DefaultDispatcherProvider
import com.suraj.universaldownloader.core.common.SystemClock
import com.suraj.universaldownloader.core.database.AlbumPreviewStore
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.database.UniversalDownloaderDatabase
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.download.DownloadNotifier
import com.suraj.universaldownloader.core.download.NoOpDownloadServiceController
import com.suraj.universaldownloader.core.download.ProviderRegistry
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ResolvedMediaItem
import com.suraj.universaldownloader.core.network.DeviceConditionChecker
import com.suraj.universaldownloader.core.network.NetworkFactory
import com.suraj.universaldownloader.core.network.NetworkSnapshot
import com.suraj.universaldownloader.core.security.InMemoryCredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.StorageManager
import com.suraj.universaldownloader.core.testing.RecordingLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class LifecycleAndWorkRecoveryTest {

    private lateinit var context: Context
    private lateinit var db: UniversalDownloaderDatabase
    private lateinit var repository: DownloadRepository
    private lateinit var engine: DownloadEngine
    private val logger = RecordingLogger()
    private val clock = SystemClock()
    private lateinit var testWorkerFactory: WorkerFactory

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, UniversalDownloaderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DownloadRepository(db.downloadDao(), clock)
        val settingsStore = SettingsStore(context)
        val checker = object : DeviceConditionChecker {
            override val networkState = MutableStateFlow(NetworkSnapshot(isOnline = false, isUnmetered = false, isMetered = false))
            override fun currentNetworkSnapshot() = networkState.value
            override fun isBatteryLow() = false
            override fun isWithinScheduleWindow(settings: AppSettings) = true
            override fun evaluatePauseReason(settings: AppSettings) = "Offline"
        }
        engine = DownloadEngine(
            repository = repository,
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
        testWorkerFactory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = DownloadRecoveryWorker(
                appContext,
                workerParameters,
                repository,
                engine,
                logger,
            )
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(testWorkerFactory)
                .build(),
        )
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        engine.shutdown()
        db.close()
    }

    @Test
    fun `test 38 and 41 boot receiver enqueues recovery work and worker recovers interrupted items`() = runBlocking {
        repository.insertItem(
            DownloadItem(
                id = "boot-recover-1",
                providerId = ProviderId.DIRECT,
                originalUrl = "https://example.com/big.iso",
                canonicalUrl = "https://example.com/big.iso",
                resolvedDownloadUrl = "https://example.com/big.iso",
                fileName = "big.iso",
                mediaType = MediaType.ARCHIVE,
                state = DownloadState.DOWNLOADING,
                createdAtMillis = 1000L,
                updatedAtMillis = 1000L,
            ),
        )

        BootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        shadowOf(Looper.getMainLooper()).idle()

        val workManager = WorkManager.getInstance(context)
        var workInfos = workManager
            .getWorkInfosForUniqueWork(BootCompletedReceiver.WORK_NAME)
            .get()
        assertTrue("Expected unique work to be enqueued", workInfos.isNotEmpty())
        val initialState = workInfos.first().state
        assertTrue(
            "Unexpected initial state: $initialState",
            initialState == WorkInfo.State.ENQUEUED ||
                initialState == WorkInfo.State.RUNNING ||
                initialState == WorkInfo.State.SUCCEEDED,
        )

        val deadline = System.currentTimeMillis() + 5_000L
        while (workInfos.first().state == WorkInfo.State.RUNNING && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(25)
            shadowOf(Looper.getMainLooper()).idle()
            workInfos = workManager.getWorkInfosForUniqueWork(BootCompletedReceiver.WORK_NAME).get()
        }
        assertTrue(
            "Expected ENQUEUED or SUCCEEDED after completion, was ${workInfos.first().state}",
            workInfos.first().state == WorkInfo.State.ENQUEUED ||
                workInfos.first().state == WorkInfo.State.SUCCEEDED,
        )

        val worker = TestListenableWorkerBuilder<DownloadRecoveryWorker>(context)
            .setWorkerFactory(testWorkerFactory)
            .build()
        val result = worker.startWork().get()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(DownloadState.AMBIGUOUS, repository.getById("boot-recover-1")?.state)
    }

    @Test
    fun `test 41 foreground timeout pauses active queued items cleanly`() = runBlocking {
        repository.insertItem(
            DownloadItem(
                id = "fgs-timeout-1",
                providerId = ProviderId.DIRECT,
                originalUrl = "https://example.com/long.zip",
                canonicalUrl = "https://example.com/long.zip",
                resolvedDownloadUrl = "https://example.com/long.zip",
                fileName = "long.zip",
                mediaType = MediaType.ARCHIVE,
                state = DownloadState.READY,
                createdAtMillis = 1000L,
                updatedAtMillis = 1000L,
            ),
        )
        engine.pauseActiveItemsForCondition(
            "Paused: Android 15+ dataSync time limit reached; scheduled for recovery",
            AppSettings(),
        )
        val item = repository.getById("fgs-timeout-1")!!
        assertEquals(DownloadState.PAUSED, item.state)
        assertTrue(item.pauseReason!!.contains("dataSync"))
    }

    @Test
    @Config(sdk = [34])
    fun `foreground service calls startForeground even when POST_NOTIFICATIONS is denied`() {
        val app = context.applicationContext as Application
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(DownloadNotifier(context).canPostNotifications())

        val controller = Robolectric.buildService(DownloadForegroundService::class.java)
            .create()
            .startCommand(0, 1)
        val service = controller.get()
        val serviceShadow = shadowOf(service)

        assertNotNull(serviceShadow.lastForegroundNotification)
        assertEquals(DownloadNotifier.FOREGROUND_NOTIFICATION_ID, serviceShadow.lastForegroundNotificationId)
        assertFalse(serviceShadow.isStoppedBySelf)
        controller.destroy()
    }

    @Test
    @Config(sdk = [34])
    fun `album enqueue and restart recovery call startForeground without crashing when notifications denied`() = runBlocking {
        val app = context.applicationContext as Application
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val previewStore = AlbumPreviewStore(db.albumPreviewDao(), clock)
        val onlineChecker = object : DeviceConditionChecker {
            override val networkState = MutableStateFlow(NetworkSnapshot(isOnline = true, isUnmetered = true, isMetered = false))
            override fun currentNetworkSnapshot() = networkState.value
            override fun isBatteryLow() = false
            override fun isWithinScheduleWindow(settings: AppSettings) = true
            override fun evaluatePauseReason(settings: AppSettings): String? = null
        }
        val realServiceCtrl = AndroidDownloadServiceController(context, logger)
        val engineWithFgs = DownloadEngine(
            repository = repository,
            albumPreviewStore = previewStore,
            providerRegistry = ProviderRegistry(emptySet(), logger),
            storageManager = StorageManager(context, clock, logger),
            settingsStore = SettingsStore(context),
            credentialStore = InMemoryCredentialStore(),
            conditionChecker = onlineChecker,
            httpClient = NetworkFactory.buildDownloadClient(logger = logger),
            notifier = DownloadNotifier(context),
            serviceController = realServiceCtrl,
            dispatchers = DefaultDispatcherProvider(),
            clock = clock,
            logger = logger,
        )

        val preview = AlbumPreview(
            previewId = "erome_test_1",
            albumId = "album_1",
            providerId = ProviderId.EROME,
            title = "Album Test",
            sourceUrl = "https://www.erome.com/a/album_1",
            entries = listOf(
                ResolvedMediaItem(
                    providerId = ProviderId.EROME,
                    providerFileId = "vid1.mp4",
                    originalUrl = "https://cdn.erome.com/vid1.mp4",
                    sourcePageUrl = "https://www.erome.com/a/album_1",
                    downloadUrl = "https://cdn.erome.com/vid1.mp4",
                    filename = "vid1.mp4",
                    mediaType = MediaType.VIDEO,
                ),
            ),
        )
        previewStore.savePreview(preview)
        val selected = previewStore.getSelectedItems("erome_test_1")
        val queued = engineWithFgs.enqueueResolvedItems(selected, preview.albumId, preview.title)
        assertEquals(1, queued.itemIds.size)

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull("Expected DownloadForegroundService start intent", startedIntent)
        val svcController = Robolectric.buildService(DownloadForegroundService::class.java, startedIntent)
            .create()
            .startCommand(0, 1)
        assertNotNull(shadowOf(svcController.get()).lastForegroundNotification)
        assertFalse(shadowOf(svcController.get()).isStoppedBySelf)
        svcController.destroy()

        // Simulate app reopen: recovery and kickQueue enqueue foreground transfer cleanly without crashing
        engineWithFgs.initializeRecoveryAndObservers()
        shadowOf(Looper.getMainLooper()).idle()
        engineWithFgs.shutdown()
    }

    @Test
    @Config(sdk = [34])
    fun `MainActivity launches cleanly even with denied notifications`() {
        val app = context.applicationContext as Application
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val activityController = Robolectric.buildActivity(com.suraj.universaldownloader.MainActivity::class.java)
            .setup()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(activityController.get())
        activityController.pause().stop().destroy()
    }
}
