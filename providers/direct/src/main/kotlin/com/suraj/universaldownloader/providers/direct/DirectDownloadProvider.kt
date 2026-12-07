package com.suraj.universaldownloader.providers.direct

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.common.UrlValidator
import com.suraj.universaldownloader.core.model.AccessResult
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
import com.suraj.universaldownloader.core.network.ScraperHttpClient
import com.suraj.universaldownloader.core.security.CredentialStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.IOException
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Singleton
class DirectDownloadProvider @Inject constructor(
    @ScraperHttpClient private val httpClient: OkHttpClient,
    private val credentialStore: CredentialStore,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
) : DownloadProvider {

    override val id: ProviderId = ProviderId.DIRECT

    override val descriptor: ProviderDescriptor = ProviderDescriptor(
        id = ProviderId.DIRECT,
        displayName = "Direct HTTP/HTTPS URL",
        status = ProviderCompatibilityStatus.SUPPORTED_AND_TESTED,
        summary = "Direct file URLs with redirects, Content-Disposition filenames, HTTP Range resume, ETag & Last-Modified validation.",
        limitations = listOf(
            "Servers that omit Accept-Ranges or return HTTP 200 to Range requests cannot be resumed and restart cleanly from byte 0.",
        ),
        supportsAlbums = false,
        supportsNestedFolders = false,
        supportsPasswords = false,
        supportsAccountAuth = true,
        supportsRangeResume = true,
    )

    override fun canHandle(url: String): Boolean = UrlValidator.isValidHttpUrl(url)

    override suspend fun validateAccess(url: String): AccessResult = withContext(dispatchers.io) {
        if (!UrlValidator.isValidHttpUrl(url)) {
            return@withContext AccessResult.InvalidUrl("Invalid HTTP/HTTPS URL")
        }
        val headers = credentialStore.getProviderCustomHeaders(ProviderId.DIRECT)
        try {
            probeHeadOrRangeZero(url, headers) { resp ->
                when (resp.code) {
                    in 200..299 -> AccessResult.Accessible
                    401 -> AccessResult.AuthenticationRequired("Server requires HTTP authorization (401)")
                    403 -> AccessResult.Restricted("Access denied by server (HTTP 403)")
                    404, 410 -> AccessResult.Unavailable("Resource not found (HTTP ${resp.code})")
                    else -> AccessResult.Unavailable("Server responded with HTTP ${resp.code}")
                }
            }
        } catch (e: IOException) {
            AccessResult.Unavailable("Network probe failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override suspend fun resolve(url: String, options: ResolveOptions): ProviderResult =
        withContext(dispatchers.io) {
            if (!UrlValidator.isValidHttpUrl(url)) {
                return@withContext ProviderResult.Failure(ProviderError.InvalidUrl("Invalid HTTP/HTTPS URL"))
            }
            val mergedHeaders = credentialStore.getProviderCustomHeaders(ProviderId.DIRECT) + options.customHeaders
            try {
                probeHeadOrRangeZero(url, mergedHeaders) { resp ->
                    val code = resp.code
                    when {
                        code == 401 -> return@probeHeadOrRangeZero ProviderResult.RequiresAuthentication(
                            providerId = ProviderId.DIRECT,
                            originalUrl = url,
                            message = "Authorization header required for $url",
                        )
                        code == 403 -> return@probeHeadOrRangeZero ProviderResult.Failure(
                            ProviderError.AccessDenied("Access denied (HTTP 403)"),
                        )
                        code == 404 || code == 410 -> return@probeHeadOrRangeZero ProviderResult.Failure(
                            ProviderError.NotFound("Resource not found (HTTP $code)"),
                        )
                        code == 429 -> {
                            val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                            return@probeHeadOrRangeZero ProviderResult.Failure(
                                ProviderError.RateLimited(retryAfter, "Rate limited by remote server (HTTP 429)"),
                            )
                        }
                        code !in 200..299 -> return@probeHeadOrRangeZero ProviderResult.Failure(
                            ProviderError.NetworkError("Server returned HTTP $code"),
                        )
                    }

                    val finalUrl = resp.request.url.toString()
                    val dispositionName = FilenameSanitizer.parseContentDispositionFilename(
                        resp.header("Content-Disposition"),
                    )
                    val mimeType = resp.header("Content-Type")?.substringBefore(';')?.trim()
                    val rawName = dispositionName ?: FilenameSanitizer.fileNameFromUrl(finalUrl, fallback = "download")
                    val ext = FilenameSanitizer.extensionOf(rawName).ifEmpty {
                        FilenameSanitizer.extensionForMimeType(mimeType).orEmpty()
                    }
                    val finalName = if (FilenameSanitizer.extensionOf(rawName).isEmpty() && ext.isNotEmpty()) {
                        FilenameSanitizer.sanitizeFileName("$rawName.$ext")
                    } else {
                        FilenameSanitizer.sanitizeFileName(rawName)
                    }

                    val expectedSize = parseProbeSize(resp)
                    val acceptRanges = resp.header("Accept-Ranges")?.lowercase()
                    val supportsRange = when {
                        code == 206 -> true
                        acceptRanges?.contains("bytes") == true -> true
                        acceptRanges?.contains("none") == true -> false
                        else -> true // Probe attempted during download; server 200 fallback handles non-range safely
                    }

                    ProviderResult.SingleFile(
                        ResolvedMediaItem(
                            providerId = ProviderId.DIRECT,
                            originalUrl = url,
                            sourcePageUrl = finalUrl,
                            downloadUrl = finalUrl,
                            filename = finalName,
                            mediaType = MediaType.fromExtensionOrMime(ext, mimeType),
                            mimeType = mimeType ?: FilenameSanitizer.mimeTypeForExtension(ext),
                            expectedSizeBytes = expectedSize,
                            headers = options.customHeaders,
                            supportsRangeResume = supportsRange,
                        ),
                    )
                }
            } catch (e: SocketTimeoutException) {
                ProviderResult.Failure(ProviderError.Timeout("Timed out connecting to server"))
            } catch (e: IOException) {
                logger.w("DirectProvider", "Resolve failed for $url", throwable = e)
                ProviderResult.Failure(ProviderError.NetworkError("Failed to reach URL: ${e.message}"))
            }
        }

    override suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult =
        withContext(dispatchers.io) {
            val targetUrl = item.resolvedDownloadUrl ?: item.originalUrl
            val headers = credentialStore.getProviderCustomHeaders(ProviderId.DIRECT) + item.headers
            try {
                probeHeadOrRangeZero(targetUrl, headers) { resp ->
                    when (resp.code) {
                        in 200..299 -> {
                            val finalUrl = resp.request.url.toString()
                            DownloadResult.Refreshed(
                                downloadUrl = finalUrl,
                                headers = item.headers,
                                expectedSizeBytes = parseProbeSize(resp),
                                eTag = resp.header("ETag")?.trim(),
                                lastModified = resp.header("Last-Modified")?.trim(),
                            )
                        }
                        401 -> DownloadResult.RequiresAuth("Server requires authorization (HTTP 401)")
                        403, 410 -> DownloadResult.Expired("Direct link is no longer accessible (HTTP ${resp.code})")
                        else -> DownloadResult.Failed(ProviderError.NetworkError("Probe returned HTTP ${resp.code}"))
                    }
                }
            } catch (e: SocketTimeoutException) {
                DownloadResult.Failed(ProviderError.Timeout("Timed out probing URL"))
            } catch (e: IOException) {
                DownloadResult.Failed(ProviderError.NetworkError("Network error: ${e.message}"))
            }
        }

    private fun <T> probeHeadOrRangeZero(
        url: String,
        headers: Map<String, String>,
        handler: (Response) -> T,
    ): T {
        val headReq = Request.Builder().url(url).head().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        httpClient.newCall(headReq).execute().use { headResp ->
            if (headResp.code != 405 && headResp.code != 501) {
                return handler(headResp)
            }
        }

        val rangeReq = Request.Builder().url(url).get()
            .header("Range", "bytes=0-0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        httpClient.newCall(rangeReq).execute().use { getResp ->
            return handler(getResp)
        }
    }

    private fun parseProbeSize(resp: Response): Long? {
        if (resp.code == 206) {
            val cr = resp.header("Content-Range")
            val total = cr?.let { Regex("""/(\d+)\s*$""").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            if (total != null && total >= 0L) return total
        }
        return resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DirectProviderModule {
    @Binds
    @IntoSet
    abstract fun bindDirectProvider(impl: DirectDownloadProvider): DownloadProvider
}
