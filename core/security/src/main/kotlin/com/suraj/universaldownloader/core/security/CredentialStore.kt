package com.suraj.universaldownloader.core.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.model.ProviderId
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

interface CredentialStore {
    val credentialsRevision: Flow<Long>
    fun getSecret(key: String): String?
    fun putSecret(key: String, value: String)
    fun removeSecret(key: String)
    fun getProviderCustomHeaders(providerId: ProviderId): Map<String, String>
    fun setProviderCustomHeaders(providerId: ProviderId, headers: Map<String, String>)
    fun hasAnyCredentials(providerId: ProviderId): Boolean
    fun clearProviderCredentials(providerId: ProviderId)
    fun clearAll()
}

object CredentialKeys {
    const val GOFILE_API_TOKEN = "gofile_api_token"
    const val GOFILE_GUEST_TOKEN = "gofile_guest_token"
    const val BUNKR_COOKIE = "bunkr_cookie"
    const val CYBERDROP_COOKIE = "cyberdrop_cookie"
    const val MEGA_SESSION_TOKEN = "mega_session_token"
    const val DIRECT_HEADERS_PREFIX = "headers_"
}

@Singleton
class EncryptedCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger,
) : CredentialStore {

    private val json = Json { ignoreUnknownKeys = true }
    private val _revision = MutableStateFlow(0L)
    override val credentialsRevision: Flow<Long> = _revision.asStateFlow()

    private val fallbackPrefs: SharedPreferences by lazy {
        context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
    }

    private val prefs: SharedPreferences by lazy { createPrefsSafely() }

    private fun createPrefsSafely(): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (t: Throwable) {
            logger.w(
                "Security",
                "Android Keystore unavailable (${t.javaClass.simpleName}); using fallback private storage",
            )
            fallbackPrefs
        }
    }

    override fun getSecret(key: String): String? =
        runCatching { prefs.getString(key, null) }
            .getOrElse { fallbackPrefs.getString(key, null) }
            ?.takeIf { it.isNotBlank() }

    override fun putSecret(key: String, value: String) {
        if (value.isBlank()) {
            removeSecret(key)
            return
        }
        runCatching { prefs.edit().putString(key, value.trim()).apply() }
            .onFailure { fallbackPrefs.edit().putString(key, value.trim()).apply() }
        _revision.value++
    }

    override fun removeSecret(key: String) {
        runCatching { prefs.edit().remove(key).apply() }
        fallbackPrefs.edit().remove(key).apply()
        _revision.value++
    }

    override fun getProviderCustomHeaders(providerId: ProviderId): Map<String, String> {
        val raw = getSecret("${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}") ?: return emptyMap()
        return try {
            json.decodeFromString<Map<String, String>>(raw)
        } catch (_: Exception) {
            emptyMap()
        }
    }

    override fun setProviderCustomHeaders(providerId: ProviderId, headers: Map<String, String>) {
        val key = "${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}"
        val sanitized = headers.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .associate { it.key.trim() to it.value.trim() }
        if (sanitized.isEmpty()) {
            removeSecret(key)
        } else {
            putSecret(key, json.encodeToString(sanitized))
        }
    }

    override fun hasAnyCredentials(providerId: ProviderId): Boolean {
        val keys = keysForProvider(providerId) + "${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}"
        return keys.any { getSecret(it) != null }
    }

    override fun clearProviderCredentials(providerId: ProviderId) {
        val editor = prefs.edit()
        keysForProvider(providerId).forEach { editor.remove(it) }
        editor.remove("${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}")
        editor.apply()
        _revision.value++
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
        _revision.value++
    }

    private fun keysForProvider(providerId: ProviderId): List<String> = when (providerId) {
        ProviderId.GOFILE -> listOf(CredentialKeys.GOFILE_API_TOKEN, CredentialKeys.GOFILE_GUEST_TOKEN)
        ProviderId.BUNKR -> listOf(CredentialKeys.BUNKR_COOKIE)
        ProviderId.CYBERDROP -> listOf(CredentialKeys.CYBERDROP_COOKIE)
        ProviderId.MEGA -> listOf(CredentialKeys.MEGA_SESSION_TOKEN)
        else -> emptyList()
    }

    companion object {
        private const val PREFS_NAME = "uad_encrypted_credentials"
    }
}

class InMemoryCredentialStore : CredentialStore {
    private val map = ConcurrentHashMap<String, String>()
    private val _revision = MutableStateFlow(0L)
    override val credentialsRevision: Flow<Long> = _revision.asStateFlow()
    private val json = Json { ignoreUnknownKeys = true }

    override fun getSecret(key: String): String? = map[key]
    override fun putSecret(key: String, value: String) {
        if (value.isBlank()) map.remove(key) else map[key] = value.trim()
        _revision.value++
    }
    override fun removeSecret(key: String) {
        map.remove(key)
        _revision.value++
    }
    override fun getProviderCustomHeaders(providerId: ProviderId): Map<String, String> {
        val raw = map["${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}"] ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }
    override fun setProviderCustomHeaders(providerId: ProviderId, headers: Map<String, String>) {
        val key = "${CredentialKeys.DIRECT_HEADERS_PREFIX}${providerId.id}"
        if (headers.isEmpty()) map.remove(key) else map[key] = json.encodeToString(headers)
        _revision.value++
    }
    override fun hasAnyCredentials(providerId: ProviderId): Boolean =
        map.keys.any { it.contains(providerId.id, ignoreCase = true) }
    override fun clearProviderCredentials(providerId: ProviderId) {
        map.keys.filter { it.contains(providerId.id, ignoreCase = true) }.forEach { map.remove(it) }
        _revision.value++
    }
    override fun clearAll() {
        map.clear()
        _revision.value++
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class SecurityModule {
    @Binds
    abstract fun bindCredentialStore(impl: EncryptedCredentialStore): CredentialStore
}
