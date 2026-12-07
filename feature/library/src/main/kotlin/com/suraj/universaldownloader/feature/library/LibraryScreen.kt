package com.suraj.universaldownloader.feature.library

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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.ui.ConfirmActionDialog
import com.suraj.universaldownloader.core.ui.EmptyStateCard
import com.suraj.universaldownloader.core.ui.VerificationBadge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    state.pendingDeleteRecords?.let { records ->
        ConfirmActionDialog(
            title = if (records.size == 1) "Delete File?" else "Delete ${records.size} Files?",
            message = if (records.size == 1) {
                "Delete ${records.first().fileName} from storage and remove it from your library?"
            } else {
                "Delete ${records.size} selected files from storage and remove them from your library?"
            },
            confirmLabel = "Delete",
            onConfirm = viewModel::confirmDelete,
            onDismiss = viewModel::dismissDelete,
        )
    }

    state.locationRevealRecord?.let { record ->
        AlertDialog(
            onDismissRequest = viewModel::dismissRevealLocation,
            title = { Text("Saved File Location") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(record.fileName, fontWeight = FontWeight.SemiBold)
                    Text("Provider: ${record.providerId.displayName}")
                    record.albumTitle?.let { Text("Album/Folder: $it") }
                    if (record.relativeFolderPath.isNotBlank()) {
                        Text("Subfolder: ${record.relativeFolderPath}")
                    }
                    Text("URI: ${record.destinationUri}", style = MaterialTheme.typography.bodySmall)
                    record.sha256?.let {
                        Text("SHA-256: $it", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissRevealLocation) { Text("Close") }
            },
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
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = viewModel::onSearchChanged,
                placeholder = { Text("Search filename, album, or provider") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LibraryGrouping.entries.forEach { g ->
                    FilterChip(
                        selected = state.grouping == g,
                        onClick = { viewModel.setGrouping(g) },
                        label = { Text(g.label) },
                    )
                }
                LibrarySort.entries.forEach { s ->
                    FilterChip(
                        selected = state.sort == s,
                        onClick = { viewModel.setSort(s) },
                        label = { Text("Sort: ${s.label}") },
                    )
                }
            }
        }

        item {
            val visibleRecords = state.groupedRecords.values.flatten()
            val selectedVisibleCount = visibleRecords.count { it.id in state.selectedIds }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.selectionMode) {
                    TextButton(onClick = { viewModel.selectVisible(visibleRecords.map { it.id }) }) {
                        Text("Select all")
                    }
                    if (selectedVisibleCount > 0) {
                        TextButton(onClick = { viewModel.selectVisible(emptyList()) }) { Text("Clear") }
                        TextButton(onClick = { viewModel.requestDeleteSelected(visibleRecords) }) {
                            Text("Delete ($selectedVisibleCount)")
                        }
                    }
                    TextButton(onClick = viewModel::exitSelectionMode) { Text("Done") }
                } else {
                    TextButton(onClick = viewModel::enterSelectionMode) { Text("Select") }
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
                FilterChip(
                    selected = state.mediaTypeFilter == null,
                    onClick = { viewModel.setTypeFilter(null) },
                    label = { Text("All Types") },
                )
                listOf(MediaType.VIDEO, MediaType.IMAGE, MediaType.GIF, MediaType.ARCHIVE, MediaType.DOCUMENT).forEach { t ->
                    FilterChip(
                        selected = state.mediaTypeFilter == t,
                        onClick = { viewModel.setTypeFilter(if (state.mediaTypeFilter == t) null else t) },
                        label = { Text(t.name) },
                    )
                }
            }
        }

        state.statusMessage?.let { msg ->
            item {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        if (state.groupedRecords.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Outlined.Folder,
                    title = "No completed downloads",
                    subtitle = "Completed and verified downloads appear here.",
                )
            }
        } else {
            state.groupedRecords.forEach { (groupTitle, items) ->
                item(key = "header_$groupTitle") {
                    Text(
                        text = "$groupTitle (${items.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                items(items, key = { it.id }) { record ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (state.selectionMode) {
                                    Checkbox(
                                        checked = record.id in state.selectedIds,
                                        onCheckedChange = { viewModel.toggleSelection(record.id) },
                                    )
                                }
                                Text(
                                    text = record.fileName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                                .format(Date(record.downloadedAtMillis))
                            Text(
                                text = "${record.providerId.displayName} • ${Formatters.formatBytes(record.sizeBytes)} • $dateStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                VerificationBadge(record.verificationStatus)
                                Row {
                                    IconButton(onClick = { viewModel.openFile(context, record) }) {
                                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "Open")
                                    }
                                    IconButton(onClick = { viewModel.shareFile(context, record) }) {
                                        Icon(Icons.Outlined.Share, contentDescription = "Share")
                                    }
                                    IconButton(onClick = { viewModel.tryOpenLocationInFilesApp(context, record) }) {
                                        Icon(Icons.Outlined.FolderOpen, contentDescription = "Reveal location")
                                    }
                                    IconButton(onClick = { viewModel.requestDelete(record) }) {
                                        Icon(Icons.Outlined.Delete, contentDescription = "Delete")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}
