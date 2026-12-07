package com.suraj.universaldownloader.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.suraj.universaldownloader.core.model.ContentTransformSpec
import com.suraj.universaldownloader.core.model.DiagnosticLogEntry
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.HistoryEvent
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.VerificationStatus
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(
    tableName = "download_items",
    indices = [
        Index(value = ["state", "queueOrder"]),
        Index(value = ["canonicalUrl"]),
        Index(value = ["providerId", "providerFileId"]),
    ],
)
data class DownloadItemEntity(
    @PrimaryKey val id: String,
    val providerId: String,
    val providerFileId: String?,
    val albumId: String?,
    val albumTitle: String?,
    val relativeFolderPath: String,
    val originalUrl: String,
    val canonicalUrl: String,
    val sourcePageUrl: String?,
    val resolvedDownloadUrl: String?,
    val fileName: String,
    val mediaType: String,
    val mimeType: String?,
    val thumbnailUrl: String?,
    val expectedSizeBytes: Long?,
    val downloadedBytes: Long,
    val speedBytesPerSec: Long,
    val state: String,
    val verificationStatus: String,
    val expectedChecksum: String?,
    val checksumAlgorithm: String?,
    val computedSha256: String?,
    val eTag: String?,
    val lastModified: String?,
    val supportsRangeResume: Boolean?,
    val headersJson: String,
    val contentTransformJson: String,
    val destinationRootUri: String?,
    val destinationUri: String?,
    val partFilePath: String?,
    val queueOrder: Long,
    val retryCount: Int,
    val maxRetries: Int,
    val expiresAtEpochMillis: Long?,
    val pauseReason: String?,
    val errorReason: String?,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val completedAtMillis: Long?,
)

@Entity(
    tableName = "downloaded_records",
    indices = [
        Index(value = ["canonicalUrl"]),
        Index(value = ["providerId", "providerFileId"]),
        Index(value = ["sha256"]),
        Index(value = ["providerChecksum"]),
    ],
)
data class DownloadedRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val itemId: String,
    val canonicalUrl: String,
    val providerId: String,
    val providerFileId: String?,
    val albumId: String?,
    val albumTitle: String?,
    val relativeFolderPath: String,
    val fileName: String,
    val mediaType: String,
    val mimeType: String?,
    val sizeBytes: Long?,
    val sha256: String?,
    val providerChecksum: String?,
    val verificationStatus: String,
    val destinationUri: String,
    val downloadedAtMillis: Long,
)

@Entity(
    tableName = "history_events",
    indices = [Index(value = ["timestampMillis"])],
)
data class HistoryEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val itemId: String,
    val providerId: String,
    val fileName: String,
    val originalUrl: String,
    val finalState: String,
    val verificationStatus: String,
    val sizeBytes: Long?,
    val reason: String?,
    val timestampMillis: Long,
)

@Entity(
    tableName = "diagnostic_logs",
    indices = [Index(value = ["timestampMillis"])],
)
data class DiagnosticLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMillis: Long,
    val level: String,
    val tag: String,
    val message: String,
    val source: String?,
)

@Entity(tableName = "album_previews")
data class AlbumPreviewEntity(
    @PrimaryKey val previewId: String,
    val albumId: String,
    val providerId: String,
    val title: String,
    val sourceUrl: String,
    val hasMorePages: Boolean,
    val nextCursor: String?,
    val totalEstimatedBytes: Long?,
    val isNestedTree: Boolean,
    val createdAtMillis: Long,
)

@Entity(
    tableName = "album_entries",
    indices = [Index(value = ["previewId", "ordinal"])],
)
data class AlbumEntryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val previewId: String,
    val ordinal: Int,
    val providerId: String,
    val providerFileId: String?,
    val originalUrl: String,
    val sourcePageUrl: String?,
    val downloadUrl: String?,
    val filename: String,
    val relativeFolderPath: String,
    val mediaType: String,
    val mimeType: String?,
    val expectedSizeBytes: Long?,
    val thumbnailUrl: String?,
    val expectedChecksum: String?,
    val checksumAlgorithm: String?,
    val headersJson: String,
    val contentTransformJson: String,
    val supportsRangeResume: Boolean,
    val expiresAtEpochMillis: Long?,
    val resolutionStatus: String,
    val errorReason: String?,
    val selected: Boolean,
)

internal object DatabaseMappers {
    private val json = Json { ignoreUnknownKeys = true }
    private val sensitiveHeaderNames = setOf("authorization", "cookie", "set-cookie", "proxy-authorization", "x-api-key", "x-website-token")

    fun sanitizeHeadersForPersistence(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.lowercase() !in sensitiveHeaderNames }

