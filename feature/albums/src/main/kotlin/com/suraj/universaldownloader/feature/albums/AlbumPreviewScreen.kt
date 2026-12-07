package com.suraj.universaldownloader.feature.albums

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.ItemResolutionStatus
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.ui.EmptyStateCard

@Composable
fun AlbumPreviewScreen(
    onEnqueuedNavigateToQueue: () -> Unit,
    viewModel: AlbumPreviewViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) viewModel.setDestinationUri(uri)
    }

    LaunchedEffect(state.enqueuedSuccessfully) {
        if (state.enqueuedSuccessfully) {
            viewModel.consumeEnqueuedNavigation()
            onEnqueuedNavigateToQueue()
        }
    }

    val preview = state.preview
    if (preview == null) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            EmptyStateCard(
                icon = Icons.Outlined.PhotoLibrary,
                title = "No album loaded",
                subtitle = "Paste an album or folder URL on Home to preview and select files.",
            )
        }
        return
    }

    val failedCount = preview.entries.count { it.item.resolutionStatus != ItemResolutionStatus.RESOLVED }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Spacer(Modifier.height(4.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = preview.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${preview.providerId.displayName} • ${preview.entries.size} files • ${state.selectedCount} selected (${Formatters.formatBytes(state.selectedEstimatedBytes)})",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (failedCount > 0) {
                            Text(
                                text = "$failedCount item(s) could not be resolved (partial failure isolated; remaining files can still be downloaded).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Save to: ${state.destinationDisplayLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { folderPicker.launch(null) }) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Change")
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = viewModel::selectAll) { Text("Select All") }
                    OutlinedButton(onClick = viewModel::deselectAll) { Text("Deselect All") }
                    FilterChip(
                        selected = state.selectedTypeFilter == null,
                        onClick = { viewModel.setTypeFilter(null) },
                        label = { Text("All") },
                    )
                    listOf(MediaType.VIDEO, MediaType.IMAGE, MediaType.GIF, MediaType.ARCHIVE).forEach { t ->
                        FilterChip(
                            selected = state.selectedTypeFilter == t,
                            onClick = { viewModel.setTypeFilter(if (state.selectedTypeFilter == t) null else t) },
                            label = { Text(t.name) },
                        )
                    }
                }
            }

            if (state.folderOptions.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = state.selectedFolderFilter == null,
                            onClick = { viewModel.setFolderFilter(null) },
                            label = { Text("All folders") },
                        )
                        state.folderOptions.forEach { folder ->
                            FilterChip(
                                selected = state.selectedFolderFilter == folder,
                                onClick = { viewModel.setFolderFilter(folder) },
                                label = { Text(folder) },
                            )
                        }
                    }
                }
            }

            items(state.filteredEntries, key = { it.rowId }) { entry ->
                val resolved = entry.item.resolutionStatus == ItemResolutionStatus.RESOLVED
                Card(
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = entry.selected && resolved,
                            enabled = resolved,
                            onCheckedChange = { viewModel.toggleEntry(entry) },
                        )
                        if (!entry.item.thumbnailUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = entry.item.thumbnailUrl,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.item.filename,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val folderTag = entry.item.relativeFolderPath.takeIf { it.isNotBlank() }?.let { "$it • " } ?: ""
                            Text(
                                text = "$folderTag${entry.item.mediaType.name} • ${Formatters.formatBytes(entry.item.expectedSizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!resolved) {
                                Text(
                                    text = "${entry.item.resolutionStatus.name}: ${entry.item.errorReason ?: "Unavailable"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }

            if (preview.hasMorePages) {
                item {
                    OutlinedButton(
                        onClick = viewModel::loadNextPage,
                        enabled = !state.isLoadingNextPage,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (state.isLoadingNextPage) "Loading next page…" else "Load More Files")
                    }
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }

        Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                state.message?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Button(
                    onClick = viewModel::downloadSelected,
                    enabled = state.selectedCount > 0 && !state.isEnqueueing,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Download Selected (${state.selectedCount})")
                }
            }
        }
    }
}
