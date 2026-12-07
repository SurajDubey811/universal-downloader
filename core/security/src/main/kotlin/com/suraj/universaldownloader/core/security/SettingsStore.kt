package com.suraj.universaldownloader.core.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DuplicatePolicy
import com.suraj.universaldownloader.core.model.OrganisationScheme
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "uad_settings")

@Singleton
class SettingsStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val destinationTreeUri = stringPreferencesKey("destination_tree_uri")
        val destinationLabel = stringPreferencesKey("destination_label")
        val wifiOnly = booleanPreferencesKey("wifi_only")
        val allowMobileData = booleanPreferencesKey("allow_mobile_data")
        val maxConcurrent = intPreferencesKey("max_concurrent_downloads")
        val maxRetries = intPreferencesKey("max_retries")
        val scheduleEnabled = booleanPreferencesKey("schedule_enabled")
        val scheduleStartHour = intPreferencesKey("schedule_start_hour")
        val scheduleEndHour = intPreferencesKey("schedule_end_hour")
        val pauseOnLowBattery = booleanPreferencesKey("pause_on_low_battery")
        val minFreeSpaceMb = longPreferencesKey("min_free_space_mb")
        val orgScheme = stringPreferencesKey("organisation_scheme")
        val duplicatePolicy = stringPreferencesKey("duplicate_policy")
        val notificationsEnabled = booleanPreferencesKey("notifications_enabled")
        val customUserAgent = stringPreferencesKey("custom_user_agent")
        val gofileSalt = stringPreferencesKey("gofile_website_token_salt")
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            destinationTreeUri = prefs[Keys.destinationTreeUri],
            destinationLabel = if (prefs[Keys.destinationTreeUri] == null) {
                "Downloads folder (select SAF folder in Settings)"
            } else {
                prefs[Keys.destinationLabel] ?: "Selected Folder"
            },
            wifiOnly = prefs[Keys.wifiOnly] ?: false,
            allowMobileData = prefs[Keys.allowMobileData] ?: true,
            maxConcurrentDownloads = (prefs[Keys.maxConcurrent] ?: 1).coerceIn(1, 4),
            maxRetries = (prefs[Keys.maxRetries] ?: 3).coerceIn(0, 10),
            scheduleEnabled = prefs[Keys.scheduleEnabled] ?: false,
            scheduleStartHour = (prefs[Keys.scheduleStartHour] ?: 0).coerceIn(0, 23),
            scheduleEndHour = (prefs[Keys.scheduleEndHour] ?: 6).coerceIn(0, 23),
            pauseOnLowBattery = prefs[Keys.pauseOnLowBattery] ?: true,
            minFreeSpaceMb = (prefs[Keys.minFreeSpaceMb] ?: 256L).coerceAtLeast(32L),
            organisationScheme = prefs[Keys.orgScheme]
                ?.let { raw -> runCatching { OrganisationScheme.valueOf(raw) }.getOrNull() }
                ?: OrganisationScheme.PROVIDER_AND_ALBUM,
            duplicatePolicy = prefs[Keys.duplicatePolicy]
                ?.let { raw -> runCatching { DuplicatePolicy.valueOf(raw) }.getOrNull() }
                ?: DuplicatePolicy.RENAME,
            notificationsEnabled = prefs[Keys.notificationsEnabled] ?: true,
            customUserAgent = prefs[Keys.customUserAgent]?.takeIf { it.isNotBlank() }
                ?: AppSettings.DEFAULT_BROWSER_USER_AGENT,
            gofileWebsiteTokenSalt = prefs[Keys.gofileSalt]?.takeIf { it.isNotBlank() }
                ?: AppSettings.DEFAULT_GOFILE_SALT,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        val current = settings.first()
        val updated = transform(current)
        context.settingsDataStore.edit { prefs ->
            val destUri = updated.destinationTreeUri
            if (destUri == null) {
                prefs.remove(Keys.destinationTreeUri)
            } else {
                prefs[Keys.destinationTreeUri] = destUri
            }
            prefs[Keys.destinationLabel] = updated.destinationLabel
            prefs[Keys.wifiOnly] = updated.wifiOnly
            prefs[Keys.allowMobileData] = updated.allowMobileData
            prefs[Keys.maxConcurrent] = updated.maxConcurrentDownloads.coerceIn(1, 4)
            prefs[Keys.maxRetries] = updated.maxRetries.coerceIn(0, 10)
            prefs[Keys.scheduleEnabled] = updated.scheduleEnabled
            prefs[Keys.scheduleStartHour] = updated.scheduleStartHour.coerceIn(0, 23)
            prefs[Keys.scheduleEndHour] = updated.scheduleEndHour.coerceIn(0, 23)
            prefs[Keys.pauseOnLowBattery] = updated.pauseOnLowBattery
            prefs[Keys.minFreeSpaceMb] = updated.minFreeSpaceMb.coerceAtLeast(32L)
            prefs[Keys.orgScheme] = updated.organisationScheme.name
            prefs[Keys.duplicatePolicy] = updated.duplicatePolicy.name
            prefs[Keys.notificationsEnabled] = updated.notificationsEnabled
            prefs[Keys.customUserAgent] = updated.customUserAgent
            prefs[Keys.gofileSalt] = updated.gofileWebsiteTokenSalt
        }
    }
}
