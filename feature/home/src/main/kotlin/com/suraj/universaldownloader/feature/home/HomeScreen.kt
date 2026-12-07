package com.suraj.universaldownloader.feature.home

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.GifBox
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Queue
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.ui.CompatibilityBadge
import com.suraj.universaldownloader.core.ui.ConfirmActionDialog
import com.suraj.universaldownloader.core.ui.EmptyStateCard
import com.suraj.universaldownloader.core.ui.InfoMetricPill
import com.suraj.universaldownloader.core.ui.StateChip
import com.suraj.universaldownloader.core.ui.VerificationBadge

@Composable
fun HomeScreen(
    onOpenAlbumPreview: (String) -> Unit,
    onNavigateToQueue: () -> Unit,
    onNavigateToLibrary: () -> Unit,
    onNavigateToProviders: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var showHeaders by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<DownloadItem?>(null) }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is HomeNavigationEvent.OpenAlbumPreview -> onOpenAlbumPreview(event.previewId)
                HomeNavigationEvent.OpenQueue -> onNavigateToQueue()
                HomeNavigationEvent.OpenLibrary -> onNavigateToLibrary()
                HomeNavigationEvent.OpenProviders -> onNavigateToProviders()
            }
        }
    }

    pendingDelete?.let { target ->
        val isCompleted = target.state == DownloadState.COMPLETED
        ConfirmActionDialog(
            title = if (isCompleted) "Remove or Delete File?" else "Remove Download Entry?",
            message = if (isCompleted) {
                "Delete ${target.fileName} from storage and remove it from the dashboard?"
            } else {
                "Cancel any pending transfer and remove ${target.fileName} from the list?"
            },
            confirmLabel = "Remove",
            onConfirm = {
                viewModel.removeItem(target, deleteLocalFile = isCompleted)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }

    state.passwordPrompt?.let { prompt ->
        var passwordInput by remember(prompt) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = viewModel::dismissPasswordPrompt,
            title = { Text("${prompt.providerId.displayName} Password Required") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text("Folder password or decryption key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.submitUrl(passwordOverride = passwordInput) },
                    enabled = passwordInput.isNotBlank(),
                ) {
                    Text("Unlock")
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissPasswordPrompt) {
                    Text("Cancel")
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        state.conditionPauseBanner?.let { banner ->
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        item {
            ElevatedCard(
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Download URL or Album",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    OutlinedTextField(
                        value = state.urlInput,
                        onValueChange = viewModel::onUrlChanged,
                        placeholder = { Text("Paste direct link, Bunkr, Cyberdrop, MEGA, GoFile, or Erome URL") },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    clipboard.getText()?.text?.let(viewModel::onUrlChanged)
                                },
                            ) {
                                Icon(Icons.Outlined.ContentPaste, contentDescription = "Paste URL")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    state.detectedProvider?.let { desc ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Detected: ${desc.displayName}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            CompatibilityBadge(desc.status)
                        }
                    }

                    AnimatedVisibility(visible = showHeaders) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = state.customHeaderKey,
                                onValueChange = { viewModel.onCustomHeaderChanged(it, state.customHeaderValue) },
                                label = { Text("Header name") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = state.customHeaderValue,
                                onValueChange = { viewModel.onCustomHeaderChanged(state.customHeaderKey, it) },
                                label = { Text("Header value") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { viewModel.submitUrl() },
                            enabled = !state.isResolving && state.urlInput.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (state.isResolving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Resolving…")
                            } else {
                                Icon(Icons.Outlined.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Add to Queue")
                            }
                        }

                        OutlinedButton(onClick = { showHeaders = !showHeaders }) {
                            Icon(Icons.Outlined.Tune, contentDescription = "Headers")
                        }
                    }

                    state.statusMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    state.errorMessage?.let { err ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(onClick = onNavigateToProviders) {
                                Text("Check Provider Status & Credentials")
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InfoMetricPill(
                    label = "Active",
                    value = "${state.activeCount} (${state.queuedCount} queued)",
                    modifier = Modifier.weight(1f),
                )
                InfoMetricPill(
                    label = "Speed",
                    value = Formatters.formatSpeed(state.totalSpeedBytesPerSec),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.Storage, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Storage: ${Formatters.formatBytes(state.usedStorageBytes)} used • ${Formatters.formatBytes(state.availableStorageBytes)} free",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Text(
                        text = "Destination: ${state.destinationLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        FilledTonalButton(onClick = onNavigateToQueue, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Outlined.Queue, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Queue")
                        }
                        FilledTonalButton(onClick = onNavigateToLibrary, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Outlined.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Library")
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Downloads (${state.dashboardDownloads.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DashboardFilter.entries.forEach { filter ->
                        val count = when (filter) {
                            DashboardFilter.ALL -> state.activeCount + state.queuedCount + state.pausedCount + state.failedCount + state.completedCount
                            DashboardFilter.ACTIVE -> state.activeCount + state.queuedCount
                            DashboardFilter.PAUSED -> state.pausedCount
                            DashboardFilter.FAILED -> state.failedCount
                            DashboardFilter.COMPLETED -> state.completedCount
                        }
                        FilterChip(
                            selected = state.selectedFilter == filter,
                            onClick = { viewModel.setFilter(filter) },
                            label = { Text("${filter.label} ($count)") },
                        )
                    }
                }

                if (state.activeCount + state.queuedCount + state.pausedCount + state.failedCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.activeCount + state.queuedCount > 0) {
                            FilledTonalButton(onClick = viewModel::pauseAll) {
                                Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Pause All")
                            }
                        }
                        if (state.pausedCount > 0) {
                            FilledTonalButton(onClick = viewModel::resumeAll) {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Resume All")
                            }
                        }
                        if (state.failedCount > 0) {
                            OutlinedButton(onClick = viewModel::retryAllFailed) {
                                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Retry Failed")
                            }
                        }
                    }
                }
            }
        }

        if (state.dashboardDownloads.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Outlined.Download,
                    title = "No downloads yet",
                    subtitle = "Paste a direct link or supported host album URL above, or share a link from any browser.",
                )
            }
        } else {
            items(state.dashboardDownloads, key = { it.id }) { item ->
                DashboardDownloadCard(
                    item = item,
                    onPause = { viewModel.pauseItem(item.id) },
                    onResume = { viewModel.resumeItem(item.id) },
                    onRetry = { viewModel.retryItem(item.id) },
                    onCancel = { viewModel.cancelItem(item.id) },
                    onOpen = { viewModel.openFile(context, item) },
                    onShare = { viewModel.shareFile(context, item) },
                    onCopyUrl = { clipboard.setText(AnnotatedString(item.originalUrl)) },
                    onRemove = { pendingDelete = item },
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun DashboardDownloadCard(
    item: DownloadItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onCopyUrl: () -> Unit,
    onRemove: () -> Unit,
) {
    val icon = when (item.mediaType) {
        MediaType.VIDEO -> Icons.Outlined.Movie
        MediaType.IMAGE -> Icons.Outlined.Image
        MediaType.GIF -> Icons.Outlined.GifBox
        MediaType.AUDIO -> Icons.Outlined.AudioFile
        MediaType.ARCHIVE -> Icons.Outlined.FolderZip
        MediaType.DOCUMENT -> Icons.Outlined.Description
        MediaType.OTHER -> Icons.Outlined.InsertDriveFile
    }
    val expected = item.expectedSizeBytes
    val pctText = if (expected != null && expected > 0L) {
        val pct = ((item.downloadedBytes * 100L) / expected).toInt().coerceIn(0, 100)
        " • $pct%"
    } else {
        ""
    }
    val remaining = expected?.let { (it - item.downloadedBytes).coerceAtLeast(0L) }
    val etaText = if (item.state == DownloadState.DOWNLOADING) {
        " • ${Formatters.formatSpeed(item.speedBytesPerSec)} • ETA ${Formatters.formatEta(remaining, item.speedBytesPerSec)}"
    } else {
        ""
    }
    val rangeLabel = if (item.supportsRangeResume == false && item.state != DownloadState.COMPLETED) {
        " • No range resume"
    } else {
        ""
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${item.providerId.displayName}${item.albumTitle?.let { " • $it" } ?: ""}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StateChip(item.state)
            }

            Text(
                text = "${Formatters.formatBytes(item.downloadedBytes)} / ${Formatters.formatBytes(expected)}$pctText$etaText$rangeLabel",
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
            } else if ((item.state == DownloadState.PAUSED || item.state == DownloadState.AMBIGUOUS || item.state == DownloadState.READY) &&
                expected != null && expected > 0L && item.downloadedBytes > 0L
            ) {
                val progress = (item.downloadedBytes.toFloat() / expected.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { progress },
                    color = MaterialTheme.colorScheme.secondary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (item.state == DownloadState.COMPLETED) {
                VerificationBadge(item.verificationStatus)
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

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item.state.canPause) {
                        FilledTonalButton(onClick = onPause) {
                            Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Pause")
                        }
                    }
                    if (item.state.canResume || item.state == DownloadState.AMBIGUOUS) {
                        FilledTonalButton(onClick = onResume) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Resume")
                        }
                    }
                    if (item.state.canRetry) {
                        FilledTonalButton(onClick = onRetry) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Retry")
                        }
                    }
                    if (item.state == DownloadState.COMPLETED && item.destinationUri != null) {
                        FilledTonalButton(onClick = onOpen) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Open")
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.state == DownloadState.COMPLETED && item.destinationUri != null) {
                        IconButton(onClick = onShare) {
                            Icon(Icons.Outlined.Share, contentDescription = "Share file")
                        }
                    }
                    IconButton(onClick = onCopyUrl) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy URL")
                    }
                    if (item.state.canCancel) {
                        IconButton(onClick = onCancel) {
                            Icon(Icons.Outlined.Cancel, contentDescription = "Cancel download")
                        }
                    } else {
                        IconButton(onClick = onRemove) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Remove entry")
                        }
                    }
                }
            }
        }
    }
}