    fun toEntity(item: DownloadItem): DownloadItemEntity = DownloadItemEntity(
        id = item.id,
        providerId = item.providerId.id,
        providerFileId = item.providerFileId,
        albumId = item.albumId,
        albumTitle = item.albumTitle,
        relativeFolderPath = item.relativeFolderPath,
        originalUrl = item.originalUrl,
        canonicalUrl = item.canonicalUrl,
        sourcePageUrl = item.sourcePageUrl,
        resolvedDownloadUrl = item.resolvedDownloadUrl,
        fileName = item.fileName,
        mediaType = item.mediaType.name,
        mimeType = item.mimeType,
        thumbnailUrl = item.thumbnailUrl,
        expectedSizeBytes = item.expectedSizeBytes,
        downloadedBytes = item.downloadedBytes,
        speedBytesPerSec = item.speedBytesPerSec,
        state = item.state.name,
        verificationStatus = item.verificationStatus.name,
        expectedChecksum = item.expectedChecksum,
        checksumAlgorithm = item.checksumAlgorithm,
        computedSha256 = item.computedSha256,
        eTag = item.eTag,
        lastModified = item.lastModified,
        supportsRangeResume = item.supportsRangeResume,
        headersJson = json.encodeToString(sanitizeHeadersForPersistence(item.headers)),
        contentTransformJson = json.encodeToString(item.contentTransform),
        destinationRootUri = item.destinationRootUri,
        destinationUri = item.destinationUri,
        partFilePath = item.partFilePath,
        queueOrder = item.queueOrder,
        retryCount = item.retryCount,
        maxRetries = item.maxRetries,
        expiresAtEpochMillis = item.expiresAtEpochMillis,
        pauseReason = item.pauseReason,
        errorReason = item.errorReason,
        createdAtMillis = item.createdAtMillis,
        updatedAtMillis = item.updatedAtMillis,
        completedAtMillis = item.completedAtMillis,
    )

    fun toModel(entity: DownloadItemEntity): DownloadItem = DownloadItem(
        id = entity.id,
        providerId = ProviderId.fromId(entity.providerId),
        providerFileId = entity.providerFileId,
        albumId = entity.albumId,
        albumTitle = entity.albumTitle,
        relativeFolderPath = entity.relativeFolderPath,
        originalUrl = entity.originalUrl,
        canonicalUrl = entity.canonicalUrl,
        sourcePageUrl = entity.sourcePageUrl,
        resolvedDownloadUrl = entity.resolvedDownloadUrl,
        fileName = entity.fileName,
        mediaType = runCatching { MediaType.valueOf(entity.mediaType) }.getOrDefault(MediaType.OTHER),
        mimeType = entity.mimeType,
        thumbnailUrl = entity.thumbnailUrl,
        expectedSizeBytes = entity.expectedSizeBytes,
        downloadedBytes = entity.downloadedBytes,
        speedBytesPerSec = entity.speedBytesPerSec,
        state = runCatching { DownloadState.valueOf(entity.state) }.getOrDefault(DownloadState.PENDING),
        verificationStatus = runCatching { VerificationStatus.valueOf(entity.verificationStatus) }
            .getOrDefault(VerificationStatus.INTEGRITY_UNKNOWN),
        expectedChecksum = entity.expectedChecksum,
        checksumAlgorithm = entity.checksumAlgorithm,
        computedSha256 = entity.computedSha256,
        eTag = entity.eTag,
        lastModified = entity.lastModified,
        supportsRangeResume = entity.supportsRangeResume,
        headers = runCatching { json.decodeFromString<Map<String, String>>(entity.headersJson) }
            .getOrDefault(emptyMap()),
        contentTransform = runCatching { json.decodeFromString<ContentTransformSpec>(entity.contentTransformJson) }
            .getOrDefault(ContentTransformSpec.None),
        destinationRootUri = entity.destinationRootUri,
        destinationUri = entity.destinationUri,
        partFilePath = entity.partFilePath,
        queueOrder = entity.queueOrder,
        retryCount = entity.retryCount,
        maxRetries = entity.maxRetries,
        expiresAtEpochMillis = entity.expiresAtEpochMillis,
        pauseReason = entity.pauseReason,
        errorReason = entity.errorReason,
        createdAtMillis = entity.createdAtMillis,
        updatedAtMillis = entity.updatedAtMillis,
        completedAtMillis = entity.completedAtMillis,
    )

    fun toHistoryModel(entity: HistoryEventEntity): HistoryEvent = HistoryEvent(
        id = entity.id,
        itemId = entity.itemId,
        providerId = ProviderId.fromId(entity.providerId),
        fileName = entity.fileName,
        originalUrl = entity.originalUrl,
        finalState = runCatching { DownloadState.valueOf(entity.finalState) }.getOrDefault(DownloadState.FAILED),
        verificationStatus = runCatching { VerificationStatus.valueOf(entity.verificationStatus) }
            .getOrDefault(VerificationStatus.INTEGRITY_UNKNOWN),
        sizeBytes = entity.sizeBytes,
        reason = entity.reason,
        timestampMillis = entity.timestampMillis,
    )

    fun toLogModel(entity: DiagnosticLogEntity): DiagnosticLogEntry = DiagnosticLogEntry(
        id = entity.id,
        timestampMillis = entity.timestampMillis,
        level = entity.level,
        tag = entity.tag,
        message = entity.message,
        source = entity.source,
    )
}
