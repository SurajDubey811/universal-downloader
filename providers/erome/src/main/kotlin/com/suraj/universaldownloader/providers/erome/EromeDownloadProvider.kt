package com.suraj.universaldownloader.providers.erome

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.model.AccessResult
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderCompatibilityStatus
import com.suraj.universaldownloader.core.model.ProviderDescriptor
import com.suraj.universaldownloader.core.model.ProviderError
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ProviderResult
import com.suraj.universaldownloader.core.model.ResolveOptions
import com.suraj.universaldownloader.core.model.ResolvedMediaItem
import com.suraj.universaldownloader.core.network.HostRateLimiter
import com.suraj.universaldownloader.core.network.ScraperHttpClient
import com.suraj.universaldownloader.core.security.SettingsStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * Independent Kotlin/Jsoup Erome adapter supporting public albums (/a/<id>),
 * mixed videos (<video><source src=...>), video poster thumbnails, images, and GIFs
 * (div.img[data-src] and .media-group .img-front), with required Referer headers.
 */
@Singleton
class EromeDownloadProvider @Inject constructor(
    @ScraperHttpClient private val httpClient: OkHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val settingsStore: SettingsStore,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
) : DownloadProvider {

    override val id: ProviderId = ProviderId.EROME

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.EROME,
        displayName = "Erome",
        status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
        summary = "Extracts public Erome albums containing videos, images, and GIFs with Referer headers.",
        limitations = listOf(
            "Age/disclaimer gates or regional blocks are reported honestly without bypass.",
        ),
        supportsAlbums = true,
        supportsNestedFolders = false,
        supportsPasswords = false,
        supportsAccountAuth = false,
        supportsRangeResume = true,
    )

    override fun canHandle(url: String): Boolean {
        val uri = UrlValidator.parseHttpUri(url) ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "erome.com" || host.endsWith(".erome.com") || host == "erome.fan"
    }

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        if (!canHandle(url)) return@withContext AccessResult.InvalidUrl("Not an Erome URL")
        try {
            val normalized = normalizeAlbumHost(url)
            val req = Request.Builder().url(normalized).get().build()
            rateLimiter.withRateLimit("erome.com", 250L) {
                httpClient.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 404 -> AccessResult.Unavailable("Erome album not found (404)")
                        resp.code == 403 -> AccessResult.Restricted("Erome denied access (HTTP 403)")
                        resp.code in 200..299 -> AccessResult.Accessible
                        else -> AccessResult.Unavailable("Erome returned HTTP ${resp.code}")
                    }
                }
            }
        } catch (e: IOException) {
            AccessResult.Unavailable("Unable to connect to Erome: ${e.message}")
        }
    }

    override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult =
        withContext(dispatchers.io) {
            if (!canHandle(url)) {
                return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Not an Erome URL"))
            }
            val uri = UrlValidator.parseHttpUri(url)
                ?: return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Malformed Erome URL"))
            val parts = (uri.path ?: "").split('/').filter { it.isNotEmpty() }

            if (isDirectCdnMediaUrl(uri)) {
                val fileName = FilenameSanitizer.fileNameFromUrl(url)
                val ext = FilenameSanitizer.extensionOf(fileName)
                return@withContext ProviderResult.SingleFile(
                    ResolvedMediaItem(
                        providerId = ProviderId.EROME,
                        providerFileId = uri.path,
                        originalUrl = url,
                        sourcePageUrl = url,
                        downloadUrl = url,
                        filename = fileName,
                        mediaType = MediaType.fromExtensionOrMime(ext),
                        mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                        headers = mapOf("Referer" to "https://www.erome.com/"),
                    ),
                )
            }

            if (parts.size < 2 || parts[0] != "a") {
                return@withContext ProviderResult.Failure(
                    ProviderError.Unsupported("Supported Erome URLs are albums (/a/<id>) or direct media files"),
                )
            }

            val albumId = parts[1]
            val normalizedUrl = normalizeAlbumHost(url)
            val ua = settingsStore.current().customUserAgent

            try {
                val req = Request.Builder()
                    .url(normalizedUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .build()

                val fetchOutcome: Pair<String?, ProviderError?> = rateLimiter.withRateLimit("erome.com", 250L) {
                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        when {
                            resp.code == 404 -> null to ProviderError.NotFound("Erome album $albumId not found")
                            resp.code == 429 -> null to ProviderError.RateLimited(
                                resp.header("Retry-After")?.toLongOrNull(),
                                "Erome rate limited (429)",
                            )
                            resp.code == 403 || resp.code == 503 -> null to ProviderError.ChallengeRequired(
                                "Erome blocked request (HTTP ${resp.code})",
                            )
                            !resp.isSuccessful -> null to ProviderError.NetworkError("Erome returned HTTP ${resp.code}")
                            else -> body to null
                        }
                    }
                }
                fetchOutcome.second?.let { return@withContext ProviderResult.Failure(it) }
                val html = fetchOutcome.first ?: return@withContext ProviderResult.Failure(
                    ProviderError.NetworkError("Empty Erome response"),
                )

                val doc = Jsoup.parse(html, normalizedUrl)
                if (doc.selectFirst("div#disclaimer, form[action*=disclaimer]") != null &&
                    doc.select("video source[src], div.img[data-src], .media-group .img-front").isEmpty()
                ) {
                    return@withContext ProviderResult.Failure(
                        ProviderError.AccessDenied("Erome disclaimer or age verification page blocked access"),
                    )
                }

                val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                    ?.removeSuffix("- EroMe")
                    ?.trim()
                    ?: doc.selectFirst("h1")?.text()?.trim()
                    ?: "Erome $albumId"
                val albumTitle = FilenameSanitizer.sanitizeFolderSegment(rawTitle, fallback = albumId)

                val mediaItems = linkedMapOf<String, ResolvedMediaItem>()
                val mediaHeaders = mapOf(
                    "Referer" to normalizedUrl,
                    "Origin" to "https://www.erome.com",
                )

                // Videos + poster thumbnails
                for (videoEl in doc.select(".media-group .video video, video")) {
                    val poster = videoEl.attr("abs:poster").takeIf { it.isNotBlank() }
                    for (sourceEl in videoEl.select("source[src]")) {
                        val mediaUrl = sourceEl.attr("abs:src").trim()
                        if (mediaUrl.isBlank() || !UrlValidator.isValidHttpUrl(mediaUrl)) continue
                        if (mediaItems.containsKey(mediaUrl)) continue
                        val rawName = FilenameSanitizer.fileNameFromUrl(mediaUrl, fallback = "video.mp4")
                        val rawExt = FilenameSanitizer.extensionOf(rawName)
                        val ext = if (FilenameSanitizer.isRecognizedExtension(rawExt)) rawExt else "mp4"
                        val fileName = if (FilenameSanitizer.isRecognizedExtension(rawExt)) {
                            rawName
                        } else {
                            FilenameSanitizer.sanitizeFileName("$rawName.$ext")
                        }
                        mediaItems[mediaUrl] = ResolvedMediaItem(
                            providerId = ProviderId.EROME,
                            providerFileId = runCatching { URI(mediaUrl).path }.getOrNull(),
                            originalUrl = mediaUrl,
                            sourcePageUrl = normalizedUrl,
                            downloadUrl = mediaUrl,
                            filename = fileName,
                            mediaType = MediaType.fromExtensionOrMime(ext),
                            mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                            thumbnailUrl = poster,
                            headers = mediaHeaders,
                        )
                    }
                }

                // Images and GIFs: supports both div.img[data-src] and .media-group .img-front[data-src|src]
                val imageElements = doc.select("div.img[data-src], .media-group .img-front[data-src], .media-group .img-front[src]")
                for (imgEl in imageElements) {
                    val rawSrc = imgEl.attr("abs:data-src").ifBlank { imgEl.attr("abs:src") }.trim()
                    if (rawSrc.isBlank() || !UrlValidator.isValidHttpUrl(rawSrc)) continue
                    if (mediaItems.containsKey(rawSrc)) continue
                    val rawName = FilenameSanitizer.fileNameFromUrl(rawSrc, fallback = "image.jpg")
                    val rawExt = FilenameSanitizer.extensionOf(rawName)
                    val ext = if (FilenameSanitizer.isRecognizedExtension(rawExt)) rawExt else "jpg"
                    val fileName = if (FilenameSanitizer.isRecognizedExtension(rawExt)) {
                        rawName
                    } else {
                        FilenameSanitizer.sanitizeFileName("$rawName.$ext")
                    }
                    val type = MediaType.fromExtensionOrMime(ext)
                    mediaItems[rawSrc] = ResolvedMediaItem(
                        providerId = ProviderId.EROME,
                        providerFileId = runCatching { URI(rawSrc).path }.getOrNull(),
                        originalUrl = rawSrc,
                        sourcePageUrl = normalizedUrl,
                        downloadUrl = rawSrc,
                        filename = fileName,
                        mediaType = type,
                        mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                        thumbnailUrl = rawSrc,
                        headers = mediaHeaders,
                    )
                }

                if (mediaItems.isEmpty()) {
                    return@withContext ProviderResult.Failure(
                        ProviderError.NotFound("No videos, images, or GIFs found in Erome album $albumId"),
                    )
                }

                return@withContext ProviderResult.Collection(
                    AlbumPreview(
                        previewId = "erome_${albumId}_${UUID.randomUUID()}",
                        albumId = albumId,
                        providerId = ProviderId.EROME,
                        title = albumTitle,
                        sourceUrl = normalizedUrl,
                        entries = mediaItems.values.toList(),
                        hasMorePages = false,
                    ),
                )
            } catch (e: SocketTimeoutException) {
                ProviderResult.Failure(ProviderError.Timeout("Timed out connecting to Erome"))
            } catch (e: IOException) {
                logger.w("Erome", "Failed resolving $normalizedUrl", throwable = e)
                ProviderResult.Failure(ProviderError.NetworkError("Erome network error: ${e.message}"))
            }
        }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val referer = item.sourcePageUrl ?: "https://www.erome.com/"
            val dlUrl = item.resolvedDownloadUrl ?: item.originalUrl
            DownloadResult.Unchanged(
                downloadUrl = dlUrl,
                headers = mapOf("Referer" to referer),
            )
        }

    private fun normalizeAlbumHost(url: String): String {
        val uri = URI(url.trim())
        val host = uri.host?.lowercase() ?: return url.trim()
        val mapped = if (host == "erome.com") "www.erome.com" else host
        return URI(uri.scheme, uri.userInfo, mapped, uri.port, uri.rawPath, uri.rawQuery, uri.rawFragment).toString()
    }

    private fun isDirectCdnMediaUrl(uri: URI): Boolean {
        val host = uri.host?.lowercase() ?: return false
        if (!host.startsWith("s") && !host.startsWith("v")) return false
        val ext = FilenameSanitizer.extensionOf(uri.path ?: "")
        return ext in setOf("mp4", "webm", "jpg", "jpeg", "png", "gif", "webp")
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class EromeProviderModule {
    @Binds
    @IntoSet
    abstract fun bindEromeProvider(impl: EromeDownloadProvider): DownloadProvider
}
