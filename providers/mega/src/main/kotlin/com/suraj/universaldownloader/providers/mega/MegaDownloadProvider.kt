package com.suraj.universaldownloader.providers.mega

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.model.AccessResult
import com.suraj.universaldownloader.core.model.AlbumPartialFailure
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.ContentTransformSpec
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
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Independent pure-Kotlin MEGA adapter for public files and folders using
 * MEGA's JSON-RPC API (https://g.api.mega.co.nz/cs) and standard JCA AES
 * primitives. Official meganz/android integration is excluded due to its
 * MEGA Limited Code Review Licence and private Artifactory / NDK build blocks.
 *
 * Authenticated MEGA account login is explicitly reported as unavailable without
 * the official SDK.
 */
@Singleton
class MegaDownloadProvider internal constructor(
    private val httpClient: OkHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val credentialStore: CredentialStore,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val apiEndpointOverride: String? = null,
) : DownloadProvider {

    @Inject
    constructor(
        @ScraperHttpClient httpClient: OkHttpClient,
        rateLimiter: HostRateLimiter,
        credentialStore: CredentialStore,
        dispatchers: DispatcherProvider,
        logger: AppLogger,
    ) : this(httpClient, rateLimiter, credentialStore, dispatchers, logger, null)

    private val json = Json { ignoreUnknownKeys = true }
    private val seqNo = AtomicInteger(1)

    override val id: ProviderId = ProviderId.MEGA

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.MEGA,
        displayName = "MEGA",
        status = ProviderCompatibilityStatus.SUPPORTED_WITH_LIMITATIONS,
        summary = "Resolves public MEGA file links and recursive nested folders with JCA AES-128-CTR decryption and CBC-MAC verification.",
        limitations = listOf(
            "Official MEGA SDK (nz.mega.sdk) cannot be redistributed/built here due to Code-Review-only licensing and private Artifactory dependencies.",
            "Private/authenticated MEGA account login requires the official SDK and is not supported.",
            "Encrypted CTR streams restart cleanly from byte 0 when interrupted.",
        ),
        supportsAlbums = true,
        supportsNestedFolders = true,
        supportsPasswords = false,
        supportsAccountAuth = false,
        supportsRangeResume = false,
    )

    override fun canHandle(url: String): Boolean {
        val uri = UrlValidator.parseHttpUri(url) ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "mega.nz" || host == "mega.co.nz" || host == "mega.io"
    }

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        val parsed = parseMegaUrl(url)
            ?: return@withContext AccessResult.InvalidUrl("Not a recognised MEGA link")
        if (parsed.isAccountOnlyUrl) {
            return@withContext AccessResult.AuthenticationRequired(
                "Authenticated MEGA account access requires the official MEGA SDK",
            )
        }
        if (parsed.shareKey.isNullOrBlank()) {
            return@withContext AccessResult.PasswordRequired("MEGA decryption key missing after # in link")
        }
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
            val parsed = parseMegaUrl(url)
                ?: return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Malformed MEGA link"))

            if (parsed.isAccountOnlyUrl) {
                return@withContext ProviderResult.Failure(
                    ProviderError.RequiresOfficialSdk(
                        "MEGA authenticated account login is not supported without the official MEGA SDK (excluded due to Code Review license and native Artifactory restrictions). Public file & folder links remain supported.",
                    ),
                )
            }

            // If user supplied a share key via password/key dialog or URL fragment
            val key = parsed.shareKey ?: options.password?.takeIf { it.isNotBlank() }
                ?: return@withContext ProviderResult.RequiresPassword(
                    providerId = ProviderId.MEGA,
                    originalUrl = url,
                    message = "MEGA decryption key (#key) is missing from URL",
                )

            try {
                if (!parsed.isFolder) {
                    resolvePublicFile(parsed.handle, key, originalUrl = url)
                } else {
                    resolvePublicFolder(
                        folderHandle = parsed.handle,
                        folderKey = key,
                        selectedSubfolder = parsed.selectedSubfolder,
                        selectedFile = parsed.selectedFile,
                        originalUrl = url,
                    )
                }
            } catch (e: SocketTimeoutException) {
                ProviderResult.Failure(ProviderError.Timeout("Timed out connecting to MEGA API"))
            } catch (e: IOException) {
                ProviderResult.Failure(ProviderError.NetworkError("MEGA API error: ${e.message}"))
            } catch (e: IllegalArgumentException) {
                ProviderResult.Failure(ProviderError.ParseError("Invalid MEGA key or metadata: ${e.message}"))
            }
        }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val targetUrl = item.sourcePageUrl ?: item.originalUrl
            try {
                when (val res = resolve(targetUrl)) {
                    is ProviderResult.SingleFile -> {
                        val freshUrl = res.item.downloadUrl
                            ?: return@withContext DownloadResult.Expired("MEGA returned no download URL")
                        DownloadResult.Refreshed(
                            downloadUrl = freshUrl,
                            expectedSizeBytes = res.item.expectedSizeBytes,
                        )
                    }
                    is ProviderResult.Failure -> {
                        if (res.error is ProviderError.AuthenticationRequired || res.error is ProviderError.AccessDenied) {
                            DownloadResult.RequiresAuth(res.error.message)
                        } else {
                            DownloadResult.Failed(res.error)
                        }
                    }
                    else -> DownloadResult.Expired("Could not refresh MEGA URL")
                }
            } catch (e: IOException) {
                DownloadResult.Failed(ProviderError.NetworkError("Refresh failed: ${e.message}"))
            }
        }

    /**
     * Explicit check helper for user-configured MEGA account login attempts (tested for honest auth failure reporting).
     */
    suspend fun verifyAccountLoginAttempt(email: String?, password: String?): ProviderResult =
        withContext(dispatchers.io) {
            if (email.isNullOrBlank() || password.isNullOrBlank()) {
                return@withContext ProviderResult.Failure(
                    ProviderError.AuthenticationRequired("MEGA email and password are required"),
                )
            }
            val session = credentialStore.getSecret(CredentialKeys.MEGA_SESSION_TOKEN)
            if (session != null) {
                // Even if user placed a token, check API or report SDK limitation honestly
                val reqBody = """[{"a":"ug"}]"""
                val apiResult = runCatching { postRpc(reqBody, query = "sid=$session") }.getOrNull()
                if (apiResult is JsonArray && apiResult.firstOrNull() is JsonPrimitive) {
                    val code = apiResult.first().jsonPrimitive.intOrNull ?: -11
                    if (code < 0) return@withContext ProviderResult.Failure(mapMegaError(code))
                }
            }
            ProviderResult.Failure(
                ProviderError.RequiresOfficialSdk(
                    "MEGA account login requires the official MEGA SDK (unavailable under Code Review license / private Artifactory).",
                ),
            )
        }

    private suspend fun resolvePublicFile(
        handle: String,
        shareKey: String,
        originalUrl: String,
    ): ProviderResult {
        val decodedKey = decodeUrlSafeBase64(shareKey)
        if (decodedKey.size < 32) {
            return ProviderResult.Failure(ProviderError.ParseError("Invalid MEGA file key length"))
        }
        val decomposed = decomposeFileKey(decodedKey)

        val response = postRpc("""[{"a":"g","g":1,"p":"$handle"}]""")
        val first = response.firstOrNull()
            ?: return ProviderResult.Failure(ProviderError.ParseError("Empty MEGA response"))
        if (first is JsonPrimitive && first.intOrNull != null) {
            return ProviderResult.Failure(mapMegaError(first.intOrNull!!))
        }
        val obj = first.jsonObject
        val dlUrl = obj["g"]?.jsonPrimitive?.contentOrNull
            ?: return ProviderResult.Failure(ProviderError.NotFound("MEGA file is unavailable or removed"))
        val size = obj["s"]?.jsonPrimitive?.longOrNull
        val at = obj["at"]?.jsonPrimitive?.contentOrNull
            ?: return ProviderResult.Failure(ProviderError.ParseError("Missing encrypted MEGA attributes"))

        val fileName = decryptAttributesName(at, decomposed.aesKey)
            ?: FilenameSanitizer.sanitizeFileName(handle)
        val safeName = FilenameSanitizer.sanitizeFileName(fileName)
        val ext = FilenameSanitizer.extensionOf(safeName)

        return ProviderResult.SingleFile(
            ResolvedMediaItem(
                providerId = ProviderId.MEGA,
                providerFileId = handle,
                originalUrl = originalUrl,
                sourcePageUrl = "https://mega.nz/file/$handle#$shareKey",
                downloadUrl = dlUrl,
                filename = safeName,
                mediaType = MediaType.fromExtensionOrMime(ext),
                mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                expectedSizeBytes = size,
                expectedChecksum = decomposed.metaMacHex,
                checksumAlgorithm = "MEGA-MAC",
                supportsRangeResume = false,
                contentTransform = ContentTransformSpec.MegaAesCtr(
                    keyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(decomposed.aesKey),
                    ivHex = decomposed.nonceHex,
                    expectedMetaMacHex = decomposed.metaMacHex,
                ),
            ),
        )
    }

    private suspend fun resolvePublicFolder(
        folderHandle: String,
        folderKey: String,
        selectedSubfolder: String?,
        selectedFile: String?,
        originalUrl: String,
    ): ProviderResult {
        val masterKey = decodeUrlSafeBase64(folderKey)
        if (masterKey.size != 16) {
            return ProviderResult.Failure(ProviderError.ParseError("Invalid MEGA folder key length"))
        }

        val response = postRpc("""[{"a":"f","c":1,"r":1,"ca":1}]""", query = "n=$folderHandle")
        val first = response.firstOrNull()
            ?: return ProviderResult.Failure(ProviderError.ParseError("Empty MEGA folder response"))
        if (first is JsonPrimitive && first.intOrNull != null) {
            return ProviderResult.Failure(mapMegaError(first.intOrNull!!))
        }

        val rootObj = first.jsonObject
        val rawNodes = rootObj["f"]?.jsonArray
            ?: return ProviderResult.Failure(ProviderError.NotFound("MEGA folder has no accessible nodes"))

        val nodes = mutableMapOf<String, MegaNode>()
        for (el in rawNodes) {
            val obj = el as? JsonObject ?: continue
            val h = obj["h"]?.jsonPrimitive?.contentOrNull ?: continue
            val p = obj["p"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val t = obj["t"]?.jsonPrimitive?.intOrNull ?: 0
            val s = obj["s"]?.jsonPrimitive?.longOrNull
            val attr = obj["a"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val rawK = obj["k"]?.jsonPrimitive?.contentOrNull.orEmpty()

            val nodeKeyPart = rawK.substringAfter(':', rawK)
            val decryptedKey = runCatching {
                val encKeyBytes = decodeUrlSafeBase64(nodeKeyPart)
                aesEcbDecrypt(encKeyBytes, masterKey)
            }.getOrNull()

            val name = if (decryptedKey != null && attr.isNotBlank()) {
                val attrKey = if (decryptedKey.size >= 32) {
                    decomposeFileKey(decryptedKey).aesKey
                } else {
                    decryptedKey.copyOf(16)
                }
                decryptAttributesName(attr, attrKey) ?: h
            } else {
                h
            }

            nodes[h] = MegaNode(
                handle = h,
                parentHandle = p,
                type = t,
                name = FilenameSanitizer.sanitizeFileName(name, fallback = h),
                size = s,
                decryptedKey = decryptedKey,
            )
        }

        val rootNode = nodes.values.firstOrNull { it.parentHandle !in nodes } ?: nodes.values.firstOrNull()
        val albumTitle = FilenameSanitizer.sanitizeFolderSegment(rootNode?.name ?: folderHandle, fallback = folderHandle)
        val rootHandle = rootNode?.handle

        fun buildRelativeFolderPath(node: MegaNode, stopAtHandle: String?): String {
            val segments = mutableListOf<String>()
            var cursor = nodes[node.parentHandle]
            val seen = mutableSetOf<String>()
            while (cursor != null && cursor.handle != stopAtHandle && seen.add(cursor.handle)) {
                segments.add(0, FilenameSanitizer.sanitizeFolderSegment(cursor.name))
                cursor = nodes[cursor.parentHandle]
            }
            return segments.joinToString("/")
        }

        fun isDescendantOf(node: MegaNode, ancestorHandle: String): Boolean {
            var cursor: MegaNode? = node
            val seen = mutableSetOf<String>()
            while (cursor != null && seen.add(cursor.handle)) {
                if (cursor.handle == ancestorHandle) return true
                cursor = nodes[cursor.parentHandle]
            }
            return false
        }

        // Single selected file inside folder URL (/folder/<fid>#<key>/file/<fileId>)
        if (!selectedFile.isNullOrBlank()) {
            val targetNode = nodes[selectedFile]
                ?: return ProviderResult.Failure(ProviderError.NotFound("File $selectedFile not found in MEGA folder"))
            val decKey = targetNode.decryptedKey
            if (decKey == null || decKey.size < 32) {
                return ProviderResult.Failure(ProviderError.ParseError("Unable to decrypt file key for $selectedFile"))
            }
            val decomposed = decomposeFileKey(decKey)
            val dlUrl = requestFolderFileUrl(folderHandle, selectedFile)
                ?: return ProviderResult.Failure(ProviderError.NotFound("MEGA file $selectedFile unavailable"))
            val ext = FilenameSanitizer.extensionOf(targetNode.name)
            return ProviderResult.SingleFile(
                ResolvedMediaItem(
                    providerId = ProviderId.MEGA,
                    providerFileId = selectedFile,
                    originalUrl = originalUrl,
                    sourcePageUrl = originalUrl,
                    downloadUrl = dlUrl,
                    filename = targetNode.name,
                    relativeFolderPath = buildRelativeFolderPath(targetNode, rootHandle),
                    mediaType = MediaType.fromExtensionOrMime(ext),
                    mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                    expectedSizeBytes = targetNode.size,
                    expectedChecksum = decomposed.metaMacHex,
                    checksumAlgorithm = "MEGA-MAC",
                    supportsRangeResume = false,
                    contentTransform = ContentTransformSpec.MegaAesCtr(
                        keyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(decomposed.aesKey),
                        ivHex = decomposed.nonceHex,
                        expectedMetaMacHex = decomposed.metaMacHex,
                    ),
                ),
            )
        }

        val anchorHandle = selectedSubfolder ?: rootHandle
        val fileNodes = nodes.values.filter { node ->
            node.type == 0 && (anchorHandle == null || isDescendantOf(node, anchorHandle))
        }

        if (fileNodes.isEmpty()) {
            return ProviderResult.Failure(ProviderError.NotFound("No files found in MEGA folder $folderHandle"))
        }

        val entries = mutableListOf<ResolvedMediaItem>()
        val partialFailures = mutableListOf<AlbumPartialFailure>()
        val hasNested = nodes.values.any { it.type == 1 && it.handle != rootHandle }

        for (fileNode in fileNodes) {
            val fileUrl = "https://mega.nz/folder/$folderHandle#$folderKey/file/${fileNode.handle}"
            val decKey = fileNode.decryptedKey
            if (decKey == null || decKey.size < 32) {
                entries += ResolvedMediaItem(
                    providerId = ProviderId.MEGA,
                    providerFileId = fileNode.handle,
                    originalUrl = fileUrl,
                    sourcePageUrl = fileUrl,
                    downloadUrl = null,
                    filename = fileNode.name,
                    mediaType = MediaType.OTHER,
                    resolutionStatus = ItemResolutionStatus.FAILED,
                    errorReason = "Failed to unwrap file key",
                )
                partialFailures += AlbumPartialFailure(fileUrl, fileNode.name, "Failed to unwrap file key")
                continue
            }
            val decomposed = decomposeFileKey(decKey)
            val ext = FilenameSanitizer.extensionOf(fileNode.name)
            // Keep downloadUrl = null on initial folder preview; central engine resolves exact g URL
            // per selected file right before transfer via refreshDownloadUrl -> resolve(fileUrl)
            entries += ResolvedMediaItem(
                providerId = ProviderId.MEGA,
                providerFileId = fileNode.handle,
                originalUrl = fileUrl,
                sourcePageUrl = fileUrl,
                downloadUrl = null,
                filename = fileNode.name,
                relativeFolderPath = buildRelativeFolderPath(fileNode, anchorHandle),
                mediaType = MediaType.fromExtensionOrMime(ext),
                mimeType = FilenameSanitizer.mimeTypeForExtension(ext),
                expectedSizeBytes = fileNode.size,
                expectedChecksum = decomposed.metaMacHex,
                checksumAlgorithm = "MEGA-MAC",
                supportsRangeResume = false,
                contentTransform = ContentTransformSpec.MegaAesCtr(
                    keyBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(decomposed.aesKey),
                    ivHex = decomposed.nonceHex,
                    expectedMetaMacHex = decomposed.metaMacHex,
                ),
            )
        }

        val totalEstimated = entries.mapNotNull { it.expectedSizeBytes }.takeIf { it.isNotEmpty() }?.sum()
        return ProviderResult.Collection(
            AlbumPreview(
                previewId = "mega_${folderHandle}_${UUID.randomUUID()}",
                albumId = folderHandle,
                providerId = ProviderId.MEGA,
                title = albumTitle,
                sourceUrl = originalUrl,
                entries = entries,
                partialFailures = partialFailures,
                hasMorePages = false,
                totalEstimatedBytes = totalEstimated,
                isNestedTree = hasNested,
            ),
        )
    }

    private suspend fun requestFolderFileUrl(folderHandle: String, nodeHandle: String): String? {
        val resp = postRpc("""[{"a":"g","g":1,"n":"$nodeHandle"}]""", query = "n=$folderHandle")
        val first = resp.firstOrNull() as? JsonObject ?: return null
        return first["g"]?.jsonPrimitive?.contentOrNull
    }

    private suspend fun postRpc(bodyJson: String, query: String? = null): JsonArray {
        val base = apiEndpointOverride ?: "https://g.api.mega.co.nz/cs"
        val sep = if (base.contains('?')) '&' else '?'
        val url = buildString {
            append(base)
            append(sep).append("id=").append(seqNo.getAndIncrement())
            if (!query.isNullOrBlank()) append('&').append(query)
        }
        val req = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()
        return rateLimiter.withRateLimit("g.api.mega.co.nz", 150L) {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("MEGA RPC HTTP ${resp.code}")
                val text = resp.body?.string().orEmpty()
                json.parseToJsonElement(text).jsonArray
            }
        }
    }

    private fun mapMegaError(code: Int): ProviderError = when (code) {
        -2 -> ProviderError.InvalidUrl("Invalid MEGA arguments (-2)")
        -3 -> ProviderError.NetworkError("Temporary MEGA server congestion; retry (-3)")
        -9 -> ProviderError.NotFound("MEGA object not found (-9)")
        -11 -> ProviderError.AccessDenied("MEGA access violation (-11)")
        -15 -> ProviderError.AuthenticationRequired("Invalid or expired MEGA session (-15)")
        -16 -> ProviderError.AccessDenied("MEGA account or link blocked (-16)")
        -17 -> ProviderError.RateLimited(null, "MEGA transfer quota exceeded (-17)")
        else -> ProviderError.NetworkError("MEGA API error code $code")
    }

    internal fun parseMegaUrl(rawUrl: String): ParsedMegaUrl? {
        val uri = UrlValidator.parseHttpUri(rawUrl) ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host !in setOf("mega.nz", "mega.co.nz", "mega.io")) return null

        val path = (uri.path ?: "").trim('/')
        val frag = uri.fragment.orEmpty().trim('/')

        if (path.startsWith("login", ignoreCase = true) || path.startsWith("fm", ignoreCase = true)) {
            return ParsedMegaUrl(handle = "", shareKey = null, isFolder = false, isAccountOnlyUrl = true)
        }

        // Legacy v1 formats: /#!fileId!key or /#F!folderId!key
        if (frag.startsWith("!")) {
            val parts = frag.removePrefix("!").split('!')
            return ParsedMegaUrl(
                handle = parts.getOrNull(0).orEmpty(),
                shareKey = parts.getOrNull(1),
                isFolder = false,
            )
        }
        if (frag.startsWith("F!")) {
            val parts = frag.removePrefix("F!").split('!')
            return ParsedMegaUrl(
                handle = parts.getOrNull(0).orEmpty(),
                shareKey = parts.getOrNull(1),
                isFolder = true,
            )
        }

        val pathSegs = path.split('/').filter { it.isNotEmpty() }
        if (pathSegs.size >= 2 && pathSegs[0] == "file") {
            return ParsedMegaUrl(
                handle = pathSegs[1],
                shareKey = frag.substringBefore('/').ifBlank { null },
                isFolder = false,
            )
        }
        if (pathSegs.size >= 2 && pathSegs[0] == "folder") {
            val fragSegs = frag.split('/').filter { it.isNotEmpty() }
            val key = fragSegs.firstOrNull()
            var selectedFile: String? = null
            var selectedSubfolder: String? = null
            if (fragSegs.size >= 3 && fragSegs[1] == "file") {
                selectedFile = fragSegs[2]
            } else if (fragSegs.size >= 3 && fragSegs[1] == "folder") {
                selectedSubfolder = fragSegs[2]
            }
            return ParsedMegaUrl(
                handle = pathSegs[1],
                shareKey = key,
                isFolder = true,
                selectedSubfolder = selectedSubfolder,
                selectedFile = selectedFile,
            )
        }
        return null
    }

    private fun decomposeFileKey(raw32: ByteArray): DecomposedKey {
        val aesKey = ByteArray(16)
        for (i in 0 until 16) {
            aesKey[i] = (raw32[i].toInt() xor raw32[i + 16].toInt()).toByte()
        }
        val nonceHex = raw32.copyOfRange(16, 24).joinToString("") { "%02x".format(it) }
        val metaMacHex = raw32.copyOfRange(24, 32).joinToString("") { "%02x".format(it) }
        return DecomposedKey(aesKey, nonceHex, metaMacHex)
    }

    private fun decryptAttributesName(attrBase64: String, aesKey: ByteArray): String? {
        val encrypted = runCatching { decodeUrlSafeBase64(attrBase64) }.getOrNull() ?: return null
        if (encrypted.isEmpty() || encrypted.size % 16 != 0) return null
        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(ByteArray(16)))
        }
        val plain = String(cipher.doFinal(encrypted), StandardCharsets.UTF_8).trimEnd('\u0000')
        if (!plain.startsWith("MEGA")) return null
        val rawJson = plain.removePrefix("MEGA")
        val endBrace = rawJson.lastIndexOf('}')
        val jsonBody = if (endBrace > 0) rawJson.substring(0, endBrace + 1) else rawJson
        return runCatching {
            json.parseToJsonElement(jsonBody).jsonObject["n"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun aesEcbDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        return cipher.doFinal(data)
    }

    private fun decodeUrlSafeBase64(value: String): ByteArray {
        val clean = value.trim()
        val rem = clean.length % 4
        val padded = if (rem == 0) clean else clean + "=".repeat(4 - rem)
        return Base64.getUrlDecoder().decode(padded)
    }

    internal data class ParsedMegaUrl(
        val handle: String,
        val shareKey: String?,
        val isFolder: Boolean,
        val selectedSubfolder: String? = null,
        val selectedFile: String? = null,
        val isAccountOnlyUrl: Boolean = false,
    )

    private data class MegaNode(
        val handle: String,
        val parentHandle: String,
        val type: Int,
        val name: String,
        val size: Long?,
        val decryptedKey: ByteArray?,
    )

    private data class DecomposedKey(
        val aesKey: ByteArray,
        val nonceHex: String,
        val metaMacHex: String,
    )
}

@Module
@InstallIn(SingletonComponent::class)
abstract class MegaProviderModule {
    @Binds
    @IntoSet
    abstract fun bindMegaProvider(impl: MegaDownloadProvider): DownloadProvider
}
