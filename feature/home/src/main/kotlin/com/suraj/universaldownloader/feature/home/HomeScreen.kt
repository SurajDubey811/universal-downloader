package com.suraj.universaldownloader.feature.home

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Queue
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.ui.CompatibilityBadge
import com.suraj.universaldownloader.core.ui.EmptyStateCard
import com.suraj.universaldownloader.core.ui.InfoMetricPill
import com.suraj.universaldownloader.core.ui.StateChip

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
    var showHeaders by remember { mutableStateOf(false) }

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
            Text(
                text = "Recent Downloads",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (state.recentDownloads.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Outlined.Download,
                    title = "No downloads yet",
                    subtitle = "Paste a direct link or supported host album URL above, or share a link from any browser.",
                )
            }
        } else {
            items(state.recentDownloads, key = { it.id }) { item ->
                Card(
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.fileName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            StateChip(item.state)
                        }
                        Text(
                            text = "${item.providerId.displayName} • ${Formatters.formatBytes(item.downloadedBytes)} / ${Formatters.formatBytes(item.expectedSizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (item.state == DownloadState.DOWNLOADING && (item.expectedSizeBytes ?: 0L) > 0L) {
                            val pct = (item.downloadedBytes.toFloat() / item.expectedSizeBytes!!.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}
