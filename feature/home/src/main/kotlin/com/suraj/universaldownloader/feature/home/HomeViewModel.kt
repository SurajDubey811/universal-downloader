package com.suraj.universaldownloader.feature.home

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.download.EnqueueOutcome
import com.suraj.universaldownloader.core.download.ProviderRegistry
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.ProviderDescriptor
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.network.DeviceConditionChecker
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.StorageManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DashboardFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAUSED("Paused"),
    FAILED("Failed"),
    COMPLETED("Done"),
}

data class HomeUiState(
    val urlInput: String = "",
    val detectedProvider: ProviderDescriptor? = null,
    val customHeaderKey: String = "",
    val customHeaderValue: String = "",
    val isResolving: Boolean = false,
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val pausedCount: Int = 0,
    val failedCount: Int = 0,
    val completedCount: Int = 0,
    val totalSpeedBytesPerSec: Long = 0L,
    val usedStorageBytes: Long = 0L,
    val availableStorageBytes: Long = 0L,
    val destinationLabel: String = "",
    val conditionPauseBanner: String? = null,
    val selectedFilter: DashboardFilter = DashboardFilter.ALL,
    val dashboardDownloads: List<DownloadItem> = emptyList(),
    val passwordPrompt: PasswordPromptState? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

data class PasswordPromptState(
    val providerId: ProviderId,
    val url: String,
    val message: String,
)

sealed interface HomeNavigationEvent {
    data class OpenAlbumPreview(val previewId: String) : HomeNavigationEvent
    data object OpenQueue : HomeNavigationEvent
    data object OpenLibrary : HomeNavigationEvent
    data object OpenProviders : HomeNavigationEvent
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val engine: DownloadEngine,
    private val repository: DownloadRepository,
    private val providerRegistry: ProviderRegistry,
    private val storageManager: StorageManager,
    private val settingsStore: SettingsStore,
    private val conditionChecker: DeviceConditionChecker,
    dispatchers: DispatcherProvider,
) : ViewModel() {

    private data class DashboardContent(
        val state: HomeUiState,
        val downloadsByFilter: Map<DashboardFilter, List<DownloadItem>>,
    )

    private data class DraftState(
        val urlInput: String = "",
        val customHeaderKey: String = "",
        val customHeaderValue: String = "",
        val isResolving: Boolean = false,
        val selectedFilter: DashboardFilter = DashboardFilter.ALL,
        val passwordPrompt: PasswordPromptState? = null,
        val statusMessage: String? = null,
        val errorMessage: String? = null,
    )

    private val draft = MutableStateFlow(DraftState())
    private val _events = MutableSharedFlow<HomeNavigationEvent>()
    val events = _events.asSharedFlow()

    private val dashboardState: StateFlow<DashboardContent> = combine(
        repository.observeAllItems(),
        settingsStore.settings,
        repository.observeTotalDownloadedBytes(),
        conditionChecker.networkState,
    ) { items, settings, usedStorageBytes, _ ->
        val activeItems = items.filter { it.state.isActive }
        val queuedItems = items.filter { it.state == DownloadState.PENDING || it.state == DownloadState.READY }
        val pausedItems = items.filter { it.state == DownloadState.PAUSED }
        val failedItems = items.filter { it.state == DownloadState.FAILED || it.state == DownloadState.AMBIGUOUS }
        val completedItems = items.filter { it.state == DownloadState.COMPLETED }
        val speed = activeItems.sumOf { it.speedBytesPerSec }

        val orderedAll = activeItems +
            queuedItems.sortedBy { it.queueOrder } +
            pausedItems.sortedByDescending { it.updatedAtMillis } +
            failedItems.sortedByDescending { it.updatedAtMillis } +
            completedItems.sortedByDescending { it.completedAtMillis ?: it.updatedAtMillis } +
            items.filter { it.state == DownloadState.CANCELLED }.sortedByDescending { it.updatedAtMillis }

        DashboardContent(
            state = HomeUiState(
                activeCount = activeItems.size,
                queuedCount = queuedItems.size,
                pausedCount = pausedItems.size,
                failedCount = failedItems.size,
                completedCount = completedItems.size,
                totalSpeedBytesPerSec = speed,
                usedStorageBytes = usedStorageBytes,
                availableStorageBytes = storageManager.availableDestinationBytes(settings.destinationTreeUri),
                destinationLabel = settings.destinationLabel,
                conditionPauseBanner = conditionChecker.evaluatePauseReason(settings),
                selectedFilter = DashboardFilter.ALL,
                dashboardDownloads = orderedAll,
            ),
            downloadsByFilter = mapOf(
                DashboardFilter.ALL to orderedAll,
                DashboardFilter.ACTIVE to (activeItems + queuedItems.sortedBy { it.queueOrder }),
                DashboardFilter.PAUSED to pausedItems.sortedByDescending { it.updatedAtMillis },
                DashboardFilter.FAILED to failedItems.sortedByDescending { it.updatedAtMillis },
                DashboardFilter.COMPLETED to completedItems.sortedByDescending { it.completedAtMillis ?: it.updatedAtMillis },
            ),
        )
    }.flowOn(dispatchers.io).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DashboardContent(
            state = HomeUiState(),
            downloadsByFilter = DashboardFilter.entries.associateWith { emptyList() },
        ),
    )

    val uiState: StateFlow<HomeUiState> = combine(draft, dashboardState) { d, dashboard ->
        val detected = if (UrlValidator.isValidHttpUrl(d.urlInput)) {
            providerRegistry.providerForUrl(d.urlInput.trim())?.descriptor
        } else {
            null
        }
        dashboard.state.copy(
            urlInput = d.urlInput,
            detectedProvider = detected,
            customHeaderKey = d.customHeaderKey,
            customHeaderValue = d.customHeaderValue,
            isResolving = d.isResolving,
            selectedFilter = d.selectedFilter,
            dashboardDownloads = dashboard.downloadsByFilter[d.selectedFilter].orEmpty(),
            passwordPrompt = d.passwordPrompt,
            statusMessage = d.statusMessage,
            errorMessage = d.errorMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HomeUiState(),
    )

    fun onUrlChanged(url: String) {
        draft.update { it.copy(urlInput = url, errorMessage = null, statusMessage = null) }
    }

    fun onCustomHeaderChanged(key: String, value: String) {
        draft.update { it.copy(customHeaderKey = key, customHeaderValue = value) }
    }

    fun setFilter(filter: DashboardFilter) {
        draft.update { it.copy(selectedFilter = filter) }
    }

    fun handleIncomingSharedUrl(sharedText: String) {
        val extracted = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
            .find(sharedText)
            ?.value
            ?: sharedText.trim()
        draft.update { it.copy(urlInput = extracted, errorMessage = null, statusMessage = null) }
        if (UrlValidator.isValidHttpUrl(extracted)) {
            submitUrl()
        }
    }

    fun submitUrl(passwordOverride: String? = null) {
        val current = draft.value
        val url = current.urlInput.trim()
        if (!UrlValidator.isValidHttpUrl(url)) {
            draft.update { it.copy(errorMessage = "Enter a valid http:// or https:// URL") }
            return
        }
        val headers = if (current.customHeaderKey.isNotBlank() && current.customHeaderValue.isNotBlank()) {
            mapOf(current.customHeaderKey.trim() to current.customHeaderValue.trim())
        } else {
            emptyMap()
        }

        viewModelScope.launch {
            draft.update {
                it.copy(
                    isResolving = true,
                    passwordPrompt = null,
                    statusMessage = null,
                    errorMessage = null,
                )
            }
            val outcome = engine.enqueueUrl(
                rawUrl = url,
                options = ResolveOptions(password = passwordOverride, customHeaders = headers),
            )
            draft.update { it.copy(isResolving = false) }
            when (outcome) {
                is EnqueueOutcome.Queued -> {
                    draft.update {
                        it.copy(
                            urlInput = "",
                            statusMessage = "Added ${outcome.itemIds.size} download(s) to queue" +
                                if (outcome.skippedDuplicates > 0) " (${outcome.skippedDuplicates} duplicate skipped)" else "",
                        )
                    }
                }
                is EnqueueOutcome.NeedsAlbumPreview -> {
                    _events.emit(HomeNavigationEvent.OpenAlbumPreview(outcome.previewId))
                }
                is EnqueueOutcome.NeedsPassword -> {
                    draft.update {
                        it.copy(
                            passwordPrompt = PasswordPromptState(
                                providerId = outcome.providerId,
                                url = outcome.url,
                                message = outcome.message,
                            ),
                        )
                    }
                }
                is EnqueueOutcome.NeedsAuth -> {
                    draft.update {
                        it.copy(errorMessage = outcome.message)
                    }
                }
                is EnqueueOutcome.DuplicateSkipped -> {
                    draft.update { it.copy(statusMessage = outcome.message) }
                }
                is EnqueueOutcome.Error -> {
                    draft.update { it.copy(errorMessage = outcome.error.message) }
                }
            }
        }
    }

    fun pauseItem(itemId: String) = viewModelScope.launch { engine.pauseItem(itemId) }
    fun resumeItem(itemId: String) = viewModelScope.launch { engine.resumeItem(itemId) }
    fun retryItem(itemId: String) = viewModelScope.launch { engine.retryItem(itemId) }
    fun cancelItem(itemId: String) = viewModelScope.launch { engine.cancelItem(itemId) }
    fun pauseAll() = viewModelScope.launch { engine.pauseAllActive() }
    fun resumeAll() = viewModelScope.launch { engine.resumeAllPaused() }
    fun retryAllFailed() = viewModelScope.launch { engine.retryAllFailed() }

    fun removeItem(item: DownloadItem, deleteLocalFile: Boolean = false) {
        viewModelScope.launch {
            if (deleteLocalFile && !item.destinationUri.isNullOrBlank()) {
                storageManager.deleteCommittedDestination(item.destinationUri!!)
            }
            if (item.state.canCancel) {
                engine.cancelItem(item.id)
            }
            repository.deleteItem(item.id)
            draft.update { it.copy(statusMessage = "Removed ${item.fileName}") }
        }
    }

    fun openFile(context: Context, item: DownloadItem) {
        val destUri = item.destinationUri
        if (destUri.isNullOrBlank()) {
            draft.update { it.copy(errorMessage = "File has not been saved yet") }
            return
        }
        val mime = effectiveMimeFor(item)
        val uri = storageManager.openUriForViewingOrSharing(destUri, mime)
        if (uri == null) {
            draft.update { it.copy(errorMessage = "File no longer accessible on storage") }
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Open ${item.fileName}"))
        }.onFailure {
            draft.update { it.copy(errorMessage = "No installed app can open ${item.fileName}") }
        }
    }

    fun shareFile(context: Context, item: DownloadItem) {
        val destUri = item.destinationUri ?: return
        val mime = effectiveMimeFor(item)
        val uri = storageManager.openUriForViewingOrSharing(destUri, mime) ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Share ${item.fileName}"))
        }
    }

    private fun effectiveMimeFor(item: DownloadItem): String {
        val ext = FilenameSanitizer.extensionOf(item.fileName)
        if (FilenameSanitizer.isRecognizedExtension(ext)) {
            if (item.mimeType.isNullOrBlank() ||
                FilenameSanitizer.isGenericBinaryMime(item.mimeType) ||
                FilenameSanitizer.isHtmlMime(item.mimeType)
            ) {
                return FilenameSanitizer.mimeTypeForExtension(ext)
            }
        }
        return item.mimeType ?: "*/*"
    }

    fun dismissPasswordPrompt() {
        draft.update { it.copy(passwordPrompt = null) }
    }

    fun clearMessages() {
        draft.update { it.copy(statusMessage = null, errorMessage = null) }
    }
}
