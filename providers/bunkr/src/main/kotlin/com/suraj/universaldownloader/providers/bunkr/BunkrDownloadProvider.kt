package com.suraj.universaldownloader.providers.bunkr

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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup

/**
 * Bunkr adapter supporting:
 *  - individual file pages (/f/<slug>, /v/<slug>, /i/<slug>, /d/<slug>)
 *  - dl.bunkr.cr/file/<id> via POST /api/_001_v2
 *  - public albums (/a/<id>?advanced=1) with pagination and partial failure isolation
 *  - jsCDN + signUrl (https://glb-apisign.cdn.cr/sign) resolution and link refresh
 */
@Singleton
class BunkrDownloadProvider internal constructor(
    private val httpClient: OkHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val settingsStore: SettingsStore,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val signUrlOverride: String? = null,
    private val dlApiBaseOverride: String? = null,
    private val allowLoopbackSigningForTests: Boolean = false,
) : DownloadProvider {

    @Inject
    constructor(
        @ScraperHttpClient httpClient: OkHttpClient,
        rateLimiter: HostRateLimiter,
        settingsStore: SettingsStore,
        dispatchers: DispatcherProvider,
        logger: AppLogger,
    ) : this(
        httpClient = httpClient,
        rateLimiter = rateLimiter,
        settingsStore = settingsStore,
        dispatchers = dispatchers,
        logger = logger,
        signUrlOverride = null,
        dlApiBaseOverride = null,
        allowLoopbackSigningForTests = false,
    )

    private val json = Json { ignoreUnknownKeys = true }

    override val id: ProviderId = ProviderId.BUNKR

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.BUNKR,
        displayName = "Bunkr",
        status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
        summary = "Resolves Bunkr albums, single item pages, and signed CDN video/image links using jsCDN + glb-apisign.cdn.cr.",
        limitations = listOf(
            "Cloudflare or DDoS-Guard JS challenges are reported cleanly without bypass.",
            "Signed video URLs expire quickly and are automatically refreshed on 401/403.",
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
        return isBunkrHost(host)
    }

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        if (!canHandle(url)) return@withContext AccessResult.InvalidUrl("Not a recognised Bunkr URL")
        try {
            val normalized = normalizeUrl(url)
            val req = Request.Builder().url(normalized).get().apply {
                pageHeaders(normalized).forEach { (k, v) -> header(k, v) }
            }.build()
            rateLimiter.withRateLimit("bunkr", 250L) {
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    when {
                        isChallenge(resp.code, body) -> AccessResult.Restricted("Anti-bot challenge active on Bunkr")
                        resp.code == 404 -> AccessResult.Unavailable("Bunkr album or file not found (404)")
                        isMaintenance(body) -> AccessResult.Unavailable("Bunkr storage server is under maintenance")
                        resp.code in 200..299 -> AccessResult.Accessible
                        else -> AccessResult.Unavailable("HTTP ${resp.code}")
                    }
                }
            }
        } catch (e: IOException) {
            AccessResult.Unavailable("Unable to connect to Bunkr: ${e.message}")
        }
    }

    override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult =
        resolvePage(url = url, cursor = "1", options = options)

    override suspend fun resolvePage(
        url: String,
        cursor: String,
        options: ResolveOptions,
    ): ProviderResult = withContext(dispatchers.io) {
        if (!canHandle(url)) {
            return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Not a Bunkr URL"))
        }
        val normalized = normalizeUrl(url)
        val uri = UrlValidator.parseHttpUri(normalized)
            ?: return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Malformed Bunkr URL"))
        val segments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }

        try {
            when {
                isDirectCdnMediaUrl(uri) -> resolveDirectCdnMedia(normalized)
                uri.host.equals("dl.bunkr.cr", ignoreCase = true) && segments.firstOrNull() == "file" && segments.size >= 2 ->
                    resolveByFileId(fileId = segments[1], sourceUrl = normalized)
                segments.firstOrNull()?.lowercase() in setOf("f", "v", "i", "d") && segments.size >= 2 ->
                    resolveItemPage(normalized, albumFallbackName = null)
                segments.firstOrNull()?.lowercase() == "a" && segments.size >= 2 -> {
                    val page = cursor.toIntOrNull()?.coerceAtLeast(1) ?: 1
                    resolveAlbumPage(albumUrl = normalized, albumId = segments[1], page = page)
                }
                else -> ProviderResult.Failure(ProviderError.Unsupported("Unrecognised Bunkr path: ${uri.path}"))
            }
        } catch (e: SocketTimeoutException) {
            ProviderResult.Failure(ProviderError.Timeout("Timed out resolving Bunkr URL"))
        } catch (e: IOException) {
            ProviderResult.Failure(ProviderError.NetworkError("Network error resolving Bunkr: ${e.message}"))
        }
    }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val pageUrl = item.sourcePageUrl ?: item.originalUrl
            try {
                when (val res = resolve(pageUrl)) {
                    is ProviderResult.SingleFile -> {
                        val freshUrl = res.item.downloadUrl
                            ?: return@withContext DownloadResult.Expired("Bunkr returned no download URL")
                        DownloadResult.Refreshed(
                            downloadUrl = freshUrl,
                            headers = res.item.headers,
                            expectedSizeBytes = res.item.expectedSizeBytes,
                            expiresAtEpochMillis = res.item.expiresAtEpochMillis,
                        )
                    }
                    is ProviderResult.Failure -> DownloadResult.Failed(res.error)
                    else -> DownloadResult.Expired("Could not refresh Bunkr URL")
                }
            } catch (e: IOException) {
                DownloadResult.Failed(ProviderError.NetworkError("Refresh failed: ${e.message}"))
            }
        }

    private suspend fun resolveDirectCdnMedia(mediaUrl: String): ProviderResult {
        val signed = signIfVideo(mediaUrl, explicitSignUrl = null)
        val fileName = FilenameSanitizer.fileNameFromUrl(signed.url, fallback = "bunkr_media")
        val ext = FilenameSanitizer.extensionOf(fileName)
        return ProviderResult.SingleFile(
            ResolvedMediaItem(
                providerId = ProviderId.BUNKR,
                providerFileId = fileName,
                originalUrl = mediaUrl,
                sourcePageUrl = mediaUrl,
                downloadUrl = signed.url,
                filename = fileName,
                mediaType = MediaType.fromExtensionOrMime(ext),
                mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                headers = mediaHeaders("https://bunkr.cr/"),
                expiresAtEpochMillis = signed.expiresAtMillis,
            ),
        )
    }

    private suspend fun resolveByFileId(fileId: String, sourceUrl: String): ProviderResult {
        val base = dlApiBaseOverride ?: "https://dl.bunkr.cr"
        val apiUrl = "$base/api/_001_v2"
        val body = """{"id":"$fileId"}""".toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url(apiUrl)
            .post(body)
            .header("Origin", base)
            .header("Referer", "$base/")
            .header("User-Agent", settingsStore.current().customUserAgent)
            .build()
        val respJson = rateLimiter.withRateLimit("dl.bunkr.cr", 250L) {
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.code == 404 || text.contains("File not found", ignoreCase = true)) {
                    return@withRateLimit null
                }
                if (!resp.isSuccessful) {
                    throw IOException("Bunkr API HTTP ${resp.code}")
                }
                json.parseToJsonElement(text).jsonObject
            }
        } ?: return ProviderResult.Failure(ProviderError.NotFound("Bunkr file $fileId not found"))

        val mediaBase = respJson["mediafiles"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val path = respJson["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (mediaBase.isBlank() || path.isBlank()) {
            return ProviderResult.Failure(ProviderError.ParseError("Incomplete media URL in Bunkr API response"))
        }
        val rawCdn = mediaBase.trimEnd('/') + if (path.startsWith("/")) path else "/$path"
        if (!UrlValidator.isValidHttpUrl(rawCdn)) {
            return ProviderResult.Failure(ProviderError.ParseError("Invalid CDN URL returned by Bunkr API"))
        }
        val signed = signIfVideo(rawCdn, explicitSignUrl = null)
        val originalName = respJson["original"]?.jsonPrimitive?.contentOrNull
        val cdnName = FilenameSanitizer.fileNameFromUrl(rawCdn)
        val safeName = formatCombinedFileName(originalName, cdnName)
        val ext = FilenameSanitizer.extensionOf(safeName)

        return ProviderResult.SingleFile(
            ResolvedMediaItem(
                providerId = ProviderId.BUNKR,
                providerFileId = fileId,
                originalUrl = sourceUrl,
                sourcePageUrl = sourceUrl,
                downloadUrl = signed.url,
                filename = safeName,
                mediaType = MediaType.fromExtensionOrMime(ext),
                mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                headers = mediaHeaders("$base/file/$fileId"),
                expiresAtEpochMillis = signed.expiresAtMillis,
            ),
        )
    }

    private suspend fun resolveItemPage(itemUrl: String, albumFallbackName: String?): ProviderResult {
        val fetched = fetchHtmlWithFallback(itemUrl)
        if (fetched is HtmlFetchOutcome.Error) return ProviderResult.Failure(fetched.error)
        val html = (fetched as HtmlFetchOutcome.Success).html
        val finalUrl = fetched.finalUrl
        val doc = Jsoup.parse(html, finalUrl)

        if (isMaintenance(html)) {
            return ProviderResult.Failure(ProviderError.ServerMaintenance("Bunkr server hosting this item is under maintenance"))
        }

        val jsCdn = extractJsVar(html, "jsCDN")
        val signUrl = extractJsVar(html, "signUrl")
        val titleName = doc.selectFirst("h1.text-subs")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: albumFallbackName
        val thumb = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?: extractJsVar(html, "videoCoverUrl")

        if (jsCdn != null) {
            val signed = signIfVideo(jsCdn, explicitSignUrl = signUrl)
            val cdnName = FilenameSanitizer.fileNameFromUrl(jsCdn)
            val mergedName = formatCombinedFileName(titleName, cdnName)
            val ext = FilenameSanitizer.extensionOf(mergedName)
            return ProviderResult.SingleFile(
                ResolvedMediaItem(
                    providerId = ProviderId.BUNKR,
                    providerFileId = slugFromUrl(finalUrl),
                    originalUrl = itemUrl,
                    sourcePageUrl = finalUrl,
                    downloadUrl = signed.url,
                    filename = mergedName,
                    mediaType = MediaType.fromExtensionOrMime(ext),
                    mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                    thumbnailUrl = thumb?.takeIf { it.isNotBlank() },
                    headers = mediaHeaders(finalUrl),
                    expiresAtEpochMillis = signed.expiresAtMillis,
                ),
            )
        }

        val dlHref = doc.selectFirst("a.btn.ic-download-01")?.attr("abs:href")
        if (!dlHref.isNullOrBlank()) {
            val id = dlHref.trimEnd('/').substringAfterLast('/')
            if (id.isNotBlank()) {
                return resolveByFileId(id, sourceUrl = finalUrl)
            }
        }

        return ProviderResult.Failure(
            ProviderError.ParseError("Could not find media URL on Bunkr item page"),
        )
    }

    private suspend fun resolveAlbumPage(albumUrl: String, albumId: String, page: Int): ProviderResult {
        val advancedUrl = appendQueryParams(albumUrl, mapOf("advanced" to "1", "page" to page.toString()))
        val fetched = fetchHtmlWithFallback(advancedUrl)
        if (fetched is HtmlFetchOutcome.Error) return ProviderResult.Failure(fetched.error)
        val html = (fetched as HtmlFetchOutcome.Success).html
        val finalUrl = fetched.finalUrl
        val doc = Jsoup.parse(html, finalUrl)

        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: "Bunkr Album $albumId"
        val albumTitle = FilenameSanitizer.sanitizeFolderSegment(
            FilenameSanitizer.repairLatin1Mojibake(rawTitle),
            fallback = albumId,
        )

        val totalPages = extractTotalPages(doc)
        val albumFileEntries = parseAlbumFilesScript(html)

        val entries = mutableListOf<ResolvedMediaItem>()
        val partialFailures = mutableListOf<AlbumPartialFailure>()
        val origin = originOf(finalUrl)

        if (albumFileEntries.isNotEmpty()) {
            for (entry in albumFileEntries) {
                val itemPageUrl = "$origin/f/${entry.slug}"
                val itemRes = resolveItemPage(itemPageUrl, albumFallbackName = entry.original ?: entry.name)
                when (itemRes) {
                    is ProviderResult.SingleFile -> {
                        val enriched = itemRes.item.copy(
                            expectedSizeBytes = itemRes.item.expectedSizeBytes ?: entry.size,
                            thumbnailUrl = itemRes.item.thumbnailUrl ?: entry.thumbnail,
                        )
                        entries += enriched
                    }
                    is ProviderResult.Failure -> {
                        val status = if (itemRes.error is ProviderError.ServerMaintenance) {
                            ItemResolutionStatus.MAINTENANCE
                        } else {
                            ItemResolutionStatus.FAILED
                        }
                        val fallbackName = FilenameSanitizer.sanitizeFileName(entry.original ?: entry.name ?: entry.slug)
                        val ext = FilenameSanitizer.extensionOf(fallbackName)
                        entries += ResolvedMediaItem(
                            providerId = ProviderId.BUNKR,
                            providerFileId = entry.slug,
                            originalUrl = itemPageUrl,
                            sourcePageUrl = itemPageUrl,
                            downloadUrl = null,
                            filename = fallbackName,
                            mediaType = MediaType.fromExtensionOrMime(ext),
                            expectedSizeBytes = entry.size,
                            thumbnailUrl = entry.thumbnail,
                            resolutionStatus = status,
                            errorReason = itemRes.error.message,
                        )
                        partialFailures += AlbumPartialFailure(
                            sourceUrl = itemPageUrl,
                            label = fallbackName,
                            reason = itemRes.error.message,
                        )
                    }
                    else -> Unit
                }
            }
        } else {
            val anchorLinks = doc.select("a.after\\:absolute[href], a[href*=/f/], a[href*=/v/], a[href*=/i/], a[href*=/d/]")
                .mapNotNull { it.attr("abs:href").takeIf(String::isNotBlank) }
                .distinct()

            for (link in anchorLinks) {
                when (val itemRes = resolveItemPage(link, albumFallbackName = null)) {
                    is ProviderResult.SingleFile -> entries += itemRes.item
                    is ProviderResult.Failure -> {
                        val name = FilenameSanitizer.fileNameFromUrl(link)
                        entries += ResolvedMediaItem(
                            providerId = ProviderId.BUNKR,
                            originalUrl = link,
                            sourcePageUrl = link,
                            downloadUrl = null,
                            filename = name,
                            mediaType = MediaType.OTHER,
                            resolutionStatus = if (itemRes.error is ProviderError.ServerMaintenance) {
                                ItemResolutionStatus.MAINTENANCE
                            } else {
                                ItemResolutionStatus.FAILED
                            },
                            errorReason = itemRes.error.message,
                        )
                        partialFailures += AlbumPartialFailure(link, name, itemRes.error.message)
                    }
                    else -> Unit
                }
            }
        }

        if (entries.isEmpty() && partialFailures.isEmpty()) {
            return ProviderResult.Failure(ProviderError.NotFound("No downloadable items found in Bunkr album $albumId"))
        }

        val totalEstimated = entries.mapNotNull { it.expectedSizeBytes }.takeIf { it.isNotEmpty() }?.sum()
        val hasMore = totalPages > page

        return ProviderResult.Collection(
            AlbumPreview(
                previewId = "bunkr_${albumId}_${UUID.randomUUID()}",
                albumId = albumId,
                providerId = ProviderId.BUNKR,
                title = albumTitle,
                sourceUrl = albumUrl,
                entries = entries,
                partialFailures = partialFailures,
                hasMorePages = hasMore,
                nextCursor = if (hasMore) (page + 1).toString() else null,
                totalEstimatedBytes = totalEstimated,
                isNestedTree = false,
            ),
        )
    }

    private suspend fun fetchHtmlWithFallback(url: String): HtmlFetchOutcome {
        val ua = settingsStore.current().customUserAgent
        val req = Request.Builder().url(url).get().apply {
            pageHeaders(url, ua).forEach { (k, v) -> header(k, v) }
        }.build()
        return rateLimiter.withRateLimit("bunkr", 250L) {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    isChallenge(resp.code, body) -> HtmlFetchOutcome.Error(
                        ProviderError.ChallengeRequired("Bunkr returned an anti-bot/Cloudflare challenge"),
                    )
                    resp.code == 404 -> HtmlFetchOutcome.Error(
                        ProviderError.NotFound("Bunkr page not found (HTTP 404)"),
                    )
                    resp.code == 429 -> HtmlFetchOutcome.Error(
                        ProviderError.RateLimited(resp.header("Retry-After")?.toLongOrNull(), "Bunkr rate limit reached (429)"),
                    )
                    !resp.isSuccessful -> HtmlFetchOutcome.Error(
                        ProviderError.NetworkError("Bunkr returned HTTP ${resp.code}"),
                    )
                    else -> HtmlFetchOutcome.Success(body, resp.request.url.toString())
                }
            }
        }
    }

    private suspend fun signIfVideo(rawUrl: String, explicitSignUrl: String?): SignedMediaResult {
        val ext = FilenameSanitizer.extensionOf(rawUrl)
        if (ext !in setOf("mp4", "m4v", "webm", "mkv", "mov")) {
            return SignedMediaResult(rawUrl, null)
        }

        val targetSignBase = signUrlOverride ?: explicitSignUrl ?: DEFAULT_SIGN_ENDPOINT
        if (!allowLoopbackSigningForTests) {
            val isTrusted = UrlValidator.isTrustedPublicHttpsUrl(
                targetSignBase,
                allowedHostSuffixes = setOf("cdn.cr"),
            )
            if (!isTrusted) {
                logger.w("Bunkr", "Refused untrusted Bunkr signUrl: $targetSignBase")
                return SignedMediaResult(rawUrl, null)
            }
        }

        val uri = URI(rawUrl)
        val encodedPath = URLEncoder.encode(uri.path ?: "/", StandardCharsets.UTF_8.name())
        val signEndpoint = "${targetSignBase.trimEnd('/')}?path=$encodedPath"
        val req = Request.Builder()
            .url(signEndpoint)
            .header("User-Agent", settingsStore.current().customUserAgent)
            .build()

        return try {
            rateLimiter.withRateLimit("bunkr-sign", 100L) {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withRateLimit SignedMediaResult(rawUrl, null)
                    val text = resp.body?.string().orEmpty()
                    val obj = json.parseToJsonElement(text).jsonObject
                    val token = obj["token"]?.jsonPrimitive?.contentOrNull ?: return@withRateLimit SignedMediaResult(rawUrl, null)
                    val ex = obj["ex"]?.jsonPrimitive?.contentOrNull ?: return@withRateLimit SignedMediaResult(rawUrl, null)
                    val signedUrl = appendQueryParams(rawUrl, mapOf("token" to token, "ex" to ex))
                    val expiresMillis = ex.toLongOrNull()?.let { it * 1000L }
                    SignedMediaResult(signedUrl, expiresMillis)
                }
            }
        } catch (e: Exception) {
            logger.w("Bunkr", "Video signing failed; using unsigned URL", throwable = e)
            SignedMediaResult(rawUrl, null)
        }
    }

    private fun parseAlbumFilesScript(html: String): List<AlbumFileStub> {
        val match = Regex("""window\.albumFiles\s*=\s*(\[[\s\S]*?\]);""").find(html) ?: return emptyList()
        var jsArray = match.groupValues[1].replace("\\'", "'")
        // Convert unquoted JS object keys like `{ slug: ... }` to valid JSON `"slug": ...`
        jsArray = Regex("""([\{,\s])(id|slug|name|original|extension|type|size|filesize|fileSize|timestamp|thumbnail|cdnEndpoint)\s*:""")
            .replace(jsArray) { "${it.groupValues[1]}\"${it.groupValues[2]}\":" }
        jsArray = Regex(""",\s*([}\]])""").replace(jsArray, "$1")
        return runCatching {
            val arr = json.parseToJsonElement(jsArray) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val slug = obj["slug"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val sizeVal = (obj["size"] ?: obj["filesize"] ?: obj["fileSize"])
                    ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                AlbumFileStub(
                    slug = slug,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull,
                    original = obj["original"]?.jsonPrimitive?.contentOrNull,
                    size = sizeVal,
                    thumbnail = obj["thumbnail"]?.jsonPrimitive?.contentOrNull?.replace("\\/", "/"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun extractTotalPages(doc: org.jsoup.nodes.Document): Int {
        val nav = doc.selectFirst("nav.pagination") ?: return 1
        val fromChildren = nav.select("a, span, button, li")
            .mapNotNull { it.ownText().trim().toIntOrNull() }
            .maxOrNull()
        if (fromChildren != null) return fromChildren
        return Regex("""\d+""").findAll(nav.text())
            .mapNotNull { it.value.toIntOrNull() }
            .maxOrNull() ?: 1
    }

    private fun extractJsVar(html: String, varName: String): String? {
        val regex = Regex("""var\s+$varName\s*=\s*(["'])(.*?)\1""", RegexOption.DOT_MATCHES_ALL)
        val raw = regex.find(html)?.groupValues?.get(2) ?: return null
        return raw.replace("\\u002F", "/").replace("\\/", "/").replace("&amp;", "&").trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun formatCombinedFileName(titleName: String?, cdnFileName: String): String {
        val cleanTitle = titleName
            ?.let { FilenameSanitizer.sanitizeFileName(it, fallback = "") }
            ?.takeIf { FilenameSanitizer.isMeaningfulFilename(it) }
        if (cleanTitle.isNullOrBlank()) return cdnFileName
        val titleExt = FilenameSanitizer.extensionOf(cleanTitle)
        val cdnExt = FilenameSanitizer.extensionOf(cdnFileName)
        return if (!FilenameSanitizer.isRecognizedExtension(titleExt) && FilenameSanitizer.isRecognizedExtension(cdnExt)) {
            FilenameSanitizer.sanitizeFileName("$cleanTitle.$cdnExt", fallback = cdnFileName)
        } else {
            cleanTitle
        }
    }

    private fun isBunkrHost(host: String): Boolean {
        val lower = host.lowercase()
        return lower.contains("bunkr") ||
            lower.contains("bunkrr") ||
            lower.endsWith(".cdn.cr") ||
            lower == "bnkr.b-cdn.net"
    }

    private fun normalizeUrl(url: String): String {
        val uri = URI(url.trim())
        val host = (uri.host ?: return url).lowercase()
        val mappedHost = when {
            host == "get.bunkrr.su" -> "dl.bunkr.cr"
            host in LEGACY_DOMAINS -> "bunkr.cr"
            else -> host
        }
        return if (mappedHost == host) url.trim() else URI(
            uri.scheme, uri.userInfo, mappedHost, uri.port, uri.rawPath, uri.rawQuery, uri.rawFragment,
        ).toString()
    }

    private fun isDirectCdnMediaUrl(uri: URI): Boolean {
        val host = (uri.host ?: "").lowercase()
        val firstSeg = (uri.path ?: "").split('/').firstOrNull { it.isNotEmpty() }?.lowercase()
        if (host.contains("bunkr") && firstSeg in setOf("a", "f", "v", "i", "d", "file")) return false
        val ext = FilenameSanitizer.extensionOf(uri.path ?: "")
        return ext in MEDIA_EXTENSIONS
    }

    private fun isChallenge(code: Int, body: String): Boolean {
        if (code == 403 || code == 503) {
            return body.contains("cf-challenge", true) ||
                body.contains("cf-turnstile", true) ||
                body.contains("Just a moment", true) ||
                body.contains("DDoS-Guard", true) ||
                body.contains("verify you are human", true)
        }
        return body.contains("cf-turnstile", true) && body.contains("challenge-platform", true)
    }

    private fun isMaintenance(html: String): Boolean =
        html.contains("Server under maintenance", true) ||
            html.contains("unavailable for maintenance", true) ||
            html.contains("maintenance is in progress", true)

    private fun pageHeaders(url: String, ua: String = "Mozilla/5.0"): Map<String, String> {
        val origin = originOf(url)
        return mapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "$origin/",
            "Origin" to origin,
        )
    }

    private fun mediaHeaders(referer: String): Map<String, String> {
        val origin = originOf(referer)
        return mapOf(
            "Accept" to "*/*",
            "Referer" to referer,
            "Origin" to origin,
        )
    }

    private fun originOf(url: String): String = runCatching {
        val u = URI(url)
        "${u.scheme}://${u.authority}"
    }.getOrDefault("https://bunkr.cr")

    private fun slugFromUrl(url: String): String =
        url.substringBefore('?').trimEnd('/').substringAfterLast('/')

    private fun appendQueryParams(url: String, params: Map<String, String>): String {
        val uri = URI(url)
        val merged = linkedMapOf<String, String>()
        uri.rawQuery?.split('&')?.filter { it.isNotBlank() }?.forEach { pair ->
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            val v = if (idx >= 0) pair.substring(idx + 1) else ""
            merged[k] = v
        }
        params.forEach { (k, v) ->
            merged[URLEncoder.encode(k, "UTF-8")] = URLEncoder.encode(v, "UTF-8")
        }
        val q = merged.entries.joinToString("&") { "${it.key}=${it.value}" }
        return URI(uri.scheme, uri.userInfo, uri.host, uri.port, uri.rawPath, null, null).toString() +
            if (q.isEmpty()) "" else "?$q"
    }

    private data class SignedMediaResult(val url: String, val expiresAtMillis: Long?)
    private data class AlbumFileStub(
        val slug: String,
        val name: String?,
        val original: String?,
        val size: Long?,
        val thumbnail: String?,
    )

    private sealed class HtmlFetchOutcome {
        data class Success(val html: String, val finalUrl: String) : HtmlFetchOutcome()
        data class Error(val error: ProviderError) : HtmlFetchOutcome()
    }

    companion object {
        private const val DEFAULT_SIGN_ENDPOINT = "https://glb-apisign.cdn.cr/sign"
        private val LEGACY_DOMAINS = setOf(
            "bunkr.black", "bunkr.su", "bunkr.is", "bunkr.la", "bunkr.se", "bunkrr.su", "bunkrrr.org",
        )
        private val MEDIA_EXTENSIONS = setOf("mp4", "webm", "mkv", "mov", "jpg", "jpeg", "png", "gif", "webp", "zip", "rar")
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class BunkrProviderModule {
    @Binds
    @IntoSet
    abstract fun bindBunkrProvider(impl: BunkrDownloadProvider): DownloadProvider
}
