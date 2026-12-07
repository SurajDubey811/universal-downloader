package com.suraj.universaldownloader.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.common.DispatcherProvider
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

data class HomeUiState(
    val urlInput: String = "",
    val detectedProvider: ProviderDescriptor? = null,
    val customHeaderKey: String = "",
    val customHeaderValue: String = "",
    val isResolving: Boolean = false,
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val totalSpeedBytesPerSec: Long = 0L,
    val usedStorageBytes: Long = 0L,
    val availableStorageBytes: Long = 0L,
    val destinationLabel: String = "",
    val conditionPauseBanner: String? = null,
    val recentDownloads: List<DownloadItem> = emptyList(),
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

    private data class DraftState(
        val urlInput: String = "",
        val customHeaderKey: String = "",
        val customHeaderValue: String = "",
        val isResolving: Boolean = false,
        val passwordPrompt: PasswordPromptState? = null,
        val statusMessage: String? = null,
        val errorMessage: String? = null,
    )

    private val draft = MutableStateFlow(DraftState())
    private val _events = MutableSharedFlow<HomeNavigationEvent>()
    val events = _events.asSharedFlow()

    val uiState: StateFlow<HomeUiState> = combine(
        draft,
        repository.observeAllItems(),
        settingsStore.settings,
        conditionChecker.networkState,
    ) { d, items, settings, _ ->
        val active = items.filter { it.state.isActive }
        val queued = items.count { it.state == DownloadState.PENDING || it.state == DownloadState.READY }
        val speed = active.sumOf { it.speedBytesPerSec }
        val detected = if (UrlValidator.isValidHttpUrl(d.urlInput)) {
            providerRegistry.providerForUrl(d.urlInput.trim())?.descriptor
        } else {
            null
        }
        HomeUiState(
            urlInput = d.urlInput,
            detectedProvider = detected,
            customHeaderKey = d.customHeaderKey,
            customHeaderValue = d.customHeaderValue,
            isResolving = d.isResolving,
            activeCount = active.size,
            queuedCount = queued,
            totalSpeedBytesPerSec = speed,
            usedStorageBytes = storageManager.totalUsedBytes(),
            availableStorageBytes = storageManager.availableDestinationBytes(settings.destinationTreeUri),
            destinationLabel = settings.destinationLabel,
            conditionPauseBanner = conditionChecker.evaluatePauseReason(settings),
            recentDownloads = items.sortedByDescending { it.updatedAtMillis }.take(8),
            passwordPrompt = d.passwordPrompt,
            statusMessage = d.statusMessage,
            errorMessage = d.errorMessage,
        )
    }.flowOn(dispatchers.io).stateIn(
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

    fun dismissPasswordPrompt() {
        draft.update { it.copy(passwordPrompt = null) }
    }

    fun clearMessages() {
        draft.update { it.copy(statusMessage = null, errorMessage = null) }
    }
}
