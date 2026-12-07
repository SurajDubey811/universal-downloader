package com.suraj.universaldownloader.feature.provider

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.suraj.universaldownloader.core.database.RoomAppLogger
import com.suraj.universaldownloader.core.download.ProviderRegistry
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DiagnosticLogEntry
import com.suraj.universaldownloader.core.model.ProviderDescriptor
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.network.InMemoryDomainCookieJar
import com.suraj.universaldownloader.core.security.CredentialKeys
import com.suraj.universaldownloader.core.security.CredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import com.suraj.universaldownloader.core.ui.CompatibilityBadge
import com.suraj.universaldownloader.core.ui.ConfirmActionDialog
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ProvidersUiState(
    val descriptors: List<ProviderDescriptor> = emptyList(),
    val hasGoFileToken: Boolean = false,
    val hasDirectHeaders: Boolean = false,
    val gofileSalt: String = AppSettings.DEFAULT_GOFILE_SALT,
    val logs: List<DiagnosticLogEntry> = emptyList(),
    val message: String? = null,
)

@HiltViewModel
class ProviderViewModel @Inject constructor(
    private val providerRegistry: ProviderRegistry,
    private val credentialStore: CredentialStore,
    private val settingsStore: SettingsStore,
    private val cookieJar: InMemoryDomainCookieJar,
    private val logger: RoomAppLogger,
) : ViewModel() {

    private val messageFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<ProvidersUiState> = combine(
        credentialStore.credentialsRevision,
        settingsStore.settings,
        logger.observeLogs(),
        messageFlow,
    ) { _, settings, logs, msg ->
        ProvidersUiState(
            descriptors = providerRegistry.descriptors(),
            hasGoFileToken = credentialStore.getSecret(CredentialKeys.GOFILE_API_TOKEN) != null,
            hasDirectHeaders = credentialStore.getProviderCustomHeaders(ProviderId.DIRECT).isNotEmpty(),
            gofileSalt = settings.gofileWebsiteTokenSalt,
            logs = logs.take(40),
            message = msg,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ProvidersUiState(descriptors = providerRegistry.descriptors()),
    )

    fun saveGoFileToken(token: String) {
        credentialStore.putSecret(CredentialKeys.GOFILE_API_TOKEN, token)
        messageFlow.value = if (token.isBlank()) "Cleared GoFile API token" else "Saved GoFile API token in Keystore"
    }

    fun saveGoFileSalt(salt: String) {
        viewModelScope.launch {
            settingsStore.update {
                it.copy(gofileWebsiteTokenSalt = salt.ifBlank { AppSettings.DEFAULT_GOFILE_SALT })
            }
            messageFlow.value = "Updated GoFile X-Website-Token salt"
        }
    }

    fun saveDirectAuthHeader(headerName: String, headerValue: String) {
        if (headerName.isBlank() || headerValue.isBlank()) return
        val existing = credentialStore.getProviderCustomHeaders(ProviderId.DIRECT).toMutableMap()
        existing[headerName.trim()] = headerValue.trim()
        credentialStore.setProviderCustomHeaders(ProviderId.DIRECT, existing)
        messageFlow.value = "Saved encrypted default header for Direct URLs"
    }

    fun clearProviderSession(providerId: ProviderId) {
        credentialStore.clearProviderCredentials(providerId)
        cookieJar.clearAll()
        messageFlow.value = "Cleared credentials & session for ${providerId.displayName}"
    }

    fun clearAllCredentials() {
        credentialStore.clearAll()
        cookieJar.clearAll()
        messageFlow.value = "Cleared all stored credentials, tokens, and session cookies"
    }
}

@Composable
fun ProviderStatusScreen(
    viewModel: ProviderViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var gofileTokenInput by remember { mutableStateOf("") }
    var gofileSaltInput by remember(state.gofileSalt) { mutableStateOf(state.gofileSalt) }
    var directHeaderKey by remember { mutableStateOf("Authorization") }
    var directHeaderValue by remember { mutableStateOf("") }
    var confirmClearAll by remember { mutableStateOf(false) }

    if (confirmClearAll) {
        ConfirmActionDialog(
            title = "Clear All Credentials?",
            message = "Remove all encrypted API tokens, custom headers, and session cookies?",
            confirmLabel = "Clear All",
            onConfirm = {
                confirmClearAll = false
                viewModel.clearAllCredentials()
            },
            onDismiss = { confirmClearAll = false },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        state.message?.let { msg ->
            item {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        item {
            Text(
                text = "Provider Compatibility Matrix",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        items(state.descriptors, key = { it.id.id }) { desc ->
            Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(desc.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        CompatibilityBadge(desc.status)
                    }
                    Text(desc.summary, style = MaterialTheme.typography.bodySmall)
                    val caps = buildList {
                        if (desc.supportsAlbums) add("Albums")
                        if (desc.supportsNestedFolders) add("Nested Folders")
                        if (desc.supportsPasswords) add("Passwords")
                        if (desc.supportsRangeResume) add("Range Resume")
                    }.joinToString(" • ")
                    if (caps.isNotBlank()) {
                        Text(caps, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    desc.limitations.forEach { lim ->
                        Text("• $lim", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("GoFile Credentials & Token Salt", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (state.hasGoFileToken) "Personal API token stored (encrypted)" else "Using anonymous guest sessions",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = gofileTokenInput,
                        onValueChange = { gofileTokenInput = it },
                        label = { Text("Optional GoFile API Token") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                viewModel.saveGoFileToken(gofileTokenInput)
                                gofileTokenInput = ""
                            },
                            enabled = gofileTokenInput.isNotBlank(),
                        ) { Text("Save Token") }
                        if (state.hasGoFileToken) {
                            OutlinedButton(onClick = { viewModel.clearProviderSession(ProviderId.GOFILE) }) {
                                Text("Clear GoFile Session")
                            }
                        }
                    }

                    OutlinedTextField(
                        value = gofileSaltInput,
                        onValueChange = { gofileSaltInput = it },
                        label = { Text("GoFile Website-Token Salt") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.saveGoFileSalt(gofileSaltInput) }) {
                            Text("Save Salt")
                        }
                        TextButton(onClick = {
                            gofileSaltInput = AppSettings.DEFAULT_GOFILE_SALT
                            viewModel.saveGoFileSalt(AppSettings.DEFAULT_GOFILE_SALT)
                        }) { Text("Reset Default") }
                    }
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Direct URL Default Auth Header", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (state.hasDirectHeaders) "Custom encrypted headers active" else "No default auth headers stored",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = directHeaderKey,
                        onValueChange = { directHeaderKey = it },
                        label = { Text("Header Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = directHeaderValue,
                        onValueChange = { directHeaderValue = it },
                        label = { Text("Header Value (stored encrypted)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                viewModel.saveDirectAuthHeader(directHeaderKey, directHeaderValue)
                                directHeaderValue = ""
                            },
                            enabled = directHeaderKey.isNotBlank() && directHeaderValue.isNotBlank(),
                        ) { Text("Save Header") }
                        OutlinedButton(onClick = { confirmClearAll = true }) {
                            Text("Clear All Sessions")
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "Recent Redacted Diagnostic Logs",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        items(state.logs, key = { it.id }) { log ->
            Text(
                text = "[${log.level}/${log.tag}] ${log.message}",
                style = MaterialTheme.typography.bodySmall,
                color = if (log.level == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}
