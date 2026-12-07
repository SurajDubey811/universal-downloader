package com.suraj.universaldownloader.feature.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.database.LibraryRecord
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.storage.StorageManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LibraryGrouping(val label: String) {
    FLAT("All Files"),
    BY_PROVIDER("By Provider"),
    BY_ALBUM("By Album / Folder"),
}

enum class LibrarySort(val label: String) {
    DATE_DESC("Newest"),
    NAME_ASC("Name"),
    SIZE_DESC("Size"),
}

data class LibraryUiState(
    val searchQuery: String = "",
    val grouping: LibraryGrouping = LibraryGrouping.FLAT,
    val sort: LibrarySort = LibrarySort.DATE_DESC,
    val mediaTypeFilter: MediaType? = null,
    val groupedRecords: Map<String, List<LibraryRecord>> = emptyMap(),
    val selectionMode: Boolean = false,
    val selectedIds: Set<Long> = emptySet(),
    val pendingDeleteRecords: List<LibraryRecord>? = null,
    val locationRevealRecord: LibraryRecord? = null,
    val statusMessage: String? = null,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val repository: DownloadRepository,
    private val storageManager: StorageManager,
        private val dispatchers: DispatcherProvider,
) : ViewModel() {

    private data class FilterState(
        val query: String = "",
        val grouping: LibraryGrouping = LibraryGrouping.FLAT,
        val sort: LibrarySort = LibrarySort.DATE_DESC,
        val typeFilter: MediaType? = null,
        val selectionMode: Boolean = false,
        val selectedIds: Set<Long> = emptySet(),
        val pendingDeleteRecords: List<LibraryRecord>? = null,
        val locationRevealRecord: LibraryRecord? = null,
        val statusMessage: String? = null,
    )

    private val filterState = MutableStateFlow(FilterState())

    val uiState: StateFlow<LibraryUiState> = combine(
        repository.observeLibraryRecords(),
        filterState,
    ) { records, f ->
        val filtered = records.filter { r ->
            val q = f.query.trim()
            val matchesQ = q.isEmpty() ||
                r.fileName.contains(q, true) ||
                (r.albumTitle?.contains(q, true) == true) ||
                r.providerId.displayName.contains(q, true)
            val matchesType = f.typeFilter == null || r.mediaType == f.typeFilter
            matchesQ && matchesType
        }

        val sorted = when (f.sort) {
            LibrarySort.DATE_DESC -> filtered.sortedByDescending { it.downloadedAtMillis }
            LibrarySort.NAME_ASC -> filtered.sortedBy { it.fileName.lowercase() }
            LibrarySort.SIZE_DESC -> filtered.sortedByDescending { it.sizeBytes ?: 0L }
        }

        val grouped = when (f.grouping) {
            LibraryGrouping.FLAT -> if (sorted.isEmpty()) emptyMap() else mapOf("All Downloads" to sorted)
            LibraryGrouping.BY_PROVIDER -> sorted.groupBy { it.providerId.displayName }
            LibraryGrouping.BY_ALBUM -> sorted.groupBy {
                it.albumTitle?.takeIf { t -> t.isNotBlank() }
                    ?: it.relativeFolderPath.takeIf { p -> p.isNotBlank() }
                    ?: "${it.providerId.displayName} Single Files"
            }
        }

        LibraryUiState(
            searchQuery = f.query,
            grouping = f.grouping,
            sort = f.sort,
            mediaTypeFilter = f.typeFilter,
            groupedRecords = grouped,
            selectionMode = f.selectionMode,
            selectedIds = f.selectedIds,
            pendingDeleteRecords = f.pendingDeleteRecords,
            locationRevealRecord = f.locationRevealRecord,
            statusMessage = f.statusMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(),
    )

    fun onSearchChanged(q: String) = filterState.update { it.copy(query = q) }
    fun setGrouping(g: LibraryGrouping) = filterState.update { it.copy(grouping = g) }
    fun setSort(s: LibrarySort) = filterState.update { it.copy(sort = s) }
    fun setTypeFilter(t: MediaType?) = filterState.update { it.copy(typeFilter = t) }
    fun enterSelectionMode() = filterState.update { it.copy(selectionMode = true) }
    fun exitSelectionMode() = filterState.update { it.copy(selectionMode = false, selectedIds = emptySet()) }
    fun toggleSelection(recordId: Long) = filterState.update { state ->
        val selected = state.selectedIds.toMutableSet()
        if (!selected.add(recordId)) selected.remove(recordId)
        state.copy(selectionMode = true, selectedIds = selected)
    }
    fun selectVisible(recordIds: List<Long>) = filterState.update {
        it.copy(selectionMode = true, selectedIds = recordIds.toSet())
    }
    fun requestDelete(record: LibraryRecord) = filterState.update { it.copy(pendingDeleteRecords = listOf(record)) }
    fun requestDeleteSelected(records: List<LibraryRecord>) = filterState.update { state ->
        val selected = records.filter { record -> record.id in state.selectedIds }
        if (selected.isEmpty()) state else state.copy(pendingDeleteRecords = selected)
    }
    fun dismissDelete() = filterState.update { it.copy(pendingDeleteRecords = null) }
    fun requestRevealLocation(record: LibraryRecord) = filterState.update { it.copy(locationRevealRecord = record) }
    fun dismissRevealLocation() = filterState.update { it.copy(locationRevealRecord = null) }

    fun confirmDelete() {
        val targets = filterState.value.pendingDeleteRecords ?: return
        filterState.update { it.copy(pendingDeleteRecords = null, selectionMode = false, selectedIds = emptySet()) }
        viewModelScope.launch {
            val deletedCount = withContext(dispatchers.io) {
                val deleted = targets.count { target ->
                    runCatching { storageManager.deleteCommittedDestination(target.destinationUri) }.getOrDefault(false)
                }
                repository.deleteLibraryRecords(targets.map { it.id })
                deleted
            }
            filterState.update {
                it.copy(
                    statusMessage = when {
                        deletedCount == targets.size && targets.size == 1 -> "Deleted ${targets.first().fileName}"
                        deletedCount == targets.size -> "Deleted $deletedCount files"
                        else -> "Removed ${targets.size} files from the library; deleted $deletedCount from storage"
                    },
                )
            }
        }
    }

    fun openFile(context: Context, record: LibraryRecord) {
        val effectiveMime = resolveEffectiveMime(record.fileName, record.mimeType)
        val uri = storageManager.openUriForViewingOrSharing(record.destinationUri, effectiveMime)
        if (uri == null) {
            filterState.update { it.copy(statusMessage = "File no longer accessible on disk") }
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, effectiveMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Open ${record.fileName}"))
        }.onFailure {
            filterState.update { s -> s.copy(statusMessage = "No installed app found to open ${record.fileName}") }
        }
    }

    fun shareFile(context: Context, record: LibraryRecord) {
        val effectiveMime = resolveEffectiveMime(record.fileName, record.mimeType)
        val uri = storageManager.openUriForViewingOrSharing(record.destinationUri, effectiveMime)
        if (uri == null) {
            filterState.update { it.copy(statusMessage = "File no longer accessible on disk") }
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = effectiveMime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Share ${record.fileName}"))
        }.onFailure {
            filterState.update { s -> s.copy(statusMessage = "Unable to launch share sheet") }
        }
    }

    private fun resolveEffectiveMime(fileName: String, storedMime: String?): String {
        val ext = FilenameSanitizer.extensionOf(fileName)
        if (FilenameSanitizer.isRecognizedExtension(ext)) {
            if (storedMime.isNullOrBlank() ||
                FilenameSanitizer.isGenericBinaryMime(storedMime) ||
                FilenameSanitizer.isHtmlMime(storedMime)
            ) {
                return FilenameSanitizer.mimeTypeForExtension(ext)
            }
        }
        return storedMime ?: "*/*"
    }

    fun tryOpenLocationInFilesApp(context: Context, record: LibraryRecord): Boolean {
        val uri = Uri.parse(record.destinationUri)
        if (uri.scheme == "content") {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                return true
            }
        }
        requestRevealLocation(record)
        return false
    }
}
