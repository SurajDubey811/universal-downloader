package com.suraj.universaldownloader.providers.gofile

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.Clock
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
import com.suraj.universaldownloader.core.security.CredentialKeys
import com.suraj.universaldownloader.core.security.CredentialStore
import com.suraj.universaldownloader.core.security.SettingsStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Singleton
class GoFileDownloadProvider internal constructor(
    private val httpClient: OkHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val credentialStore: CredentialStore,
    private val settingsStore: SettingsStore,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val logger: AppLogger,
    private val apiBaseOverride: String? = null,
) : DownloadProvider {

    @Inject
    constructor(
        @ScraperHttpClient httpClient: OkHttpClient,
        rateLimiter: HostRateLimiter,
        credentialStore: CredentialStore,
        settingsStore: SettingsStore,
        dispatchers: DispatcherProvider,
        clock: Clock,
        logger: AppLogger,
    ) : this(httpClient, rateLimiter, credentialStore, settingsStore, dispatchers, clock, logger, null)

    private val json = Json { ignoreUnknownKeys = true }

    override val id: ProviderId = ProviderId.GOFILE

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.GOFILE,
        displayName = "GoFile",
        status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
        summary = "Resolves GoFile shares, recursive nested folders, password-protected folders, MD5 checksums, and guest/API accounts.",
        limitations = listOf(
            "Requires X-Website-Token salt (configurable in Settings if GoFile rotates it).",
            "Free accounts may rate-limit frozen files older than 30 days.",
        ),
        supportsAlbums = true,
        supportsNestedFolders = true,
        supportsPasswords = true,
        supportsAccountAuth = true,
        supportsRangeResume = true,
    )

    override fun canHandle(url: String): Boolean {
        val uri = UrlValidator.parseHttpUri(url) ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "gofile.io" || host.endsWith(".gofile.io")
    }

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        val contentId = extractContentId(url)
            ?: return@withContext AccessResult.InvalidUrl("Expected a GoFile /d/<id> URL")
        when (val res = resolve(url)) {
            is ProviderResult.SingleFile, is ProviderResult.Collection -> AccessResult.Accessible
            is ProviderResult.RequiresPassword -> AccessResult.PasswordRequired(res.message)
            is ProviderResult.RequiresAuthentication -> AccessResult.AuthenticationRequired(res.message)
            is ProviderResult.Failure -> when (res.error) {
                is ProviderError.AccessDenied -> AccessResult.Restricted(res.error.message)
                else -> AccessResult.Unavailable(res.error.message)
            }
        }
    }

    override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult =
        withContext(dispatchers.io) {
            val contentId = extractContentId(url)
                ?: return@withContext ProviderResult.Failure(
                    ProviderError.InvalidUrl("Could not find /d/<id> in GoFile URL"),
                )

            val queryPassword = extractPasswordFromQuery(url)
            val effectivePassword = options.password?.takeIf { it.isNotBlank() } ?: queryPassword

            try {
                val token = obtainAccountToken(forceRefresh = false)
                    ?: return@withContext ProviderResult.Failure(
                        ProviderError.AuthenticationRequired("Could not create or load GoFile session token"),
                    )

                val rootFetch = fetchContentTree(
                    contentId = contentId,
                    token = token,
                    password = effectivePassword,
                    allowTokenRefresh = true,
                )
                return@withContext rootFetch
            } catch (e: SocketTimeoutException) {
                ProviderResult.Failure(ProviderError.Timeout("Timed out contacting GoFile API"))
            } catch (e: IOException) {
                ProviderResult.Failure(ProviderError.NetworkError("Network error contacting GoFile: ${e.message}"))
            }
        }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val targetUrl = item.sourcePageUrl ?: item.originalUrl
            try {
                when (val res = resolve(targetUrl)) {
                    is ProviderResult.SingleFile -> {
                        val freshUrl = res.item.downloadUrl
                            ?: return@withContext DownloadResult.Expired("GoFile file link unavailable")
                        DownloadResult.Refreshed(
                            downloadUrl = freshUrl,
                            headers = res.item.headers,
                            expectedSizeBytes = res.item.expectedSizeBytes,
                        )
                    }
                    is ProviderResult.Collection -> {
                        val match = res.preview.entries.firstOrNull {
                            (item.providerFileId != null && it.providerFileId == item.providerFileId) ||
                                it.filename == item.fileName
                        }
                        val freshUrl = match?.downloadUrl
                            ?: return@withContext DownloadResult.Expired("GoFile item link not found during refresh")
                        DownloadResult.Refreshed(
                            downloadUrl = freshUrl,
                            headers = match.headers,
                            expectedSizeBytes = match.expectedSizeBytes,
                        )
                    }
                    is ProviderResult.RequiresAuthentication -> DownloadResult.RequiresAuth(res.message)
                    is ProviderResult.RequiresPassword -> DownloadResult.RequiresAuth(res.message)
                    is ProviderResult.Failure -> DownloadResult.Failed(res.error)
                }
            } catch (e: IOException) {
                DownloadResult.Failed(ProviderError.NetworkError("GoFile refresh failed: ${e.message}"))
            }
        }

    private suspend fun fetchContentTree(
        contentId: String,
        token: String,
        password: String?,
        allowTokenRefresh: Boolean,
    ): ProviderResult {
        val entries = mutableListOf<ResolvedMediaItem>()
        val partialFailures = mutableListOf<AlbumPartialFailure>()
        val passwordHash = password?.let(::sha256Hex)

        val rootResult = fetchAllPagesForNode(contentId, token, passwordHash, allowTokenRefresh)
        when (rootResult) {
            is NodeFetchOutcome.AuthRefreshNeeded -> {
                val freshToken = obtainAccountToken(forceRefresh = true)
                    ?: return ProviderResult.Failure(
                        ProviderError.AuthenticationRequired("GoFile authentication failed; please check or clear your GoFile token"),
                    )
                return fetchContentTree(contentId, freshToken, password, allowTokenRefresh = false)
            }
            is NodeFetchOutcome.RequiresPassword ->
                return ProviderResult.RequiresPassword(
                    providerId = ProviderId.GOFILE,
                    originalUrl = "https://gofile.io/d/$contentId",
                    message = rootResult.message,
                )
            is NodeFetchOutcome.Failure -> return ProviderResult.Failure(rootResult.error)
            is NodeFetchOutcome.Success -> {
                val rootNode = rootResult.node
                val rootType = rootNode["type"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "folder"
                val rootName = FilenameSanitizer.sanitizeFolderSegment(
                    rootNode["name"]?.jsonPrimitive?.contentOrNull ?: contentId,
                    fallback = contentId,
                )

                if (rootType == "file") {
                    val single = mapFileNode(
                        node = rootNode,
                        fileId = rootNode["id"]?.jsonPrimitive?.contentOrNull ?: contentId,
                        shareUrl = "https://gofile.io/d/$contentId",
                        relativePath = "",
                        token = token,
                    )
                    return if (single.resolutionStatus == ItemResolutionStatus.RESOLVED && single.downloadUrl != null) {
                        ProviderResult.SingleFile(single)
                    } else {
                        ProviderResult.Failure(
                            ProviderError.AccessDenied(single.errorReason ?: "File inaccessible on GoFile"),
                        )
                    }
                }

                var hasNested = false
                suspend fun walk(folderNode: JsonObject, currentRelativePath: String, visited: MutableSet<String>) {
                    val childrenObj = folderNode["children"] as? JsonObject ?: return
                    for ((childKey, childEl) in childrenObj.entries) {
                        val child = childEl as? JsonObject ?: continue
                        val childId = child["id"]?.jsonPrimitive?.contentOrNull ?: childKey
                        val childType = child["type"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "file"
                        if (childType == "folder") {
                            hasNested = true
                            val targetFolderId = child["code"]?.jsonPrimitive?.contentOrNull ?: childId
                            if (!visited.add(targetFolderId)) continue
                            val folderName = FilenameSanitizer.sanitizeFolderSegment(
                                child["name"]?.jsonPrimitive?.contentOrNull ?: targetFolderId,
                                fallback = targetFolderId,
                            )
                            val nextPath = if (currentRelativePath.isBlank()) folderName else "$currentRelativePath/$folderName"
                            when (val nestedOutcome = fetchAllPagesForNode(targetFolderId, token, passwordHash, allowTokenRefresh = false)) {
                                is NodeFetchOutcome.Success -> walk(nestedOutcome.node, nextPath, visited)
                                is NodeFetchOutcome.Failure -> partialFailures += AlbumPartialFailure(
                                    sourceUrl = "https://gofile.io/d/$targetFolderId",
                                    label = folderName,
                                    reason = nestedOutcome.error.message,
                                )
                                is NodeFetchOutcome.RequiresPassword -> partialFailures += AlbumPartialFailure(
                                    sourceUrl = "https://gofile.io/d/$targetFolderId",
                                    label = folderName,
                                    reason = nestedOutcome.message,
                                )
                                is NodeFetchOutcome.AuthRefreshNeeded -> partialFailures += AlbumPartialFailure(
                                    sourceUrl = "https://gofile.io/d/$targetFolderId",
                                    label = folderName,
                                    reason = "Session expired mid-traversal",
                                )
                            }
                        } else {
                            val item = mapFileNode(
                                node = child,
                                fileId = childId,
                                shareUrl = "https://gofile.io/d/$contentId",
                                relativePath = currentRelativePath,
                                token = token,
                            )
                            entries += item
                            if (item.resolutionStatus != ItemResolutionStatus.RESOLVED) {
                                partialFailures += AlbumPartialFailure(
                                    sourceUrl = item.originalUrl,
                                    label = item.filename,
                                    reason = item.errorReason ?: "Item unavailable",
                                )
                            }
                        }
                    }
                }

                walk(rootNode, "", mutableSetOf(contentId))

                if (entries.size == 1 && !hasNested && partialFailures.isEmpty() &&
                    entries.first().resolutionStatus == ItemResolutionStatus.RESOLVED
                ) {
                    return ProviderResult.SingleFile(entries.first())
                }

                if (entries.isEmpty() && partialFailures.isEmpty()) {
                    return ProviderResult.Failure(ProviderError.NotFound("No files found in GoFile folder $contentId"))
                }

                val totalEstimated = entries.mapNotNull { it.expectedSizeBytes }.takeIf { it.isNotEmpty() }?.sum()
                return ProviderResult.Collection(
                    AlbumPreview(
                        previewId = "gofile_${contentId}_${UUID.randomUUID()}",
                        albumId = contentId,
                        providerId = ProviderId.GOFILE,
                        title = rootName,
                        sourceUrl = "https://gofile.io/d/$contentId",
                        entries = entries,
                        partialFailures = partialFailures,
                        hasMorePages = false,
                        totalEstimatedBytes = totalEstimated,
                        isNestedTree = hasNested,
                    ),
                )
            }
        }
    }

    private suspend fun fetchAllPagesForNode(
        contentId: String,
        token: String,
        passwordHash: String?,
        allowTokenRefresh: Boolean,
    ): NodeFetchOutcome {
        val settings = settingsStore.current()
        val ua = settings.customUserAgent
        val wt = computeWebsiteToken(ua, token, settings.gofileWebsiteTokenSalt)
        var page = 1
        var mergedData: JsonObject? = null
        val mergedChildren = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()

        while (true) {
            val base = apiBase()
            val urlBuilder = StringBuilder("$base/contents/$contentId?contentFilter=&page=$page&pageSize=100&sortField=name&sortDirection=1")
            if (!passwordHash.isNullOrBlank()) {
                urlBuilder.append("&password=").append(passwordHash)
            }

            val req = Request.Builder()
                .url(urlBuilder.toString())
                .header("User-Agent", ua)
                .header("Origin", "https://gofile.io")
                .header("Referer", "https://gofile.io/")
                .header("Authorization", "Bearer $token")
                .header("X-BL", BROWSER_LANGUAGE)
                .header("X-Website-Token", wt)
                .build()

            val payload = rateLimiter.withRateLimit("api.gofile.io", 300L) {
                httpClient.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.code == 429) {
                        return@withRateLimit null to ProviderError.RateLimited(
                            resp.header("Retry-After")?.toLongOrNull(),
                            "GoFile API rate limit reached (429)",
                        )
                    }
                    if (resp.code == 401 || resp.code == 403) {
                        return@withRateLimit null to ProviderError.AuthenticationRequired("GoFile rejected token (HTTP ${resp.code})")
                    }
                    val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                        ?: return@withRateLimit null to ProviderError.ParseError("Invalid JSON from GoFile")
                    parsed to null
                }
            }

            val err = payload.second
            if (err != null) {
                if (err is ProviderError.AuthenticationRequired && allowTokenRefresh) {
                    return NodeFetchOutcome.AuthRefreshNeeded
                }
                return NodeFetchOutcome.Failure(err)
            }

            val obj = payload.first ?: return NodeFetchOutcome.Failure(ProviderError.ParseError("Empty GoFile response"))
            val status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()

            if (status != "ok") {
                return when {
                    status.contains("notFound", ignoreCase = true) ->
                        NodeFetchOutcome.Failure(ProviderError.NotFound("GoFile folder or file $contentId not found"))
                    status.contains("rateLimit", ignoreCase = true) ->
                        NodeFetchOutcome.Failure(ProviderError.RateLimited(null, "GoFile rate limited: $status"))
                    (status.contains("notPremium", ignoreCase = true) ||
                        status.contains("wrongToken", ignoreCase = true) ||
                        status.contains("invalidToken", ignoreCase = true) ||
                        status.contains("notAuthenticated", ignoreCase = true)) -> {
                        if (allowTokenRefresh && credentialStore.getSecret(CredentialKeys.GOFILE_API_TOKEN) == null) {
                            NodeFetchOutcome.AuthRefreshNeeded
                        } else {
                            NodeFetchOutcome.Failure(
                                ProviderError.AuthenticationRequired("GoFile rejected session or website token ($status)"),
                            )
                        }
                    }
                    else -> NodeFetchOutcome.Failure(ProviderError.NetworkError("GoFile API error: $status"))
                }
            }

            val data = obj["data"]?.jsonObject
                ?: return NodeFetchOutcome.Failure(ProviderError.ParseError("Missing data object in GoFile response"))
            val canAccess = data["canAccess"]?.jsonPrimitive?.booleanOrNull ?: true
            if (!canAccess) {
                val pwdStatus = data["passwordStatus"]?.jsonPrimitive?.contentOrNull.orEmpty()
                return when (pwdStatus) {
                    "passwordRequired" -> NodeFetchOutcome.RequiresPassword("This GoFile folder is password protected")
                    "passwordWrong" -> NodeFetchOutcome.Failure(ProviderError.WrongPassword("Incorrect GoFile folder password"))
                    else -> NodeFetchOutcome.Failure(ProviderError.AccessDenied("GoFile folder is private or restricted"))
                }
            }

            if (mergedData == null) {
                mergedData = data
            }
            val pageChildren = data["children"] as? JsonObject
            pageChildren?.entries?.forEach { (k, v) -> mergedChildren[k] = v }

            val hasNextPage = obj["metadata"]?.jsonObject?.get("hasNextPage")?.jsonPrimitive?.booleanOrNull ?: false
            if (!hasNextPage) break
            page++
        }

        val baseData = mergedData ?: return NodeFetchOutcome.Failure(ProviderError.ParseError("No data pages retrieved"))
        val combined = JsonObject(
            baseData.toMutableMap().apply {
                if (mergedChildren.isNotEmpty()) {
                    put("children", JsonObject(mergedChildren))
                }
            },
        )
        return NodeFetchOutcome.Success(combined)
    }

    private fun mapFileNode(
        node: JsonObject,
        fileId: String,
        shareUrl: String,
        relativePath: String,
        token: String,
    ): ResolvedMediaItem {
        val name = FilenameSanitizer.sanitizeFileName(
            node["name"]?.jsonPrimitive?.contentOrNull ?: fileId,
            fallback = fileId,
        )
        val mime = node["mimetype"]?.jsonPrimitive?.contentOrNull
        val ext = FilenameSanitizer.extensionOf(name).ifEmpty {
            FilenameSanitizer.extensionForMimeType(mime).orEmpty()
        }
        val size = node["size"]?.jsonPrimitive?.longOrNull
        val md5 = node["md5"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val thumb = node["thumbnail"]?.jsonPrimitive?.contentOrNull
        val viruses = node["viruses"]?.jsonPrimitive?.booleanOrNull == true
        val isFrozen = node["isFrozen"]?.jsonPrimitive?.booleanOrNull == true
        val rawLink = node["link"]?.jsonPrimitive?.contentOrNull
        val directLink = node["directLink"]?.jsonPrimitive?.contentOrNull
        val effectiveLink = when {
            !rawLink.isNullOrBlank() && rawLink != "overloaded" -> rawLink
            !directLink.isNullOrBlank() -> directLink
            else -> null
        }

        val status = when {
            viruses -> ItemResolutionStatus.UNAVAILABLE
            effectiveLink == null -> ItemResolutionStatus.FAILED
            else -> ItemResolutionStatus.RESOLVED
        }
        val err = when {
            viruses -> "Flagged as dangerous by GoFile"
            effectiveLink == null -> "No download link returned by GoFile"
            isFrozen -> "Marked as frozen on GoFile; transfer may fail if archived"
            else -> null
        }

        return ResolvedMediaItem(
            providerId = ProviderId.GOFILE,
            providerFileId = fileId,
            originalUrl = "$shareUrl#$fileId",
            sourcePageUrl = shareUrl,
            downloadUrl = effectiveLink,
            filename = name,
            relativeFolderPath = relativePath,
            mediaType = MediaType.fromExtensionOrMime(ext, mime),
            mimeType = mime ?: FilenameSanitizer.mimeTypeForExtension(ext),
            expectedSizeBytes = size,
            thumbnailUrl = thumb,
            expectedChecksum = md5,
            checksumAlgorithm = if (md5 != null) "MD5" else null,
            headers = mapOf(
                "Referer" to "https://gofile.io/",
                "Cookie" to "accountToken=$token",
            ),
            resolutionStatus = status,
            errorReason = err,
        )
    }

    private suspend fun obtainAccountToken(forceRefresh: Boolean): String? {
        val personal = credentialStore.getSecret(CredentialKeys.GOFILE_API_TOKEN)
        if (!personal.isNullOrBlank()) return personal

        if (!forceRefresh) {
            val cached = credentialStore.getSecret(CredentialKeys.GOFILE_GUEST_TOKEN)
            if (!cached.isNullOrBlank()) return cached
        }

        val ua = settingsStore.current().customUserAgent
        val base = apiBase()
        val createReq = Request.Builder()
            .url("$base/accounts")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("User-Agent", ua)
            .header("Origin", "https://gofile.io")
            .header("Referer", "https://gofile.io/")
            .build()

        val token = rateLimiter.withRateLimit("api.gofile.io", 200L) {
            httpClient.newCall(createReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withRateLimit null
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@withRateLimit null
                if (obj["status"]?.jsonPrimitive?.contentOrNull != "ok") return@withRateLimit null
                obj["data"]?.jsonObject?.get("token")?.jsonPrimitive?.contentOrNull
            }
        } ?: return null

        // Warm guest website session per gofile-dl flow
        val warmReq = Request.Builder()
            .url("$base/accounts/website")
            .header("User-Agent", ua)
            .header("Origin", "https://gofile.io")
            .header("Referer", "https://gofile.io/")
            .header("Authorization", "Bearer $token")
            .build()
        runCatching {
            httpClient.newCall(warmReq).execute().close()
        }

        credentialStore.putSecret(CredentialKeys.GOFILE_GUEST_TOKEN, token)
        logger.i("GoFile", "Provisioned fresh GoFile guest session token")
        return token
    }

    internal fun computeWebsiteToken(userAgent: String, token: String, salt: String): String {
        val period = (clock.nowEpochMillis() / 1000L) / 14_400L
        val raw = "$userAgent::$BROWSER_LANGUAGE::$token::$period::$salt"
        return sha256Hex(raw)
    }

    private fun extractContentId(url: String): String? {
        val uri = UrlValidator.parseHttpUri(url) ?: return null
        val segments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
        val idx = segments.indexOf("d")
        return if (idx >= 0 && idx + 1 < segments.size) segments[idx + 1] else null
    }

    private fun extractPasswordFromQuery(url: String): String? {
        val rawQuery = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
        return rawQuery.split('&')
            .firstOrNull { it.startsWith("password=") }
            ?.substringAfter("password=")
            ?.let { runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun apiBase(): String = apiBaseOverride ?: "https://api.gofile.io"

    private sealed class NodeFetchOutcome {
        data class Success(val node: JsonObject) : NodeFetchOutcome()
        data class RequiresPassword(val message: String) : NodeFetchOutcome()
        data object AuthRefreshNeeded : NodeFetchOutcome()
        data class Failure(val error: ProviderError) : NodeFetchOutcome()
    }

    companion object {
        private const val BROWSER_LANGUAGE = "en-US"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class GoFileProviderModule {
    @Binds
    @IntoSet
    abstract fun bindGoFileProvider(impl: GoFileDownloadProvider): DownloadProvider
}
