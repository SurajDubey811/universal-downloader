package com.suraj.universaldownloader.core.download

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.database.AlbumPreviewStore
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.ContentTransformSpec
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.DuplicatePolicy
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.model.ResolvedMediaItem
import com.suraj.universaldownloader.core.model.VerificationStatus
import com.suraj.universaldownloader.core.network.DeviceConditionChecker
import com.suraj.universaldownloader.core.network.DownloadHttpClient
import com.suraj.universaldownloader.core.security.CredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.DestinationUnavailableException
import com.suraj.universaldownloader.core.storage.InsufficientStorageException
import com.suraj.universaldownloader.core.storage.StorageManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

sealed class EnqueueOutcome {
    data class Queued(val itemIds: List<String>, val skippedDuplicates: Int = 0) : EnqueueOutcome()
    data class NeedsAlbumPreview(val previewId: String, val preview: AlbumPreview) : EnqueueOutcome()
    data class NeedsPassword(val providerId: ProviderId, val url: String, val message: String) : EnqueueOutcome()
    data class NeedsAuth(val providerId: ProviderId, val url: String, val message: String) : EnqueueOutcome()
    data class DuplicateSkipped(val message: String) : EnqueueOutcome()
    data class Error(val error: ProviderError) : EnqueueOutcome()
}

