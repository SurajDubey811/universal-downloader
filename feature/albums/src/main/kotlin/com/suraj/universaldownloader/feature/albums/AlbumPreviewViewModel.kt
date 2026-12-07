package com.suraj.universaldownloader.feature.albums

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.database.AlbumPreviewStore
import com.suraj.universaldownloader.core.database.PersistedAlbumEntry
import com.suraj.universaldownloader.core.database.PersistedAlbumPreview
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.ItemResolutionStatus
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.StorageManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AlbumPreviewUiState(
    val preview: PersistedAlbumPreview? = null,
    val filteredEntries: List<PersistedAlbumEntry> = emptyList(),
    val folderOptions: List<String> = emptyList(),
    val selectedFolderFilter: String? = null,
    val selectedTypeFilter: MediaType? = null,
    val selectedCount: Int = 0,
    val selectedEstimatedBytes: Long = 0L,
    val destinationOverrideUri: String? = null,
    val destinationDisplayLabel: String = "Default destination",
    val isLoadingNextPage: Boolean = false,
    val isEnqueueing: Boolean = false,
    val message: String? = null,
    val enqueuedSuccessfully: Boolean = false,
)

@HiltViewModel
class AlbumPreviewViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val previewStore: AlbumPreviewStore,
    private val engine: DownloadEngine,
    private val storageManager: StorageManager,
    private val settingsStore: SettingsStore,
    private val dispatchers: DispatcherProvider,
) : ViewModel() {

    private val previewId: String = savedStateHandle["previewId"] ?: ""

    private data class FilterDraft(
        val folderFilter: String? = null,
        val typeFilter: MediaType? = null,
        val destinationOverrideUri: String? = null,
        val destinationOverrideLabel: String? = null,
        val isLoadingNextPage: Boolean = false,
        val isEnqueueing: Boolean = false,
        val message: String? = null,
        val enqueuedSuccessfully: Boolean = false,
    )

    private val filterDraft = MutableStateFlow(FilterDraft())

    val uiState: StateFlow<AlbumPreviewUiState> = combine(
        previewStore.observePreview(previewId),
        filterDraft,
        settingsStore.settings,
    ) { preview, draft, settings ->
        val allEntries = preview?.entries.orEmpty()
        val folders = allEntries.map { it.item.relativeFolderPath }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

        val filtered = allEntries.filter { entry ->
            val matchesFolder = draft.folderFilter == null || entry.item.relativeFolderPath == draft.folderFilter
            val matchesType = draft.typeFilter == null || entry.item.mediaType == draft.typeFilter
            matchesFolder && matchesType
        }

        val selectedResolved = allEntries.filter {
            it.selected && it.item.resolutionStatus == ItemResolutionStatus.RESOLVED
        }
        val selectedBytes = selectedResolved.mapNotNull { it.item.expectedSizeBytes }.sum()

        AlbumPreviewUiState(
            preview = preview,
            filteredEntries = filtered,
            folderOptions = folders,
            selectedFolderFilter = draft.folderFilter,
            selectedTypeFilter = draft.typeFilter,
            selectedCount = selectedResolved.size,
            selectedEstimatedBytes = selectedBytes,
            destinationOverrideUri = draft.destinationOverrideUri,
            destinationDisplayLabel = draft.destinationOverrideLabel ?: settings.destinationLabel,
            isLoadingNextPage = draft.isLoadingNextPage,
            isEnqueueing = draft.isEnqueueing,
            message = draft.message,
            enqueuedSuccessfully = draft.enqueuedSuccessfully,
        )
    }.flowOn(dispatchers.default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AlbumPreviewUiState(),
    )

    fun toggleEntry(entry: PersistedAlbumEntry) {
        if (entry.item.resolutionStatus != ItemResolutionStatus.RESOLVED) return
        viewModelScope.launch {
            previewStore.setSelected(entry.rowId, !entry.selected)
        }
    }

    fun selectAll() {
        viewModelScope.launch { previewStore.setAllSelected(previewId, true) }
    }

    fun deselectAll() {
        viewModelScope.launch { previewStore.setAllSelected(previewId, false) }
    }

    fun setFolderFilter(folder: String?) {
        filterDraft.update { it.copy(folderFilter = folder) }
    }

    fun setTypeFilter(type: MediaType?) {
        filterDraft.update { it.copy(typeFilter = type) }
    }

    fun setDestinationUri(uri: Uri) {
        val label = runCatching { storageManager.takePersistableTreePermission(uri) }
            .getOrDefault(uri.lastPathSegment ?: "Selected Folder")
        filterDraft.update {
            it.copy(
                destinationOverrideUri = uri.toString(),
                destinationOverrideLabel = label,
            )
        }
    }

    fun loadNextPage() {
        val current = uiState.value.preview ?: return
        if (!current.hasMorePages || current.nextCursor == null || filterDraft.value.isLoadingNextPage) return
        viewModelScope.launch {
            filterDraft.update { it.copy(isLoadingNextPage = true, message = null) }
            val model = AlbumPreview(
                previewId = current.previewId,
                albumId = current.albumId,
                providerId = current.providerId,
                title = current.title,
                sourceUrl = current.sourceUrl,
                entries = current.entries.map { it.item },
                hasMorePages = current.hasMorePages,
                nextCursor = current.nextCursor,
                totalEstimatedBytes = current.totalEstimatedBytes,
                isNestedTree = current.isNestedTree,
            )
            when (val res = engine.loadNextPreviewPage(model)) {
                is ProviderResult.Collection -> filterDraft.update { it.copy(isLoadingNextPage = false) }
                is ProviderResult.Failure -> filterDraft.update {
                    it.copy(isLoadingNextPage = false, message = res.error.message)
                }
                else -> filterDraft.update { it.copy(isLoadingNextPage = false) }
            }
        }
    }

    fun consumeEnqueuedNavigation() {
        filterDraft.update { it.copy(enqueuedSuccessfully = false) }
    }

    fun downloadSelected() {
        val preview = uiState.value.preview ?: return
        viewModelScope.launch {
            filterDraft.update { it.copy(isEnqueueing = true, message = null) }
            try {
                val selectedItems = previewStore.getSelectedItems(previewId)
                    .filter { it.resolutionStatus == ItemResolutionStatus.RESOLVED }
                if (selectedItems.isEmpty()) {
                    filterDraft.update { it.copy(isEnqueueing = false, message = "Select at least one available item") }
                    return@launch
                }
                val queued = engine.enqueueResolvedItems(
                    items = selectedItems,
                    albumId = preview.albumId,
                    albumTitle = preview.title,
                    destinationRootUri = filterDraft.value.destinationOverrideUri,
                )
                filterDraft.update {
                    it.copy(
                        isEnqueueing = false,
                        message = "Queued ${queued.itemIds.size} file(s)",
                        enqueuedSuccessfully = queued.itemIds.isNotEmpty() || queued.skippedDuplicates > 0,
                    )
                }
            } catch (t: Throwable) {
                filterDraft.update {
                    it.copy(
                        isEnqueueing = false,
                        message = t.message ?: "Unable to queue selected items",
                    )
                }
            }
        }
    }
}
