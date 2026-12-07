package com.suraj.universaldownloader.service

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
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderId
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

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
}
