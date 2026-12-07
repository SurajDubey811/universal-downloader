package com.suraj.universaldownloader.feature.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DuplicatePolicy
import com.suraj.universaldownloader.core.model.OrganisationScheme
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.storage.StorageManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val safPermissionValid: Boolean = true,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsStore: SettingsStore,
    private val storageManager: StorageManager,
    private val engine: DownloadEngine,
) : ViewModel() {

    val uiState: StateFlow<SettingsUiState> = settingsStore.settings
        .map { s ->
            val valid = s.destinationTreeUri == null || storageManager.hasPersistedTreePermission(s.destinationTreeUri!!)
            SettingsUiState(settings = s, safPermissionValid = valid)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = SettingsUiState(),
        )

    fun setDestinationTreeUri(uri: Uri) {
        viewModelScope.launch {
            val label = runCatching { storageManager.takePersistableTreePermission(uri) }
                .getOrDefault(uri.lastPathSegment ?: "Selected Folder")
            settingsStore.update {
                it.copy(destinationTreeUri = uri.toString(), destinationLabel = label)
            }
            engine.resumeAutoPausedItems()
        }
    }

    fun clearDestinationToAppDefault() {
        viewModelScope.launch {
            settingsStore.update {
                it.copy(
                    destinationTreeUri = null,
                    destinationLabel = "Downloads folder (select SAF folder in Settings)",
                )
            }
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settingsStore.update(transform)
            engine.resumeAutoPausedItems()
            engine.kickQueue()
        }
    }
}

@Composable
fun SettingsScreen(
    onOpenProvidersScreen: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val context = LocalContext.current

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) viewModel.setDestinationTreeUri(uri)
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        item {
            SettingsCard("Storage & Destination") {
                Text("Current destination: ${s.destinationLabel}", style = MaterialTheme.typography.bodyMedium)
                if (!state.safPermissionValid) {
                    Text(
                        text = "Folder permission was revoked or folder is unreachable. Please select a folder again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { folderPicker.launch(null) }, modifier = Modifier.weight(1f)) {
                        Text("Choose SAF Folder")
                    }
                    if (s.destinationTreeUri != null) {
                        OutlinedButton(onClick = viewModel::clearDestinationToAppDefault) {
                            Text("Reset")
                        }
                    }
                }
                Text("Folder Organisation", style = MaterialTheme.typography.labelLarge)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OrganisationScheme.entries.forEach { scheme ->
                        FilterChip(
                            selected = s.organisationScheme == scheme,
                            onClick = { viewModel.update { it.copy(organisationScheme = scheme) } },
                            label = { Text(scheme.label) },
                        )
                    }
                }
            }
        }

        item {
            SettingsCard("Network & Scheduling") {
                SwitchRow(
                    title = "Wi-Fi-only downloads",
                    subtitle = "Pause transfers automatically on metered cellular connections",
                    checked = s.wifiOnly,
                    onCheckedChange = { v -> viewModel.update { it.copy(wifiOnly = v, allowMobileData = !v) } },
                )
                SwitchRow(
                    title = "Allow mobile data",
                    subtitle = "Permit transfers over cellular data when Wi-Fi-only is disabled",
                    checked = s.allowMobileData,
                    onCheckedChange = { v -> viewModel.update { it.copy(allowMobileData = v, wifiOnly = !v) } },
                )
                SwitchRow(
                    title = "Pause when battery is low",
                    subtitle = "Pause below 15% (non-charging) or in Battery Saver mode",
                    checked = s.pauseOnLowBattery,
                    onCheckedChange = { v -> viewModel.update { it.copy(pauseOnLowBattery = v) } },
                )
                SwitchRow(
                    title = "Scheduled download window",
                    subtitle = "Active between ${s.scheduleStartHour}:00 and ${s.scheduleEndHour}:00",
                    checked = s.scheduleEnabled,
                    onCheckedChange = { v -> viewModel.update { it.copy(scheduleEnabled = v) } },
                )
                if (s.scheduleEnabled) {
                    Text("Start hour: ${s.scheduleStartHour}:00")
                    Slider(
                        value = s.scheduleStartHour.toFloat(),
                        onValueChange = { h -> viewModel.update { it.copy(scheduleStartHour = h.toInt()) } },
                        valueRange = 0f..23f,
                        steps = 22,
                    )
                    Text("End hour: ${s.scheduleEndHour}:00")
                    Slider(
                        value = s.scheduleEndHour.toFloat(),
                        onValueChange = { h -> viewModel.update { it.copy(scheduleEndHour = h.toInt()) } },
                        valueRange = 0f..23f,
                        steps = 22,
                    )
                }
            }
        }

        item {
            SettingsCard("Download Engine & File Conflicts") {
                Text("Max concurrent downloads: ${s.maxConcurrentDownloads} (${if (s.maxConcurrentDownloads == 1) "Sequential" else "Parallel"})")
                Slider(
                    value = s.maxConcurrentDownloads.toFloat(),
                    onValueChange = { v -> viewModel.update { it.copy(maxConcurrentDownloads = v.toInt().coerceIn(1, 4)) } },
                    valueRange = 1f..4f,
                    steps = 2,
                )
                Text("Automatic retries per item: ${s.maxRetries}")
                Slider(
                    value = s.maxRetries.toFloat(),
                    onValueChange = { v -> viewModel.update { it.copy(maxRetries = v.toInt().coerceIn(0, 10)) } },
                    valueRange = 0f..10f,
                    steps = 9,
                )
                Text("Minimum free space reserve: ${s.minFreeSpaceMb} MiB")
                Slider(
                    value = s.minFreeSpaceMb.toFloat().coerceIn(64f, 2048f),
                    onValueChange = { v -> viewModel.update { it.copy(minFreeSpaceMb = v.toLong()) } },
                    valueRange = 64f..2048f,
                )
                Text("When a file with the same name exists", style = MaterialTheme.typography.labelLarge)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DuplicatePolicy.entries.forEach { policy ->
                        FilterChip(
                            selected = s.duplicatePolicy == policy,
                            onClick = { viewModel.update { it.copy(duplicatePolicy = policy) } },
                            label = { Text(policy.label) },
                        )
                    }
                }
            }
        }

        item {
            SettingsCard("Notifications & Android Background Guidance") {
                SwitchRow(
                    title = "Progress & completion notifications",
                    subtitle = "Required on Android 13+ for foreground transfer notifications",
                    checked = s.notificationsEnabled,
                    onCheckedChange = { v -> viewModel.update { it.copy(notificationsEnabled = v) } },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    OutlinedButton(
                        onClick = { notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    ) {
                        Text("Grant Notification Permission")
                    }
                }
                Text(
                    text = "Android 14–16 limits dataSync foreground services after extended continuous hours. Universal Downloader saves partial bytes safely and schedules WorkManager recovery automatically. Exempting the app from strict battery restrictions improves long downloads.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            runCatching { context.startActivity(intent) }.onFailure {
                                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                runCatching { context.startActivity(fallback) }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Battery Settings")
                    }
                    Button(
                        onClick = onOpenProvidersScreen,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Providers & Auth")
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
