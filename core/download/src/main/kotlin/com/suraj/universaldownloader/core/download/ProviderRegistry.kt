package com.suraj.universaldownloader.core.download

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.ProviderDescriptor
import com.suraj.universaldownloader.core.model.ProviderId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Isolates all independent [DownloadProvider] implementations behind one registry.
 * A failure inside any single provider's `canHandle` predicate never prevents
 * other providers or the fallback Direct URL provider from functioning.
 */
@Singleton
class ProviderRegistry @Inject constructor(
    providers: Set<@JvmSuppressWildcards DownloadProvider>,
    private val logger: AppLogger,
) {
    private val orderedProviders: List<DownloadProvider> = providers.sortedBy { provider ->
        when (provider.id) {
            ProviderId.BUNKR -> 1
            ProviderId.CYBERDROP -> 2
            ProviderId.MEGA -> 3
            ProviderId.GOFILE -> 4
            ProviderId.EROME -> 5
            ProviderId.DIRECT -> 99
        }
    }

    fun providerForUrl(url: String): DownloadProvider? {
        for (provider in orderedProviders) {
            val matches = try {
                provider.canHandle(url)
            } catch (t: Throwable) {
                logger.w("ProviderRegistry", "Provider ${provider.id.displayName} threw in canHandle", throwable = t)
                false
            }
            if (matches) return provider
        }
        return null
    }

    fun providerById(id: ProviderId): DownloadProvider? =
        orderedProviders.firstOrNull { it.id == id }

    fun descriptors(): List<ProviderDescriptor> = orderedProviders.map { it.descriptor }
}
