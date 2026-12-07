package com.suraj.universaldownloader.feature.queue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Queue
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.ui.EmptyStateCard
import com.suraj.universaldownloader.core.ui.StateChip

@Composable
fun QueueScreen(
    viewModel: QueueViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val allEmpty = state.active.isEmpty() && state.queued.isEmpty() &&
        state.paused.isEmpty() && state.failedOrInterrupted.isEmpty()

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
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = viewModel::pauseAll,
                    enabled = state.active.isNotEmpty() || state.queued.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Pause All")
                }
                FilledTonalButton(
                    onClick = viewModel::resumeAll,
                    enabled = state.paused.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Resume All")
                }
                OutlinedButton(
                    onClick = viewModel::retryAllFailed,
                    enabled = state.failedOrInterrupted.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Retry Failed")
                }
            }
        }

        if (allEmpty) {
            item {
                EmptyStateCard(
                    icon = Icons.Outlined.Queue,
                    title = "Download queue is empty",
                    subtitle = "Add a URL on Home or select files from an Album Preview.",
                )
            }
        }

        if (state.active.isNotEmpty()) {
            item { SectionHeader("Active (${state.active.size})") }
            itemsIndexed(state.active, key = { _, it -> it.id }) { _, item ->
                QueueItemCard(
                    item = item,
                    canMoveUp = false,
                    canMoveDown = false,
                    onPause = { viewModel.pause(item.id) },
                    onResume = { viewModel.resume(item.id) },
                    onRetry = { viewModel.retry(item.id) },
                    onCancel = { viewModel.cancel(item.id) },
                    onMoveUp = {},
                    onMoveDown = {},
                )
            }
        }

        if (state.queued.isNotEmpty()) {
            item { SectionHeader("Queued (${state.queued.size})") }
            itemsIndexed(state.queued, key = { _, it -> it.id }) { idx, item ->
                QueueItemCard(
                    item = item,
                    canMoveUp = idx > 0,
                    canMoveDown = idx < state.queued.lastIndex,
                    onPause = { viewModel.pause(item.id) },
                    onResume = { viewModel.resume(item.id) },
                    onRetry = { viewModel.retry(item.id) },
                    onCancel = { viewModel.cancel(item.id) },
                    onMoveUp = { viewModel.moveUp(state.queued, idx) },
                    onMoveDown = { viewModel.moveDown(state.queued, idx) },
                )
            }
        }

        if (state.paused.isNotEmpty()) {
            item { SectionHeader("Paused (${state.paused.size})") }
            itemsIndexed(state.paused, key = { _, it -> it.id }) { _, item ->
                QueueItemCard(
                    item = item,
                    canMoveUp = false,
                    canMoveDown = false,
                    onPause = { viewModel.pause(item.id) },
                    onResume = { viewModel.resume(item.id) },
                    onRetry = { viewModel.retry(item.id) },
                    onCancel = { viewModel.cancel(item.id) },
                    onMoveUp = {},
                    onMoveDown = {},
                )
            }
        }

        if (state.failedOrInterrupted.isNotEmpty()) {
            item { SectionHeader("Failed & Interrupted (${state.failedOrInterrupted.size})") }
            itemsIndexed(state.failedOrInterrupted, key = { _, it -> it.id }) { _, item ->
                QueueItemCard(
                    item = item,
                    canMoveUp = false,
                    canMoveDown = false,
                    onPause = { viewModel.pause(item.id) },
                    onResume = { viewModel.resume(item.id) },
                    onRetry = { viewModel.retry(item.id) },
                    onCancel = { viewModel.cancel(item.id) },
                    onMoveUp = {},
                    onMoveDown = {},
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun QueueItemCard(
    item: DownloadItem,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StateChip(item.state)
            }

            val expected = item.expectedSizeBytes
            val remaining = expected?.let { (it - item.downloadedBytes).coerceAtLeast(0L) }
            val eta = Formatters.formatEta(remaining, item.speedBytesPerSec)
            val resumeHint = if (item.supportsRangeResume == false) " • No Range resume" else ""

            Text(
                text = "${item.providerId.displayName} • ${Formatters.formatBytes(item.downloadedBytes)} / ${Formatters.formatBytes(expected)} • ${Formatters.formatSpeed(item.speedBytesPerSec)} • ETA $eta$resumeHint",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (item.state.isActive) {
                if (expected != null && expected > 0L) {
                    val progress = (item.downloadedBytes.toFloat() / expected.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            item.pauseReason?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            item.errorReason?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canMoveUp) {
                    IconButton(onClick = onMoveUp) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move up")
                    }
                }
                if (canMoveDown) {
                    IconButton(onClick = onMoveDown) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move down")
                    }
                }
                if (item.state.canPause) {
                    IconButton(onClick = onPause) {
                        Icon(Icons.Outlined.Pause, contentDescription = "Pause")
                    }
                }
                if (item.state.canResume) {
                    IconButton(onClick = onResume) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = "Resume")
                    }
                }
                if (item.state.canRetry) {
                    IconButton(onClick = onRetry) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Retry")
                    }
                }
                if (item.state.canCancel) {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Outlined.Cancel, contentDescription = "Cancel")
                    }
                }
            }
        }
    }
}
