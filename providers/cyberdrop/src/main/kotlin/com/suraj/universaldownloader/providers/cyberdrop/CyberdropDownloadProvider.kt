package com.suraj.universaldownloader.providers.cyberdrop

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.model.AccessResult
import com.suraj.universaldownloader.core.model.AlbumPartialFailure
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadProvider
import com.suraj.universaldownloader.core.model.DownloadResult
import com.suraj.universaldownloader.core.model.ItemResolutionStatus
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * Cyberdrop adapter supporting cyberdrop.cr (and legacy .me/.to URLs),
 * ?nojs album enumeration, and api.cyberdrop.cr/api/file/{info,auth}/{id}.
 * Interactive DDoS-Guard challenges are reported cleanly without bypassing protections.
 */
@Singleton
class CyberdropDownloadProvider internal constructor(
    private val httpClient: OkHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val settingsStore: SettingsStore,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val webBaseOverride: String? = null,
    private val apiBaseOverride: String? = null,
) : DownloadProvider {

    @Inject
    constructor(
        @ScraperHttpClient httpClient: OkHttpClient,
        rateLimiter: HostRateLimiter,
        settingsStore: SettingsStore,
        dispatchers: DispatcherProvider,
        logger: AppLogger,
    ) : this(httpClient, rateLimiter, settingsStore, dispatchers, logger, null, null)

    private val json = Json { ignoreUnknownKeys = true }

    override val id: ProviderId = ProviderId.CYBERDROP

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.CYBERDROP,
        displayName = "Cyberdrop",
        status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
        summary = "Resolves Cyberdrop albums (?nojs) and file metadata/auth endpoints on api.cyberdrop.cr.",
        limitations = listOf(
            "Protected by DDoS-Guard; interactive verification blocks are reported honestly.",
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
        return host == "cyberdrop.cr" ||
            host == "cyberdrop.me" ||
            host == "cyberdrop.to" ||
            host == "api.cyberdrop.cr" ||
            host.endsWith(".cyberdrop.cr") ||
            host == "k1-cd.cdn.gigachad-cdn.ru"
    }

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        if (!canHandle(url)) return@withContext AccessResult.InvalidUrl("Not a recognised Cyberdrop URL")
        try {
            val req = Request.Builder().url(normalizeWebUrl(url)).get().build()
            rateLimiter.withRateLimit("cyberdrop", 250L) {
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    when {
                        isChallenge(resp.code, body) -> AccessResult.Restricted("DDoS-Guard verification required")
                        resp.code == 404 -> AccessResult.Unavailable("Cyberdrop content not found (404)")
                        resp.code in 200..299 -> AccessResult.Accessible
                        else -> AccessResult.Unavailable("Cyberdrop returned HTTP ${resp.code}")
                    }
                }
            }
        } catch (e: IOException) {
            AccessResult.Unavailable("Cyberdrop unreachable: ${e.message}")
        }
    }

    override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult =
        withContext(dispatchers.io) {
            if (!canHandle(url)) {
                return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Not a Cyberdrop URL"))
            }
            val uri = UrlValidator.parseHttpUri(url)
                ?: return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Malformed URL"))
            val parts = (uri.path ?: "").split('/').filter { it.isNotEmpty() }

            try {
                when {
                    parts.size >= 2 && parts[0] == "a" -> resolveAlbum(url, parts[1])
                    parts.size >= 2 && parts[0] in setOf("f", "e") -> resolveSingleFile(parts[1], originalUrl = url)
                    parts.size >= 4 && parts[0] == "api" && parts[1] == "file" -> resolveSingleFile(parts[3], originalUrl = url)
                    else -> ProviderResult.Failure(ProviderError.Unsupported("Unsupported Cyberdrop path: ${uri.path}"))
                }
            } catch (e: SocketTimeoutException) {
                ProviderResult.Failure(ProviderError.Timeout("Timed out connecting to Cyberdrop"))
            } catch (e: IOException) {
                ProviderResult.Failure(ProviderError.NetworkError("Network error resolving Cyberdrop: ${e.message}"))
            }
        }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val fileId = item.providerFileId ?: return@withContext DownloadResult.Failed(
                ProviderError.ParseError("Missing Cyberdrop file identifier"),
            )
            try {
                val authUrl = "${apiBase()}/file/auth/$fileId"
                val req = Request.Builder().url(authUrl)
                    .header("Referer", "${webBase()}/f/$fileId")
                    .header("User-Agent", settingsStore.current().customUserAgent)
                    .build()
                rateLimiter.withRateLimit("api.cyberdrop.cr", 250L) {
                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (isChallenge(resp.code, body)) {
                            return@withRateLimit DownloadResult.Failed(
                                ProviderError.ChallengeRequired("Cyberdrop DDoS-Guard challenge blocked refresh"),
                            )
                        }
                        if (resp.code == 404) return@withRateLimit DownloadResult.Expired("File no longer exists on Cyberdrop")
                        if (!resp.isSuccessful) {
                            return@withRateLimit DownloadResult.Failed(ProviderError.NetworkError("HTTP ${resp.code}"))
                        }
                        val obj = json.parseToJsonElement(body).jsonObject
                        val freshUrl = obj["url"]?.jsonPrimitive?.contentOrNull
                            ?: return@withRateLimit DownloadResult.Failed(ProviderError.ParseError("Missing url in auth payload"))
                        DownloadResult.Refreshed(
                            downloadUrl = freshUrl,
                            headers = mapOf("Referer" to "${webBase()}/f/$fileId"),
                        )
                    }
                }
            } catch (e: IOException) {
                DownloadResult.Failed(ProviderError.NetworkError("Refresh failed: ${e.message}"))
            }
        }

    private suspend fun resolveSingleFile(fileId: String, originalUrl: String): ProviderResult {
        val api = apiBase()
        val referer = "${webBase()}/f/$fileId"
        val infoObj = fetchApiJson("$api/file/info/$fileId", referer)
            ?: return ProviderResult.Failure(ProviderError.NotFound("Cyberdrop file $fileId not found"))
        if (infoObj["__challenge__"] != null) {
            return ProviderResult.Failure(ProviderError.ChallengeRequired("Cyberdrop returned a DDoS-Guard challenge"))
        }

        val authObj = fetchApiJson("$api/file/auth/$fileId", referer)
            ?: return ProviderResult.Failure(ProviderError.NotFound("Cyberdrop file auth missing for $fileId"))
        if (authObj["__challenge__"] != null) {
            return ProviderResult.Failure(ProviderError.ChallengeRequired("Cyberdrop returned a DDoS-Guard challenge"))
        }

        val rawName = infoObj["name"]?.jsonPrimitive?.contentOrNull ?: fileId
        val dlUrl = authObj["url"]?.jsonPrimitive?.contentOrNull
            ?: return ProviderResult.Failure(ProviderError.ParseError("Cyberdrop auth response missing download url"))
        val cleanName = FilenameSanitizer.sanitizeFileName(rawName)
        val rawExt = FilenameSanitizer.extensionOf(cleanName)
        val dlExt = FilenameSanitizer.extensionOf(FilenameSanitizer.fileNameFromUrl(dlUrl))
        val safeName = if (!FilenameSanitizer.isRecognizedExtension(rawExt) && FilenameSanitizer.isRecognizedExtension(dlExt)) {
            FilenameSanitizer.sanitizeFileName("$cleanName.$dlExt")
        } else {
            cleanName
        }
        val ext = FilenameSanitizer.extensionOf(safeName)
        val sizeBytes = infoObj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val thumb = infoObj["thumbnail_url"]?.jsonPrimitive?.contentOrNull

        return ProviderResult.SingleFile(
            ResolvedMediaItem(
                providerId = ProviderId.CYBERDROP,
                providerFileId = fileId,
                originalUrl = originalUrl,
                sourcePageUrl = referer,
                downloadUrl = dlUrl,
                filename = safeName,
                mediaType = MediaType.fromExtensionOrMime(ext),
                mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                expectedSizeBytes = sizeBytes,
                thumbnailUrl = thumb,
                headers = mapOf("Referer" to referer),
            ),
        )
    }

    private suspend fun resolveAlbum(originalUrl: String, albumId: String): ProviderResult {
        val noJsUrl = "${webBase()}/a/$albumId?nojs"
        val req = Request.Builder().url(noJsUrl)
            .header("User-Agent", settingsStore.current().customUserAgent)
            .build()
        val outcome: Pair<String?, ProviderError?> = rateLimiter.withRateLimit("cyberdrop", 250L) {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    isChallenge(resp.code, body) -> null to ProviderError.ChallengeRequired("Cyberdrop album gated by DDoS-Guard challenge")
                    resp.code == 404 -> null to ProviderError.NotFound("Cyberdrop album $albumId not found")
                    resp.code == 429 -> null to ProviderError.RateLimited(resp.header("Retry-After")?.toLongOrNull(), "Cyberdrop rate limited (429)")
                    !resp.isSuccessful -> null to ProviderError.NetworkError("Cyberdrop returned HTTP ${resp.code}")
                    else -> body to null
                }
            }
        }
        outcome.second?.let { return ProviderResult.Failure(it) }
        val html = outcome.first ?: return ProviderResult.Failure(ProviderError.NetworkError("Empty Cyberdrop response"))

        val doc = Jsoup.parse(html, noJsUrl)
        val albumTitle = FilenameSanitizer.sanitizeFolderSegment(
            doc.selectFirst("#title")?.text()?.trim() ?: "Cyberdrop $albumId",
            fallback = albumId,
        )
        val fileLinks = doc.select("a#file[href]")
            .mapNotNull { it.attr("abs:href").takeIf(String::isNotBlank) }
            .distinct()

        if (fileLinks.isEmpty()) {
            return ProviderResult.Failure(ProviderError.NotFound("No files found in Cyberdrop album $albumId"))
        }

        val entries = mutableListOf<ResolvedMediaItem>()
        val partialFailures = mutableListOf<AlbumPartialFailure>()
        for (link in fileLinks) {
            val fileId = link.substringBefore('?').trimEnd('/').substringAfterLast('/')
            when (val res = resolveSingleFile(fileId, originalUrl = link)) {
                is ProviderResult.SingleFile -> entries += res.item
                is ProviderResult.Failure -> {
                    entries += ResolvedMediaItem(
                        providerId = ProviderId.CYBERDROP,
                        providerFileId = fileId,
                        originalUrl = link,
                        sourcePageUrl = link,
                        downloadUrl = null,
                        filename = fileId,
                        mediaType = MediaType.OTHER,
                        resolutionStatus = ItemResolutionStatus.FAILED,
                        errorReason = res.error.message,
                    )
                    partialFailures += AlbumPartialFailure(link, fileId, res.error.message)
                }
                else -> Unit
            }
        }

        return ProviderResult.Collection(
            AlbumPreview(
                previewId = "cyberdrop_${albumId}_${UUID.randomUUID()}",
                albumId = albumId,
                providerId = ProviderId.CYBERDROP,
                title = albumTitle,
                sourceUrl = originalUrl,
                entries = entries,
                partialFailures = partialFailures,
                hasMorePages = false,
                totalEstimatedBytes = entries.mapNotNull { it.expectedSizeBytes }.takeIf { it.isNotEmpty() }?.sum(),
            ),
        )
    }

    private suspend fun fetchApiJson(url: String, referer: String): kotlinx.serialization.json.JsonObject? {
        val req = Request.Builder().url(url)
            .header("Referer", referer)
            .header("User-Agent", settingsStore.current().customUserAgent)
            .build()
        return rateLimiter.withRateLimit("api.cyberdrop.cr", 250L) {
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (isChallenge(resp.code, text)) {
                    return@withRateLimit kotlinx.serialization.json.buildJsonObject {
                        put("__challenge__", kotlinx.serialization.json.JsonPrimitive("true"))
                    }
                }
                if (resp.code == 404) return@withRateLimit null
                if (!resp.isSuccessful) {
                    logger.w("Cyberdrop", "API error ${resp.code} for $url")
                    return@withRateLimit null
                }
                runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            }
        }
    }

    private fun normalizeWebUrl(url: String): String {
        val override = webBaseOverride
        if (override != null) return url
        val uri = URI(url.trim())
        val host = uri.host?.lowercase() ?: return url
        val target = if (host in setOf("cyberdrop.me", "cyberdrop.to")) "cyberdrop.cr" else host
        return URI(uri.scheme, uri.userInfo, target, uri.port, uri.rawPath, uri.rawQuery, uri.rawFragment).toString()
    }

    private fun webBase(): String = webBaseOverride ?: "https://cyberdrop.cr"
    private fun apiBase(): String = apiBaseOverride ?: "https://api.cyberdrop.cr/api"

    private fun isChallenge(code: Int, body: String): Boolean {
        if (code == 403 || code == 503) {
            return body.contains("ddos-guard", true) ||
                body.contains("cf-challenge", true) ||
                body.contains("Just a moment", true)
        }
        return false
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class CyberdropProviderModule {
    @Binds
    @IntoSet
    abstract fun bindCyberdropProvider(impl: CyberdropDownloadProvider): DownloadProvider
}
