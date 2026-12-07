package com.suraj.universaldownloader.core.model

import kotlinx.serialization.Serializable

enum class ProviderId(
    val id: String,
    val displayName: String,
    val defaultFolderName: String,
) {
    DIRECT("direct", "Direct URL", "Direct Downloads"),
    BUNKR("bunkr", "Bunkr", "Bunkr"),
    CYBERDROP("cyberdrop", "Cyberdrop", "Cyberdrop"),
    MEGA("mega", "MEGA", "MEGA"),
    GOFILE("gofile", "GoFile", "GoFile"),
    EROME("erome", "Erome", "Erome"),
    ;

    companion object {
        fun fromId(id: String): ProviderId =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DIRECT
    }
}

enum class ProviderCompatibilityStatus(val label: String) {
    SUPPORTED_AND_TESTED("Supported & tested"),
    SUPPORTED_WITH_LIMITATIONS("Supported with limitations"),
    TEMPORARILY_UNAVAILABLE("Temporarily unavailable"),
    REQUIRES_AUTHENTICATION("Requires authentication"),
    NOT_IMPLEMENTED("Not implemented"),
}

data class ProviderDescriptor(
    val id: ProviderId,
    val displayName: String,
    val status: ProviderCompatibilityStatus,
    val summary: String,
    val limitations: List<String> = emptyList(),
    val supportsAlbums: Boolean = false,
    val supportsNestedFolders: Boolean = false,
    val supportsPasswords: Boolean = false,
    val supportsAccountAuth: Boolean = false,
    val supportsRangeResume: Boolean = true,
)

enum class MediaType {
    IMAGE,
    VIDEO,
    GIF,
    ARCHIVE,
    AUDIO,
    DOCUMENT,
    OTHER,
    ;

    companion object {
        fun fromExtensionOrMime(extension: String, mimeType: String? = null): MediaType {
            val ext = extension.lowercase().removePrefix(".")
            return when {
                ext == "gif" || mimeType.equals("image/gif", ignoreCase = true) -> GIF
                ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "avif") ||
                    mimeType?.startsWith("image/", ignoreCase = true) == true -> IMAGE
                ext in setOf("mp4", "webm", "mkv", "mov", "m4v", "avi", "ts") ||
                    mimeType?.startsWith("video/", ignoreCase = true) == true -> VIDEO
                ext in setOf("mp3", "flac", "wav", "aac", "ogg", "m4a", "opus") ||
                    mimeType?.startsWith("audio/", ignoreCase = true) == true -> AUDIO
                ext in setOf("zip", "rar", "7z", "tar", "gz") -> ARCHIVE
                ext in setOf("pdf", "txt", "md", "csv", "json", "doc", "docx") -> DOCUMENT
                else -> OTHER
            }
        }
    }
}

enum class VerificationStatus(val label: String) {
    CHECKSUM_VERIFIED("Checksum verified"),
    SIZE_VERIFIED("Size verified"),
    TRANSFER_COMPLETED("Transfer completed"),
    INTEGRITY_UNKNOWN("Integrity unknown"),
}

enum class ItemResolutionStatus {
    RESOLVED,
    UNAVAILABLE,
    MAINTENANCE,
    FAILED,
}

@Serializable
sealed interface ContentTransformSpec {
    @Serializable
    data object None : ContentTransformSpec

    @Serializable
    data class MegaAesCtr(
        val keyBase64: String,
        val ivHex: String,
        val expectedMetaMacHex: String? = null,
    ) : ContentTransformSpec
}

data class ResolveOptions(
    val password: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
    val pageSize: Int = 100,
)

data class ResolvedMediaItem(
    val providerId: ProviderId,
    val providerFileId: String? = null,
    val originalUrl: String,
    val sourcePageUrl: String? = null,
    val downloadUrl: String?,
    val filename: String,
    val relativeFolderPath: String = "",
    val mediaType: MediaType,
    val mimeType: String? = null,
    val expectedSizeBytes: Long? = null,
    val thumbnailUrl: String? = null,
    val expectedChecksum: String? = null,
    val checksumAlgorithm: String? = null, // e.g., "SHA-256", "MD5", "MEGA-MAC"
    val headers: Map<String, String> = emptyMap(),
    val expiresAtEpochMillis: Long? = null,
    val supportsRangeResume: Boolean = true,
    val contentTransform: ContentTransformSpec = ContentTransformSpec.None,
    val resolutionStatus: ItemResolutionStatus = ItemResolutionStatus.RESOLVED,
    val errorReason: String? = null,
)

