package com.suraj.universaldownloader.feature.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class QueueUiState(
    val active: List<DownloadItem> = emptyList(),
    val queued: List<DownloadItem> = emptyList(),
    val paused: List<DownloadItem> = emptyList(),
    val failedOrInterrupted: List<DownloadItem> = emptyList(),
)

@HiltViewModel
class QueueViewModel @Inject constructor(
    private val repository: DownloadRepository,
    private val engine: DownloadEngine,
) : ViewModel() {

    val uiState: StateFlow<QueueUiState> = repository.observeQueueItems()
        .map { items ->
            QueueUiState(
                active = items.filter { it.state.isActive },
                queued = items.filter { it.state == DownloadState.PENDING || it.state == DownloadState.READY },
                paused = items.filter { it.state == DownloadState.PAUSED },
                failedOrInterrupted = items.filter {
                    it.state == DownloadState.FAILED || it.state == DownloadState.AMBIGUOUS
                },
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = QueueUiState(),
        )

    fun pause(itemId: String) = viewModelScope.launch { engine.pauseItem(itemId) }
    fun resume(itemId: String) = viewModelScope.launch { engine.resumeItem(itemId) }
    fun retry(itemId: String) = viewModelScope.launch { engine.retryItem(itemId) }
    fun cancel(itemId: String) = viewModelScope.launch { engine.cancelItem(itemId) }
    fun pauseAll() = viewModelScope.launch { engine.pauseAllActive() }
    fun resumeAll() = viewModelScope.launch { engine.resumeAllPaused() }
    fun retryAllFailed() = viewModelScope.launch { engine.retryAllFailed() }
    fun clearCompleted() = viewModelScope.launch { repository.clearCompletedQueueEntries() }

    fun moveUp(list: List<DownloadItem>, index: Int) {
        if (index <= 0 || index >= list.size) return
        viewModelScope.launch {
            engine.moveQueueItem(list[index].id, list[index - 1].id)
        }
    }

    fun moveDown(list: List<DownloadItem>, index: Int) {
        if (index < 0 || index >= list.lastIndex) return
        viewModelScope.launch {
            engine.moveQueueItem(list[index].id, list[index + 1].id)
        }
    }
}
