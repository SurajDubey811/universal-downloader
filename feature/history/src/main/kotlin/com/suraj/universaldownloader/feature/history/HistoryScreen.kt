package com.suraj.universaldownloader.feature.history

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.HistoryEvent
import com.suraj.universaldownloader.core.ui.ConfirmActionDialog
import com.suraj.universaldownloader.core.ui.EmptyStateCard
import com.suraj.universaldownloader.core.ui.StateChip
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val repository: DownloadRepository,
    private val engine: DownloadEngine,
) : ViewModel() {

    private val stateFilter = MutableStateFlow<DownloadState?>(null)

    val uiState: StateFlow<Pair<DownloadState?, List<HistoryEvent>>> = combine(
        stateFilter,
        repository.observeHistoryEvents(),
    ) { filter, events ->
        val filtered = if (filter == null) events else events.filter { it.finalState == filter }
        filter to filtered
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null to emptyList(),
    )

    fun setFilter(state: DownloadState?) {
        stateFilter.value = state
    }

    fun retry(event: HistoryEvent) {
        viewModelScope.launch {
            val existing = repository.getById(event.itemId)
            if (existing != null && existing.state.canRetry) {
                engine.retryItem(existing.id)
            } else {
                engine.enqueueUrl(event.originalUrl)
            }
        }
    }

    fun clearHistory() {
        viewModelScope.launch { repository.clearHistory() }
    }
}

@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val pair by viewModel.uiState.collectAsStateWithLifecycle()
    val selectedFilter = pair.first
    val events = pair.second
    var confirmClear by remember { mutableStateOf(false) }

    if (confirmClear) {
        ConfirmActionDialog(
            title = "Clear History?",
            message = "Remove all download history log entries? Existing downloaded files will not be deleted.",
            confirmLabel = "Clear",
            onConfirm = {
                confirmClear = false
                viewModel.clearHistory()
            },
            onDismiss = { confirmClear = false },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selectedFilter == null,
                        onClick = { viewModel.setFilter(null) },
                        label = { Text("All") },
                    )
                    listOf(
                        DownloadState.COMPLETED,
                        DownloadState.FAILED,
                        DownloadState.AMBIGUOUS,
                        DownloadState.CANCELLED,
                    ).forEach { st ->
                        FilterChip(
                            selected = selectedFilter == st,
                            onClick = { viewModel.setFilter(if (selectedFilter == st) null else st) },
                            label = { Text(st.name.lowercase().replaceFirstChar { it.uppercase() }) },
                        )
                    }
                }
                if (events.isNotEmpty()) {
                    TextButton(onClick = { confirmClear = true }) { Text("Clear") }
                }
            }
        }

        if (events.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Outlined.History,
                    title = "No history entries",
                    subtitle = "Completed, failed, interrupted, and cancelled transfers appear here.",
                )
            }
        } else {
            items(events, key = { it.id }) { event ->
                Card(
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = event.fileName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                StateChip(event.finalState)
                            }
                            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                                .format(Date(event.timestampMillis))
                            Text(
                                text = "${event.providerId.displayName} • ${Formatters.formatBytes(event.sizeBytes)} • $dateStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            event.reason?.let { reason ->
                                Text(
                                    text = reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (event.finalState == DownloadState.FAILED || event.finalState == DownloadState.AMBIGUOUS) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                        if (event.finalState != DownloadState.COMPLETED) {
                            IconButton(onClick = { viewModel.retry(event) }) {
                                Icon(Icons.Outlined.Refresh, contentDescription = "Retry")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}