data class AlbumPartialFailure(
    val sourceUrl: String,
    val label: String,
    val reason: String,
)

data class AlbumPreview(
    val previewId: String,
    val albumId: String,
    val providerId: ProviderId,
    val title: String,
    val sourceUrl: String,
    val entries: List<ResolvedMediaItem>,
    val partialFailures: List<AlbumPartialFailure> = emptyList(),
    val hasMorePages: Boolean = false,
    val nextCursor: String? = null,
    val totalEstimatedBytes: Long? = null,
    val isNestedTree: Boolean = false,
)

sealed class ProviderError(open val message: String, open val recoverable: Boolean = true) {
    data class InvalidUrl(override val message: String) : ProviderError(message, recoverable = false)
    data class NetworkError(override val message: String, val causeMessage: String? = null) : ProviderError(message, recoverable = true)
    data class Timeout(override val message: String) : ProviderError(message, recoverable = true)
    data class RateLimited(val retryAfterSeconds: Long? = null, override val message: String) : ProviderError(message, recoverable = true)
    data class NotFound(override val message: String) : ProviderError(message, recoverable = false)
    data class ServerMaintenance(override val message: String) : ProviderError(message, recoverable = true)
    data class ChallengeRequired(override val message: String) : ProviderError(message, recoverable = false)
    data class AccessDenied(override val message: String) : ProviderError(message, recoverable = false)
    data class PasswordRequired(override val message: String) : ProviderError(message, recoverable = true)
    data class WrongPassword(override val message: String) : ProviderError(message, recoverable = true)
    data class AuthenticationRequired(override val message: String) : ProviderError(message, recoverable = true)
    data class RequiresOfficialSdk(override val message: String) : ProviderError(message, recoverable = false)
    data class ParseError(override val message: String) : ProviderError(message, recoverable = false)
    data class Unsupported(override val message: String) : ProviderError(message, recoverable = false)
}

sealed class ProviderResult {
    data class SingleFile(val item: ResolvedMediaItem) : ProviderResult()
    data class Collection(val preview: AlbumPreview) : ProviderResult()
    data class RequiresPassword(
        val providerId: ProviderId,
        val originalUrl: String,
        val message: String,
    ) : ProviderResult()
    data class RequiresAuthentication(
        val providerId: ProviderId,
        val originalUrl: String,
        val message: String,
    ) : ProviderResult()
    data class Failure(val error: ProviderError) : ProviderResult()
}

sealed class AccessResult {
    data object Accessible : AccessResult()
    data class PasswordRequired(val message: String) : AccessResult()
    data class AuthenticationRequired(val message: String) : AccessResult()
    data class Restricted(val message: String) : AccessResult()
    data class Unavailable(val reason: String) : AccessResult()
    data class InvalidUrl(val reason: String) : AccessResult()
}

sealed class DownloadResult {
    data class Refreshed(
        val downloadUrl: String,
        val headers: Map<String, String> = emptyMap(),
        val expectedSizeBytes: Long? = null,
        val eTag: String? = null,
        val lastModified: String? = null,
        val expiresAtEpochMillis: Long? = null,
    ) : DownloadResult()

    data class Unchanged(
        val downloadUrl: String,
        val headers: Map<String, String> = emptyMap(),
    ) : DownloadResult()

    data class RequiresAuth(val message: String) : DownloadResult()
    data class Expired(val message: String) : DownloadResult()
    data class Failed(val error: ProviderError) : DownloadResult()
}

interface DownloadProvider {
    val id: ProviderId
    val descriptor: ProviderDescriptor
    fun canHandle(url: String): Boolean
    suspend fun validateAccess(url: String): AccessResult
    suspend fun resolve(url: String, options: ResolveOptions = ResolveOptions()): ProviderResult
    suspend fun resolvePage(
        url: String,
        cursor: String,
        options: ResolveOptions = ResolveOptions(),
    ): ProviderResult = ProviderResult.Failure(
        ProviderError.Unsupported("Pagination is not supported by ${id.displayName}"),
    )
    suspend fun refreshDownloadUrl(item: DownloadItem): DownloadResult
}
