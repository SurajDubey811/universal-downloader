package com.suraj.universaldownloader.core.model

enum class DuplicatePolicy(val label: String) {
    SKIP("Skip if already downloaded"),
    RENAME("Keep both (auto-rename)"),
    REPLACE("Replace existing file"),
}

enum class OrganisationScheme(val label: String) {
    PROVIDER_AND_ALBUM("Provider / Album or Folder"),
    PROVIDER_ONLY("Provider folder only"),
    DATE_BASED("YYYY-MM by date"),
    FLAT("Flat inside destination root"),
}

data class DownloadItem(
    val id: String,
    val providerId: ProviderId,
    val providerFileId: String? = null,
    val albumId: String? = null,
    val albumTitle: String? = null,
    val relativeFolderPath: String = "",
    val originalUrl: String,
    val canonicalUrl: String,
    val sourcePageUrl: String? = null,
    val resolvedDownloadUrl: String? = null,
    val fileName: String,
    val mediaType: MediaType,
    val mimeType: String? = null,
    val thumbnailUrl: String? = null,
    val expectedSizeBytes: Long? = null,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val state: DownloadState = DownloadState.PENDING,
    val verificationStatus: VerificationStatus = VerificationStatus.INTEGRITY_UNKNOWN,
    val expectedChecksum: String? = null,
    val checksumAlgorithm: String? = null,
    val computedSha256: String? = null,
    val eTag: String? = null,
    val lastModified: String? = null,
    val supportsRangeResume: Boolean? = null,
    val headers: Map<String, String> = emptyMap(),
    val contentTransform: ContentTransformSpec = ContentTransformSpec.None,
    val destinationRootUri: String? = null,
    val destinationUri: String? = null,
    val partFilePath: String? = null,
    val queueOrder: Long = 0L,
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val expiresAtEpochMillis: Long? = null,
    val pauseReason: String? = null,
    val errorReason: String? = null,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val completedAtMillis: Long? = null,
)

data class AppSettings(
    val destinationTreeUri: String? = null,
    val destinationLabel: String = "App Downloads folder (select SAF folder in Settings)",
    val wifiOnly: Boolean = false,
    val allowMobileData: Boolean = true,
    val maxConcurrentDownloads: Int = 1,
    val maxRetries: Int = 3,
    val scheduleEnabled: Boolean = false,
    val scheduleStartHour: Int = 0,
    val scheduleEndHour: Int = 6,
    val pauseOnLowBattery: Boolean = true,
    val minFreeSpaceMb: Long = 256L,
    val organisationScheme: OrganisationScheme = OrganisationScheme.PROVIDER_AND_ALBUM,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.RENAME,
    val notificationsEnabled: Boolean = true,
    val customUserAgent: String = DEFAULT_BROWSER_USER_AGENT,
    val gofileWebsiteTokenSalt: String = DEFAULT_GOFILE_SALT,
) {
    companion object {
        const val DEFAULT_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val DEFAULT_GOFILE_SALT = "12af056dacea0b"
    }
}

data class HistoryEvent(
    val id: Long = 0L,
    val itemId: String,
    val providerId: ProviderId,
    val fileName: String,
    val originalUrl: String,
    val finalState: DownloadState,
    val verificationStatus: VerificationStatus,
    val sizeBytes: Long?,
    val reason: String?,
    val timestampMillis: Long,
)

data class DiagnosticLogEntry(
    val id: Long = 0L,
    val timestampMillis: Long,
    val level: String,
    val tag: String,
    val message: String,
    val source: String?,
)