@Singleton
class DownloadEngine @Inject constructor(
    private val repository: DownloadRepository,
    private val albumPreviewStore: AlbumPreviewStore,
    private val providerRegistry: ProviderRegistry,
    private val storageManager: StorageManager,
    private val settingsStore: SettingsStore,
    private val credentialStore: CredentialStore,
    private val conditionChecker: DeviceConditionChecker,
    @DownloadHttpClient private val httpClient: OkHttpClient,
    private val notifier: DownloadNotifier,
    private val serviceController: DownloadServiceController,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val logger: AppLogger,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val dispatchMutex = Mutex()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val controls = ConcurrentHashMap<String, TransferControl>()
    private val ephemeralHeaders = ConcurrentHashMap<String, Map<String, String>>()

    @Volatile
    private var startedMonitoring = false

    fun initializeRecoveryAndObservers() {
        if (startedMonitoring) return
        startedMonitoring = true
        scope.launch {
            runCatching {
                val recovered = repository.recoverInterruptedOnStartup()
                if (recovered > 0) {
                    logger.i("Engine", "Recovered $recovered interrupted download(s) on startup")
                }
                kickQueue()
            }.onFailure { err ->
                logger.e("Engine", "Startup recovery check failed", throwable = err)
            }
        }
        scope.launch {
            conditionChecker.networkState.collectLatest {
                runCatching {
                    val settings = settingsStore.current()
                    val pauseReason = conditionChecker.evaluatePauseReason(settings)
                    if (pauseReason == null) {
                        resumeAutoPausedItems()
                    } else {
                        pauseActiveItemsForCondition(pauseReason, settings)
                    }
                }.onFailure { err ->
                    logger.w("Engine", "Network observer error", throwable = err)
                }
            }
        }
        scope.launch {
            repository.observeAllItems().collectLatest { items ->
                runCatching {
                    val settings = settingsStore.current()
                    val hasActive = items.any { it.state.isQueuedOrActive }
                    if (hasActive) {
                        notifier.updateForegroundNotification(items, settings.notificationsEnabled)
                    } else if (activeJobs.isEmpty()) {
                        serviceController.stopForegroundTransferIfIdle()
                    }
                }.onFailure { err ->
                    logger.w("Engine", "Notification observer error", throwable = err)
                }
            }
        }
    }

    fun onAppForegrounded() {
        scope.launch {
            runCatching {
                if (activeJobs.isNotEmpty()) {
                    serviceController.ensureForegroundTransferRunning()
                }
                kickQueue()
            }
        }
    }

    suspend fun enqueueUrl(
        rawUrl: String,
        options: ResolveOptions = ResolveOptions(),
        destinationRootUri: String? = null,
    ): EnqueueOutcome {
        val url = rawUrl.trim()
        if (!UrlValidator.isValidHttpUrl(url)) {
            return EnqueueOutcome.Error(ProviderError.InvalidUrl("Please enter a valid HTTP or HTTPS URL"))
        }

        val provider = providerRegistry.providerForUrl(url)
            ?: return EnqueueOutcome.Error(
                ProviderError.Unsupported("No provider could handle URL"),
            )

        logger.i("Engine", "Resolving URL via ${provider.id.displayName}", source = url)
        return when (val result = provider.resolve(url, options)) {
            is ProviderResult.SingleFile -> {
                val outcome = enqueueResolvedItems(
                    items = listOf(result.item),
                    albumId = null,
                    albumTitle = null,
                    destinationRootUri = destinationRootUri,
                )
                if (outcome.itemIds.isEmpty() && outcome.skippedDuplicates > 0) {
                    EnqueueOutcome.DuplicateSkipped("${result.item.filename} was already downloaded")
                } else {
                    outcome
                }
            }
            is ProviderResult.Collection -> {
                albumPreviewStore.savePreview(result.preview)
                EnqueueOutcome.NeedsAlbumPreview(result.preview.previewId, result.preview)
            }
            is ProviderResult.RequiresPassword ->
                EnqueueOutcome.NeedsPassword(result.providerId, result.originalUrl, result.message)
            is ProviderResult.RequiresAuthentication ->
                EnqueueOutcome.NeedsAuth(result.providerId, result.originalUrl, result.message)
            is ProviderResult.Failure ->
                EnqueueOutcome.Error(result.error)
        }
    }

    suspend fun loadNextPreviewPage(
        preview: AlbumPreview,
        options: ResolveOptions = ResolveOptions(),
    ): ProviderResult {
        val cursor = preview.nextCursor ?: return ProviderResult.Failure(
            ProviderError.Unsupported("No additional pages available"),
        )
        val provider = providerRegistry.providerById(preview.providerId)
            ?: return ProviderResult.Failure(ProviderError.Unsupported("Provider unavailable"))
        val pageResult = provider.resolvePage(preview.sourceUrl, cursor, options)
        if (pageResult is ProviderResult.Collection) {
            albumPreviewStore.appendPage(pageResult.preview, pageResult.preview.entries)
        }
        return pageResult
    }

    suspend fun enqueueResolvedItems(
        items: List<ResolvedMediaItem>,
        albumId: String?,
        albumTitle: String?,
        destinationRootUri: String? = null,
    ): EnqueueOutcome.Queued = withContext(dispatchers.io) {
        val settings = settingsStore.current()
        val insertedIds = mutableListOf<String>()
        var skippedDuplicates = 0
        var order = repository.nextQueueOrder()

        for (resolved in items) {
            val canonical = canonicalKeyFor(resolved)
            val existingInQueue = repository.findDuplicateInQueueOrActive(
                canonicalUrl = canonical,
                providerId = resolved.providerId,
                providerFileId = resolved.providerFileId,
            )
            if (existingInQueue != null && existingInQueue.state != DownloadState.FAILED && existingInQueue.state != DownloadState.AMBIGUOUS) {
                skippedDuplicates++
                continue
            }

            if (settings.duplicatePolicy == DuplicatePolicy.SKIP) {
                val alreadyCompleted = repository.findDuplicateCompletedRecord(
                    canonicalUrl = canonical,
                    providerId = resolved.providerId,
                    providerFileId = resolved.providerFileId,
                    providerChecksum = resolved.expectedChecksum,
                )
                if (alreadyCompleted != null) {
                    skippedDuplicates++
                    continue
                }
            }

            val id = UUID.randomUUID().toString()
            val now = clock.nowEpochMillis()
            val partFile = storageManager.partFileFor(id)
            val safeName = FilenameSanitizer.sanitizeFileName(resolved.filename, fallback = "download")
            val mergedHeaders = credentialStore.getProviderCustomHeaders(resolved.providerId) + resolved.headers
            ephemeralHeaders[id] = mergedHeaders

            val initialState = if (resolved.downloadUrl != null) DownloadState.READY else DownloadState.PENDING
            val item = DownloadItem(
                id = id,
                providerId = resolved.providerId,
                providerFileId = resolved.providerFileId,
                albumId = albumId,
                albumTitle = albumTitle,
                relativeFolderPath = FilenameSanitizer.sanitizeRelativePath(resolved.relativeFolderPath),
                originalUrl = resolved.originalUrl,
                canonicalUrl = canonical,
                sourcePageUrl = resolved.sourcePageUrl,
                resolvedDownloadUrl = resolved.downloadUrl,
                fileName = safeName,
                mediaType = resolved.mediaType,
                mimeType = resolved.mimeType ?: FilenameSanitizer.mimeTypeForExtension(
                    FilenameSanitizer.extensionOf(safeName),
                ),
                thumbnailUrl = resolved.thumbnailUrl,
                expectedSizeBytes = resolved.expectedSizeBytes,
                state = initialState,
                expectedChecksum = resolved.expectedChecksum,
                checksumAlgorithm = resolved.checksumAlgorithm,
                supportsRangeResume = resolved.supportsRangeResume,
                headers = mergedHeaders,
                contentTransform = resolved.contentTransform,
                destinationRootUri = destinationRootUri ?: settings.destinationTreeUri,
                partFilePath = partFile.absolutePath,
                queueOrder = order++,
                maxRetries = settings.maxRetries,
                expiresAtEpochMillis = resolved.expiresAtEpochMillis,
                createdAtMillis = now,
                updatedAtMillis = now,
            )
            repository.insertItem(item)
            insertedIds += id
        }

        if (insertedIds.isNotEmpty()) {
            kickQueue()
        }
        return@withContext EnqueueOutcome.Queued(insertedIds, skippedDuplicates)
    }

    suspend fun pauseItem(itemId: String, reason: String = USER_PAUSE_REASON) = withContext(dispatchers.io) {
        pauseItemInternal(itemId, reason)
        if (reason == USER_PAUSE_REASON) {
            kickQueue()
        }
    }

    private suspend fun pauseItemInternal(itemId: String, reason: String) {
        val current = repository.getById(itemId) ?: return
        if (!current.state.canPause) return
        val runningJob = activeJobs[itemId]
        controls[itemId]?.let {
            it.pauseRequested.set(true)
            it.activeCall?.cancel()
        }
        runningJob?.cancel()
        withTimeoutOrNull(1_500L) { runningJob?.join() }
        activeJobs.remove(itemId, runningJob)
        withContext(NonCancellable) {
            val latest = repository.getById(itemId)
            if (latest != null && latest.state.canPause) {
                val partLen = storageManager.partFileFor(itemId, latest.partFilePath)
                    .takeIf { it.exists() }?.length()
                if (partLen != null && partLen > latest.downloadedBytes) {
                    repository.updateProgress(itemId, partLen, 0L, latest.expectedSizeBytes)
                }
                runCatching {
                    repository.transitionState(
                        itemId = itemId,
                        targetState = DownloadState.PAUSED,
                        pauseReason = reason,
                    )
                }
            }
        }
    }

    suspend fun pauseAllActive(reason: String = USER_PAUSE_REASON) = withContext(dispatchers.io) {
        val toPauseIds = dispatchMutex.withLock {
            // Pause queued/pending items first so cancelled active workers cannot trigger kickQueue on them.
            val queued = repository.getNextQueuedBatch(500)
            for (item in queued) {
                if (!activeJobs.containsKey(item.id) && item.state.canPause) {
                    runCatching {
                        repository.transitionState(
                            itemId = item.id,
                            targetState = DownloadState.PAUSED,
                            pauseReason = reason,
                        )
                    }
                }
            }
            activeJobs.keys.toList()
        }
        for (id in toPauseIds) {
            pauseItemInternal(id, reason)
        }
    }

    suspend fun resumeItem(itemId: String) = withContext(dispatchers.io) {
        val runningJob = activeJobs[itemId]
        if (runningJob != null && runningJob.isCancelled) {
            withTimeoutOrNull(1_500L) { runningJob.join() }
            activeJobs.remove(itemId, runningJob)
        }
        val item = repository.getById(itemId) ?: return@withContext
        if (!item.state.canResume && item.state != DownloadState.AMBIGUOUS && item.state != DownloadState.FAILED) {
            return@withContext
        }
        val nextState = if (item.resolvedDownloadUrl != null) DownloadState.READY else DownloadState.PENDING
        repository.transitionState(
            itemId = itemId,
            targetState = nextState,
            clearPauseReason = true,
            clearErrorReason = true,
        )
        kickQueue()
    }

    suspend fun resumeAllPaused() = withContext(dispatchers.io) {
        val pausedItems = repository.observeQueueItems().first()
            .filter { it.state == DownloadState.PAUSED || it.state == DownloadState.AMBIGUOUS }
        var resumedAny = false
        for (item in pausedItems) {
            val oldJob = activeJobs[item.id]
            if (oldJob != null && oldJob.isCancelled) {
                withTimeoutOrNull(1_500L) { oldJob.join() }
                activeJobs.remove(item.id, oldJob)
            }
            val nextState = if (item.resolvedDownloadUrl != null) DownloadState.READY else DownloadState.PENDING
            runCatching {
                repository.transitionState(
                    itemId = item.id,
                    targetState = nextState,
                    clearPauseReason = true,
                    clearErrorReason = true,
                )
                resumedAny = true
            }
        }
        if (resumedAny) {
            kickQueue()
        }
    }

    suspend fun retryItem(itemId: String) = withContext(dispatchers.io) {
        val runningJob = activeJobs[itemId]
        if (runningJob != null && runningJob.isCancelled) {
            withTimeoutOrNull(1_500L) { runningJob.join() }
            activeJobs.remove(itemId, runningJob)
        }
        val item = repository.getById(itemId) ?: return@withContext
        if (!item.state.canRetry) return@withContext
        val nextState = if (item.resolvedDownloadUrl != null) DownloadState.READY else DownloadState.PENDING
        repository.transitionState(
            itemId = itemId,
            targetState = nextState,
            retryCount = 0,
            clearPauseReason = true,
            clearErrorReason = true,
        )
        kickQueue()
    }

    suspend fun retryAllFailed() = withContext(dispatchers.io) {
        val all = repository.getRetryableItems()
        var retriedAny = false
        for (item in all) {
            if (item.state.canRetry) {
                val nextState = if (item.resolvedDownloadUrl != null) DownloadState.READY else DownloadState.PENDING
                runCatching {
                    repository.transitionState(
                        itemId = item.id,
                        targetState = nextState,
                        retryCount = 0,
                        clearPauseReason = true,
                        clearErrorReason = true,
                    )
                    retriedAny = true
                }
            }
        }
        if (retriedAny) {
            kickQueue()
        }
    }

    suspend fun cancelItem(itemId: String) = withContext(dispatchers.io) {
        val current = repository.getById(itemId) ?: return@withContext
        if (!current.state.canCancel) return@withContext
        val runningJob = activeJobs[itemId]
        controls[itemId]?.let {
            it.cancelRequested.set(true)
            it.activeCall?.cancel()
        }
        runningJob?.cancel()
        withTimeoutOrNull(1_500L) { runningJob?.join() }
        activeJobs.remove(itemId, runningJob)
        val partFile = storageManager.partFileFor(itemId, current.partFilePath)
        storageManager.deletePartFileSafely(partFile)
        ephemeralHeaders.remove(itemId)
        withContext(NonCancellable) {
            runCatching {
                repository.transitionState(
                    itemId = itemId,
                    targetState = DownloadState.CANCELLED,
                    downloadedBytes = 0L,
                    clearPauseReason = true,
                    recordHistoryReason = "Cancelled by user",
                )
            }
        }
        kickQueue()
    }

    suspend fun moveQueueItem(firstId: String, secondId: String) {
        repository.swapQueueOrder(firstId, secondId)
    }

    suspend fun kickQueue() {
        dispatchMutex.withLock {
            val settings = settingsStore.current()
            val pauseReason = conditionChecker.evaluatePauseReason(settings)
            if (pauseReason != null) {
                pauseActiveItemsForCondition(pauseReason, settings)
                return
            }

            val limit = settings.maxConcurrentDownloads.coerceIn(1, 4)
            val availableSlots = (limit - activeJobs.size).coerceAtLeast(0)
            if (availableSlots == 0) return

            val candidates = repository.getNextQueuedBatch(availableSlots * 2)
                .filter { !activeJobs.containsKey(it.id) }
                .take(availableSlots)

            if (candidates.isEmpty()) return

            serviceController.ensureForegroundTransferRunning()

            for (candidate in candidates) {
                val control = TransferControl()
                controls[candidate.id] = control
                val job = scope.launch {
                    try {
                        processItem(candidate.id, control)
                    } finally {
                        activeJobs.remove(candidate.id, coroutineContext[Job])
                        controls.remove(candidate.id, control)
                        scope.launch { kickQueue() }
                    }
                }
                activeJobs[candidate.id] = job
            }
        }
    }

    suspend fun pauseActiveItemsForCondition(reason: String, settings: AppSettings) {
        val queued = repository.getNextQueuedBatch(500)
        for (item in queued) {
            if (!activeJobs.containsKey(item.id) && item.state.canPause) {
                runCatching {
                    repository.transitionState(
                        itemId = item.id,
                        targetState = DownloadState.PAUSED,
                        pauseReason = reason,
                    )
                }
            }
        }
        val activeIds = activeJobs.keys.toList()
        for (id in activeIds) {
            pauseItemInternal(id, reason)
        }
        if (activeIds.isNotEmpty() || queued.isNotEmpty()) {
            serviceController.scheduleDeferredRecovery(settings)
        }
    }

    suspend fun resumeAutoPausedItems() {
        val settings = settingsStore.current()
        if (conditionChecker.evaluatePauseReason(settings) != null) return
        val paused = repository.getAutoPausedItems()
        var resumedAny = false
        for (item in paused) {
            val reason = item.pauseReason ?: continue
            if (reason == USER_PAUSE_REASON) continue
            val nextState = if (item.resolvedDownloadUrl != null) DownloadState.READY else DownloadState.PENDING
            runCatching {
                repository.transitionState(
                    itemId = item.id,
                    targetState = nextState,
                    clearPauseReason = true,
                )
                resumedAny = true
            }
        }
        if (resumedAny) {
            kickQueue()
        }
    }

    private suspend fun processItem(itemId: String, control: TransferControl) {
        var item = repository.getById(itemId) ?: return
        val settings = settingsStore.current()
        val provider = providerRegistry.providerById(item.providerId)
            ?: providerRegistry.providerForUrl(item.originalUrl)

        try {
            if (item.state == DownloadState.PENDING ||
                item.state == DownloadState.AMBIGUOUS ||
                item.resolvedDownloadUrl.isNullOrBlank() ||
                isExpired(item) ||
                (item.providerId == ProviderId.GOFILE && !ephemeralHeaders.containsKey(item.id))
            ) {
                item = resolveOrRefreshForExecution(item, provider)
            }

            if (item.state == DownloadState.READY) {
                item = repository.transitionState(
                    itemId = item.id,
                    targetState = DownloadState.DOWNLOADING,
                    clearPauseReason = true,
                    clearErrorReason = true,
                )
            }

            storageManager.ensureSufficientStorage(
                expectedBytes = item.expectedSizeBytes,
                settings = settings,
                destinationTreeUri = item.destinationRootUri ?: settings.destinationTreeUri,
            )

            val destinationUriRoot = item.destinationRootUri ?: settings.destinationTreeUri
            if (!destinationUriRoot.isNullOrBlank() &&
                !destinationUriRoot.startsWith("file://") &&
                !storageManager.hasPersistedTreePermission(destinationUriRoot)
            ) {
                throw DestinationUnavailableException(
                    "Storage folder permission was revoked. Re-select your download folder in Settings.",
                    permissionRevoked = true,
                )
            }

            val transferOutcome = executeHttpTransferWithRetries(item, provider, settings, control)
            item = repository.getById(item.id) ?: item

            verifyAndCommit(item, transferOutcome, settings)
        } catch (e: PausedSignalException) {
            withContext(NonCancellable) {
                if (controls[itemId] === control && repository.getById(itemId)?.state?.canPause == true) {
                    runCatching {
                        repository.transitionState(
                            itemId = itemId,
                            targetState = DownloadState.PAUSED,
                            pauseReason = e.reason,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (control.cancelRequested.get()) {
                    val partFile = storageManager.partFileFor(itemId, item.partFilePath)
                    storageManager.deletePartFileSafely(partFile)
                } else if (control.pauseRequested.get()) {
                    val current = repository.getById(itemId)
                    if (controls[itemId] === control && current != null && current.state.canPause) {
                        runCatching {
                            repository.transitionState(
                                itemId = itemId,
                                targetState = DownloadState.PAUSED,
                                pauseReason = USER_PAUSE_REASON,
                            )
                        }
                    }
                } else {
                    // Unexpected cancellation (e.g. service killed): mark ambiguous if bytes written
                    val current = repository.getById(itemId)
                    if (controls[itemId] === control && current != null && current.state == DownloadState.DOWNLOADING) {
                        runCatching {
                            repository.transitionState(
                                itemId = itemId,
                                targetState = DownloadState.AMBIGUOUS,
                                pauseReason = "Transfer interrupted; partial data retained for safe check",
                            )
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                if (control.pauseRequested.get()) {
                    val current = repository.getById(itemId)
                    if (controls[itemId] === control && current != null && current.state.canPause) {
                        runCatching {
                            repository.transitionState(
                                itemId = itemId,
                                targetState = DownloadState.PAUSED,
                                pauseReason = USER_PAUSE_REASON,
                            )
                        }
                    }
                    return@withContext
                }
                if (control.cancelRequested.get()) return@withContext

                val message = e.message ?: e.javaClass.simpleName
                logger.e("Engine", "Download failed for ${item.fileName}: $message", source = item.originalUrl, throwable = e)
                val current = repository.getById(itemId) ?: return@withContext
                if (current.state != DownloadState.FAILED && current.state != DownloadState.COMPLETED && current.state != DownloadState.CANCELLED) {
                    runCatching {
                        repository.transitionState(
                            itemId = itemId,
                            targetState = DownloadState.FAILED,
                            errorReason = message,
                            recordHistoryReason = message,
                        )
                    }
                    notifier.notifyOutcome(
                        title = "Download failed: ${item.fileName}",
                        message = message,
                        notificationsEnabled = settings.notificationsEnabled,
                        idSeed = item.id.hashCode(),
                    )
                }
            }
        }
    }

    private suspend fun resolveOrRefreshForExecution(
        item: DownloadItem,
        provider: DownloadProvider?,
    ): DownloadItem {
        val resolving = if (item.state != DownloadState.RESOLVING) {
            repository.transitionState(itemId = item.id, targetState = DownloadState.RESOLVING)
        } else {
            item
        }
        if (provider == null) {
            throw IOException("Provider ${item.providerId.displayName} is unavailable")
        }

        if (resolving.resolvedDownloadUrl.isNullOrBlank()) {
            when (val res = provider.resolve(resolving.originalUrl)) {
                is ProviderResult.SingleFile -> {
                    val merged = credentialStore.getProviderCustomHeaders(resolving.providerId) + res.item.headers
                    ephemeralHeaders[resolving.id] = merged
                    return repository.transitionState(
                        itemId = resolving.id,
                        targetState = DownloadState.READY,
                        resolvedDownloadUrl = res.item.downloadUrl ?: throw IOException("No download URL returned"),
                        fileName = res.item.filename,
                        mimeType = res.item.mimeType,
                        expectedSizeBytes = res.item.expectedSizeBytes,
                        expiresAtEpochMillis = res.item.expiresAtEpochMillis,
                        supportsRangeResume = res.item.supportsRangeResume,
                    )
                }
                is ProviderResult.Failure -> throw IOException(res.error.message)
                is ProviderResult.RequiresPassword -> throw IOException(res.message)
                is ProviderResult.RequiresAuthentication -> throw IOException(res.message)
                is ProviderResult.Collection -> throw IOException("Expected file URL, received collection")
            }
        }

        return when (val refreshed = provider.refreshDownloadUrl(resolving)) {
            is DownloadResult.Refreshed -> {
                val merged = credentialStore.getProviderCustomHeaders(resolving.providerId) + refreshed.headers
                ephemeralHeaders[resolving.id] = merged
                val changed = hasValidatorChanged(
                    oldETag = resolving.eTag,
                    newETag = refreshed.eTag,
                    oldLastModified = resolving.lastModified,
                    newLastModified = refreshed.lastModified,
                    oldSize = resolving.expectedSizeBytes,
                    newSize = refreshed.expectedSizeBytes,
                )
                if (changed) {
                    val part = storageManager.partFileFor(resolving.id, resolving.partFilePath)
                    storageManager.deletePartFileSafely(part)
                }
                repository.transitionState(
                    itemId = resolving.id,
                    targetState = DownloadState.READY,
                    resolvedDownloadUrl = refreshed.downloadUrl,
                    expectedSizeBytes = refreshed.expectedSizeBytes,
                    downloadedBytes = if (changed) 0L else null,
                    eTag = refreshed.eTag,
                    lastModified = refreshed.lastModified,
                    expiresAtEpochMillis = refreshed.expiresAtEpochMillis,
                )
            }
            is DownloadResult.Unchanged -> {
                val merged = credentialStore.getProviderCustomHeaders(resolving.providerId) + refreshed.headers
                ephemeralHeaders[resolving.id] = merged
                repository.transitionState(
                    itemId = resolving.id,
                    targetState = DownloadState.READY,
                    resolvedDownloadUrl = refreshed.downloadUrl,
                )
            }
            is DownloadResult.RequiresAuth -> throw IOException(refreshed.message)
            is DownloadResult.Expired -> throw IOException(refreshed.message)
            is DownloadResult.Failed -> throw IOException(refreshed.error.message)
        }
    }

    private suspend fun executeHttpTransferWithRetries(
        initialItem: DownloadItem,
        provider: DownloadProvider?,
        settings: AppSettings,
        control: TransferControl,
    ): TransferResult {
        var currentItem = initialItem
        var attempt = 0
        var linkRefreshCount = 0

        while (true) {
            if (control.pauseRequested.get()) throw PausedSignalException(USER_PAUSE_REASON)
            if (control.cancelRequested.get()) throw CancellationException("Cancelled")
            conditionChecker.evaluatePauseReason(settings)?.let { reason ->
                serviceController.scheduleDeferredRecovery(settings)
                throw PausedSignalException(reason)
            }

            try {
                return attemptSingleHttpTransfer(currentItem, settings, control)
            } catch (expired: LinkExpiredException) {
                if (provider == null || linkRefreshCount >= MAX_LINK_REFRESHES) {
                    throw IOException(expired.detailMessage)
                }
                linkRefreshCount++
                logger.i("Engine", "Refreshing expired link for ${currentItem.fileName} (${expired.reasonTag})")
                repository.transitionState(
                    itemId = currentItem.id,
                    targetState = DownloadState.RESOLVING,
                    pauseReason = "Refreshing expired download link…",
                )
                currentItem = resolveOrRefreshForExecution(
                    repository.getById(currentItem.id) ?: currentItem,
                    provider,
                )
                currentItem = repository.transitionState(
                    itemId = currentItem.id,
                    targetState = DownloadState.DOWNLOADING,
                    clearPauseReason = true,
                )
            } catch (restart: RestartFromScratchException) {
                logger.w("Engine", "Restarting ${currentItem.fileName} from byte 0: ${restart.reason}")
                val partFile = storageManager.partFileFor(currentItem.id, currentItem.partFilePath)
                storageManager.deletePartFileSafely(partFile)
                currentItem = repository.getById(currentItem.id) ?: currentItem
                repository.updateProgress(currentItem.id, 0L, 0L, currentItem.expectedSizeBytes)
                currentItem = currentItem.copy(
                    downloadedBytes = 0L,
                    eTag = null,
                    lastModified = null,
                    supportsRangeResume = restart.rangeSupported,
                )
                // Retry immediately once without wasting transient retry count on remote change/range reset
                if (attempt > settings.maxRetries) throw IOException(restart.reason)
                attempt++
            } catch (retryable: RetryableTransferException) {
                if (attempt >= settings.maxRetries) {
                    throw IOException(retryable.message, retryable)
                }
                attempt++
                val delayMs = retryable.retryAfterSeconds?.let { (it.coerceIn(1L, 30L)) * 1000L }
                    ?: (minOf(1L shl attempt, 16L) * 1000L)
                logger.w(
                    "Engine",
                    "Transient failure for ${currentItem.fileName} (${retryable.message}); retry $attempt/${settings.maxRetries} in ${delayMs}ms",
                )
                currentItem = repository.getById(currentItem.id)?.let {
                    it.copy(retryCount = attempt)
                } ?: currentItem
                delay(delayMs)
            }
        }
    }

    private suspend fun attemptSingleHttpTransfer(
        item: DownloadItem,
        settings: AppSettings,
        control: TransferControl,
    ): TransferResult {
        val downloadUrl = item.resolvedDownloadUrl
            ?: throw IOException("Download URL not resolved")
        val partFile = storageManager.partFileFor(item.id, item.partFilePath)
        partFile.parentFile?.mkdirs()

        val canResume = item.contentTransform == ContentTransformSpec.None &&
            item.supportsRangeResume != false
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (!canResume && existingBytes > 0L) {
            storageManager.deletePartFileSafely(partFile)
            existingBytes = 0L
        }

        val effectiveHeaders = buildMap {
            putAll(item.headers)
            putAll(credentialStore.getProviderCustomHeaders(item.providerId))
            putAll(ephemeralHeaders[item.id].orEmpty())
            if (!containsKey("User-Agent")) {
                put("User-Agent", settings.customUserAgent)
            }
        }

        val requestBuilder = Request.Builder().url(downloadUrl)
        effectiveHeaders.forEach { (k, v) -> requestBuilder.header(k, v) }
        if (canResume && existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        val call = httpClient.newCall(requestBuilder.build())
        control.activeCall = call
        try {
            val response: Response = try {
                call.execute()
            } catch (e: IOException) {
                if (control.pauseRequested.get()) throw PausedSignalException(USER_PAUSE_REASON)
                if (control.cancelRequested.get()) throw CancellationException("Cancelled")
                throw RetryableTransferException("Network error: ${e.message ?: e.javaClass.simpleName}", cause = e)
            }

            response.use { resp ->
                val code = resp.code
                when {
                    code == 401 || code == 403 || code == 410 ->
                        throw LinkExpiredException(code)
                    code == 416 -> {
                        val contentRange = resp.header("Content-Range")
                        val totalFrom416 = parseTotalFromContentRange(contentRange)
                        if (totalFrom416 != null && totalFrom416 > 0L && existingBytes == totalFrom416) {
                            return TransferResult(
                                finalFileName = item.fileName,
                                mimeType = item.mimeType,
                                expectedSizeBytes = totalFrom416,
                                megaMacVerified = false,
                                rangeNote = null,
                            )
                        }
                        throw RestartFromScratchException("Server rejected byte range (HTTP 416); restarting safely", rangeSupported = item.supportsRangeResume)
                    }
                    code == 429 -> {
                        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        throw RetryableTransferException("Rate limited (HTTP 429)", retryAfterSeconds = retryAfter ?: 5L)
                    }
                    code == 408 || code in 500..599 ->
                        throw RetryableTransferException("Server error (HTTP $code)")
                    code !in 200..299 ->
                        throw IOException("HTTP $code: ${resp.message.ifBlank { "Request failed" }}")
                }

                val body = resp.body ?: throw RetryableTransferException("Empty HTTP response body")
                val resolvedMimeRaw = resp.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                if (expectsBinaryMedia(item.mediaType) && FilenameSanitizer.isHtmlMime(resolvedMimeRaw)) {
                    throw LinkExpiredException(
                        code = code,
                        reasonTag = "HTML response",
                        detailMessage = "Server returned an HTML web page instead of ${item.mediaType.name.lowercase()} media (link expired or blocked)",
                    )
                }
                val responseETag = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                val responseLastMod = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                val acceptRanges = resp.header("Accept-Ranges")?.lowercase()
                val headerSupportsRange = when {
                    acceptRanges == null -> null
                    acceptRanges.contains("bytes") -> true
                    acceptRanges.contains("none") -> false
                    else -> null
                }

                var rangeNote: String? = null
                val startOffset: Long
                val totalExpectedBytes: Long?

                if (existingBytes > 0L && canResume) {
                    if (code == 200) {
                        // Server ignored Range header: do NOT append; restart cleanly
                        storageManager.deletePartFileSafely(partFile)
                        startOffset = 0L
                        totalExpectedBytes = body.contentLength().takeIf { it > 0L } ?: item.expectedSizeBytes
                        rangeNote = "Server does not support byte-range resume; restarted transfer cleanly"
                        repository.updateTransferMetadata(
                            itemId = item.id,
                            downloadedBytes = 0L,
                            supportsRangeResume = false,
                            eTag = responseETag,
                            lastModified = responseLastMod,
                            pauseReason = rangeNote,
                        )
                    } else if (code == 206) {
                        val parsedRange = parseContentRange(resp.header("Content-Range"))
                        if (parsedRange == null || parsedRange.start != existingBytes) {
                            throw RestartFromScratchException(
                                "Invalid Content-Range (${resp.header("Content-Range")}) for offset $existingBytes",
                                rangeSupported = false,
                            )
                        }
                        if (hasValidatorChanged(
                                oldETag = item.eTag,
                                newETag = responseETag,
                                oldLastModified = item.lastModified,
                                newLastModified = responseLastMod,
                                oldSize = item.expectedSizeBytes,
                                newSize = parsedRange.total ?: item.expectedSizeBytes,
                            )
                        ) {
                            throw RestartFromScratchException(
                                "Remote file changed since pause (ETag/Last-Modified/size mismatch)",
                                rangeSupported = true,
                            )
                        }
                        startOffset = existingBytes
                        totalExpectedBytes = parsedRange.total
                            ?: body.contentLength().takeIf { it > 0L }?.let { startOffset + it }
                            ?: item.expectedSizeBytes
                    } else {
                        throw RestartFromScratchException("Unexpected HTTP $code on resumed range request", rangeSupported = false)
                    }
                } else {
                    startOffset = 0L
                    val contentLen = body.contentLength().takeIf { it > 0L }
                    totalExpectedBytes = contentLen ?: item.expectedSizeBytes
                    val dispositionName = FilenameSanitizer.parseContentDispositionFilename(
                        resp.header("Content-Disposition"),
                    )
                    val improvedName = improveFileName(
                        currentName = item.fileName,
                        dispositionName = dispositionName,
                        mimeType = resolvedMimeRaw,
                        fallbackUrl = downloadUrl,
                        mediaType = item.mediaType,
                    )
                    val improvedExt = FilenameSanitizer.extensionOf(improvedName)
                    val effectiveMime = chooseEffectiveMime(
                        resolvedMime = resolvedMimeRaw,
                        existingMime = item.mimeType,
                        fileExtension = improvedExt,
                        mediaType = item.mediaType,
                    )
                    repository.updateTransferMetadata(
                        itemId = item.id,
                        fileName = improvedName,
                        mimeType = effectiveMime,
                        expectedSizeBytes = totalExpectedBytes,
                        eTag = responseETag,
                        lastModified = responseLastMod,
                        supportsRangeResume = headerSupportsRange ?: item.supportsRangeResume,
                    )
                }

                storageManager.ensureSufficientStorage(
                    expectedBytes = totalExpectedBytes?.let { (it - startOffset).coerceAtLeast(0L) },
                    settings = settings,
                    destinationTreeUri = item.destinationRootUri ?: settings.destinationTreeUri,
                )

                val megaSpec = item.contentTransform as? ContentTransformSpec.MegaAesCtr
                var megaMacVerified = false

                if (megaSpec != null) {
                    FileOutputStream(partFile, false).use { output ->
                        val decoder = MegaCtrStreamDecoder(megaSpec)
                        var lastReportMs = clock.nowEpochMillis()
                        var lastReportBytes = 0L
                        val summary = decoder.decryptAndWrite(
                            input = body.byteStream(),
                            output = output,
                            onBytesWritten = { totalWritten ->
                                val now = clock.nowEpochMillis()
                                val dt = now - lastReportMs
                                if (dt >= PROGRESS_INTERVAL_MS) {
                                    val speed = ((totalWritten - lastReportBytes) * 1000L) / dt.coerceAtLeast(1L)
                                    lastReportMs = now
                                    lastReportBytes = totalWritten
                                    scope.launch {
                                        repository.updateProgress(item.id, totalWritten, speed, totalExpectedBytes)
                                    }
                                }
                            },
                            isCancelledOrPaused = {
                                control.pauseRequested.get() || control.cancelRequested.get()
                            },
                        )
                        output.fd.sync()
                        megaMacVerified = summary.macVerified
                    }
                } else {
                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (startOffset > 0L) {
                            raf.seek(startOffset)
                        } else {
                            raf.setLength(0L)
                        }
                        val buffer = ByteArray(16 * 1024)
                        var written = startOffset
                        var lastReportMs = clock.nowEpochMillis()
                        var lastReportBytes = startOffset

                        body.byteStream().use { input ->
                            while (true) {
                                if (control.pauseRequested.get()) {
                                    runCatching { raf.fd.sync() }
                                    withContext(NonCancellable) {
                                        repository.updateProgress(item.id, written, 0L, totalExpectedBytes)
                                    }
                                    throw PausedSignalException(USER_PAUSE_REASON)
                                }
                                if (control.cancelRequested.get()) {
                                    throw CancellationException("Cancelled")
                                }
                                val read = try {
                                    input.read(buffer)
                                } catch (e: IOException) {
                                    if (control.pauseRequested.get()) {
                                        runCatching { raf.fd.sync() }
                                        withContext(NonCancellable) {
                                            repository.updateProgress(item.id, written, 0L, totalExpectedBytes)
                                        }
                                        throw PausedSignalException(USER_PAUSE_REASON)
                                    }
                                    if (control.cancelRequested.get()) throw CancellationException("Cancelled")
                                    throw RetryableTransferException("Stream interrupted: ${e.message}", cause = e)
                                }
                                if (read == -1) break
                                raf.write(buffer, 0, read)
                                written += read

                                val now = clock.nowEpochMillis()
                                val dt = now - lastReportMs
                                if (dt >= PROGRESS_INTERVAL_MS) {
                                    val speed = ((written - lastReportBytes) * 1000L) / dt.coerceAtLeast(1L)
                                    lastReportMs = now
                                    lastReportBytes = written
                                    repository.updateProgress(item.id, written, speed, totalExpectedBytes)
                                }
                            }
                        }
                        raf.fd.sync()
                        repository.updateProgress(item.id, written, 0L, totalExpectedBytes)
                    }
                }

                val latest = repository.getById(item.id) ?: item
                return TransferResult(
                    finalFileName = latest.fileName,
                    mimeType = latest.mimeType,
                    expectedSizeBytes = totalExpectedBytes,
                    megaMacVerified = megaMacVerified,
                    rangeNote = rangeNote,
                )
            }
        } finally {
            control.activeCall = null
        }
    }

    private suspend fun verifyAndCommit(
        item: DownloadItem,
        outcome: TransferResult,
        settings: AppSettings,
    ) {
        var verifying = repository.transitionState(
            itemId = item.id,
            targetState = DownloadState.VERIFYING,
            clearPauseReason = true,
        )
        val partFile = storageManager.partFileFor(verifying.id, verifying.partFilePath)
        val prefixBuffer = ByteArray(512)
        val prefixRead = runCatching {
            FileInputStream(partFile).use { input -> input.read(prefixBuffer).coerceAtLeast(0) }
        }.getOrDefault(0)
        val sniffed = FilenameSanitizer.sniffMagicBytes(prefixBuffer, prefixRead)
        if (sniffed?.isHtmlOrTextError == true && expectsBinaryMedia(verifying.mediaType)) {
            storageManager.deletePartFileSafely(partFile)
            throw IOException(
                "Downloaded file was HTML/UTF-8 text instead of valid ${verifying.mediaType.name.lowercase()} media",
            )
        }

        val currentExt = FilenameSanitizer.extensionOf(verifying.fileName)
        if ((!FilenameSanitizer.isRecognizedExtension(currentExt) || FilenameSanitizer.isGenericBinaryMime(verifying.mimeType)) &&
            sniffed != null &&
            !sniffed.isHtmlOrTextError
        ) {
            val repairedName = if (FilenameSanitizer.isRecognizedExtension(currentExt)) {
                verifying.fileName
            } else {
                FilenameSanitizer.sanitizeFileName("${verifying.fileName}.${sniffed.extension}")
            }
            val repairedMime = if (FilenameSanitizer.isGenericBinaryMime(verifying.mimeType) ||
                FilenameSanitizer.isHtmlMime(verifying.mimeType)
            ) {
                sniffed.mimeType
            } else {
                verifying.mimeType
            }
            repository.updateTransferMetadata(
                itemId = verifying.id,
                fileName = repairedName,
                mimeType = repairedMime,
            )
            verifying = verifying.copy(fileName = repairedName, mimeType = repairedMime)
        }

        val needsMd5 = verifying.checksumAlgorithm.equals("MD5", ignoreCase = true)
        val hashes = storageManager.computeStagingHashes(partFile, computeMd5 = needsMd5)

        val expectedSize = outcome.expectedSizeBytes ?: verifying.expectedSizeBytes
        if (expectedSize != null && expectedSize > 0L && hashes.sizeBytes != expectedSize) {
            throw IOException("File size mismatch: expected $expectedSize bytes, downloaded ${hashes.sizeBytes} bytes")
        }

        val verificationStatus = when {
            outcome.megaMacVerified -> VerificationStatus.CHECKSUM_VERIFIED
            !verifying.expectedChecksum.isNullOrBlank() && verifying.checksumAlgorithm.equals("SHA-256", true) -> {
                if (!hashes.sha256Hex.equals(verifying.expectedChecksum, ignoreCase = true)) {
                    throw IOException("SHA-256 verification failed")
                }
                VerificationStatus.CHECKSUM_VERIFIED
            }
            !verifying.expectedChecksum.isNullOrBlank() && verifying.checksumAlgorithm.equals("MD5", true) -> {
                val actualMd5 = hashes.md5Hex ?: throw IOException("MD5 digest unavailable")
                if (!actualMd5.equals(verifying.expectedChecksum, ignoreCase = true)) {
                    throw IOException("MD5 verification failed")
                }
                VerificationStatus.CHECKSUM_VERIFIED
            }
            expectedSize != null && expectedSize > 0L -> VerificationStatus.SIZE_VERIFIED
            else -> VerificationStatus.TRANSFER_COMPLETED
        }

        if (settings.duplicatePolicy == DuplicatePolicy.SKIP) {
            val dupByHash = repository.findCompletedBySha256(hashes.sha256Hex)
            if (dupByHash != null) {
                repository.transitionState(
                    itemId = verifying.id,
                    targetState = DownloadState.CANCELLED,
                    computedSha256 = hashes.sha256Hex,
                    verificationStatus = verificationStatus,
                    recordHistoryReason = "Skipped duplicate file (SHA-256 matches ${dupByHash.fileName})",
                )
                storageManager.deletePartFileSafely(partFile)
                ephemeralHeaders.remove(verifying.id)
                logger.i("Engine", "Skipped SHA-256 duplicate ${verifying.fileName}")
                return
            }
        }

        val committed = storageManager.commitPartToDestination(partFile, verifying, settings)
        repository.completeDownloadAtomically(
            itemId = verifying.id,
            destinationUri = committed.destinationUri,
            finalFileName = committed.finalFileName,
            finalSizeBytes = committed.finalSizeBytes,
            computedSha256 = hashes.sha256Hex,
            verificationStatus = verificationStatus,
        )
        // Commit succeeded; cleanup failures never revert the completed state
        storageManager.deletePartFileSafely(partFile)
        ephemeralHeaders.remove(verifying.id)
        logger.i("Engine", "Completed ${committed.finalFileName} (${verificationStatus.label})")
        notifier.notifyOutcome(
            title = "Download complete",
            message = "${committed.finalFileName} (${verificationStatus.label})",
            notificationsEnabled = settings.notificationsEnabled,
            idSeed = verifying.id.hashCode(),
        )
    }

    private fun canonicalKeyFor(resolved: ResolvedMediaItem): String =
        if (resolved.providerId == ProviderId.MEGA) {
            resolved.originalUrl.trim()
        } else {
            UrlValidator.normalizeForDedupe(resolved.sourcePageUrl ?: resolved.originalUrl)
        }

    private fun isExpired(item: DownloadItem): Boolean {
        val exp = item.expiresAtEpochMillis ?: return false
        return clock.nowEpochMillis() >= (exp - 15_000L)
    }

    private fun hasValidatorChanged(
        oldETag: String?,
        newETag: String?,
        oldLastModified: String?,
        newLastModified: String?,
        oldSize: Long?,
        newSize: Long?,
    ): Boolean {
        if (!oldETag.isNullOrBlank() && !newETag.isNullOrBlank() && oldETag != newETag) return true
        if (!oldLastModified.isNullOrBlank() && !newLastModified.isNullOrBlank() && oldLastModified != newLastModified) return true
        if (oldSize != null && oldSize > 0L && newSize != null && newSize > 0L && oldSize != newSize) return true
        return false
    }

    private fun expectsBinaryMedia(mediaType: MediaType): Boolean =
        mediaType == MediaType.VIDEO ||
            mediaType == MediaType.IMAGE ||
            mediaType == MediaType.GIF ||
            mediaType == MediaType.AUDIO ||
            mediaType == MediaType.ARCHIVE

    private fun chooseEffectiveMime(
        resolvedMime: String?,
        existingMime: String?,
        fileExtension: String,
        mediaType: MediaType,
    ): String? {
        if (FilenameSanitizer.isRecognizedExtension(fileExtension)) {
            val fromExt = FilenameSanitizer.mimeTypeForExtension(fileExtension)
            if (resolvedMime.isNullOrBlank() ||
                FilenameSanitizer.isGenericBinaryMime(resolvedMime) ||
                (expectsBinaryMedia(mediaType) && FilenameSanitizer.isHtmlMime(resolvedMime))
            ) {
                return fromExt
            }
            return resolvedMime
        }
        return resolvedMime ?: existingMime
    }

    private fun improveFileName(
        currentName: String,
        dispositionName: String?,
        mimeType: String?,
        fallbackUrl: String? = null,
        mediaType: MediaType = MediaType.OTHER,
    ): String {
        val cleanCurrent = currentName.takeIf { FilenameSanitizer.isMeaningfulFilename(it) }
            ?: fallbackUrl?.let { FilenameSanitizer.fileNameFromUrl(it, fallback = "download") }
            ?: "download"
        val validDisposition = dispositionName?.takeIf { candidate ->
            FilenameSanitizer.isMeaningfulFilename(candidate) &&
                (!FilenameSanitizer.isGenericPlaceholderName(candidate) ||
                    FilenameSanitizer.isGenericPlaceholderName(cleanCurrent))
        }
        val base = validDisposition ?: cleanCurrent
        val baseExt = FilenameSanitizer.extensionOf(base)
        if (FilenameSanitizer.isRecognizedExtension(baseExt)) return base

        val currentExt = FilenameSanitizer.extensionOf(cleanCurrent)
        if (FilenameSanitizer.isRecognizedExtension(currentExt)) {
            return FilenameSanitizer.sanitizeFileName("$base.$currentExt")
        }

        val mimeExt = if (expectsBinaryMedia(mediaType) && FilenameSanitizer.isHtmlMime(mimeType)) {
            null
        } else {
            FilenameSanitizer.extensionForMimeType(mimeType)
        }
        if (mimeExt != null) {
            return FilenameSanitizer.sanitizeFileName("$base.$mimeExt")
        }

        val urlExt = fallbackUrl?.let { FilenameSanitizer.extensionOf(FilenameSanitizer.fileNameFromUrl(it, fallback = "")) }
        if (FilenameSanitizer.isRecognizedExtension(urlExt)) {
            return FilenameSanitizer.sanitizeFileName("$base.$urlExt")
        }
        return base
    }

    private fun parseContentRange(header: String?): ParsedContentRange? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
            .find(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
        if (end < start) return null
        return ParsedContentRange(start, end, total)
    }

    private fun parseTotalFromContentRange(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""/(\d+)\s*$""").find(header.trim()) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    fun shutdown() {
        scope.cancel()
        controls.values.forEach { it.activeCall?.cancel() }
        activeJobs.clear()
        controls.clear()
    }

    private data class ParsedContentRange(val start: Long, val end: Long, val total: Long?)

    private data class TransferResult(
        val finalFileName: String,
        val mimeType: String?,
        val expectedSizeBytes: Long?,
        val megaMacVerified: Boolean,
        val rangeNote: String?,
    )

    private class TransferControl {
        val pauseRequested = AtomicBoolean(false)
        val cancelRequested = AtomicBoolean(false)
        @Volatile
        var activeCall: Call? = null
    }

    private class PausedSignalException(val reason: String) : Exception(reason)
    private class LinkExpiredException(
        val code: Int,
        val reasonTag: String = "HTTP $code",
        val detailMessage: String = "Download link expired (HTTP $code) and could not be refreshed",
    ) : Exception(detailMessage)
    private class RestartFromScratchException(val reason: String, val rangeSupported: Boolean?) : Exception(reason)
    private class RetryableTransferException(message: String, val retryAfterSeconds: Long? = null, cause: Throwable? = null) :
        IOException(message, cause)

    companion object {
        const val USER_PAUSE_REASON = "Paused by user"
        private const val MAX_LINK_REFRESHES = 2
        private const val PROGRESS_INTERVAL_MS = 250L
    }
}
