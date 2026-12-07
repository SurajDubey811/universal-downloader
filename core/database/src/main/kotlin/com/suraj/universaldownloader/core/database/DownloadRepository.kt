package com.suraj.universaldownloader.core.database

import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.HistoryEvent
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.VerificationStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class LibraryRecord(
    val id: Long,
    val itemId: String,
    val canonicalUrl: String,
    val providerId: ProviderId,
    val providerFileId: String?,
    val albumId: String?,
    val albumTitle: String?,
    val relativeFolderPath: String,
    val fileName: String,
    val mediaType: com.suraj.universaldownloader.core.model.MediaType,
    val mimeType: String?,
    val sizeBytes: Long?,
    val sha256: String?,
    val providerChecksum: String?,
    val verificationStatus: VerificationStatus,
    val destinationUri: String,
    val downloadedAtMillis: Long,
)

@Singleton
class DownloadRepository @Inject constructor(
    private val dao: DownloadDao,
    private val clock: Clock,
) {
    fun observeAllItems(): Flow<List<DownloadItem>> =
        dao.observeAllItems().map { list -> list.map(DatabaseMappers::toModel) }

    fun observeQueueItems(): Flow<List<DownloadItem>> =
        dao.observeQueueItems().map { list -> list.map(DatabaseMappers::toModel) }

    fun observeCompletedItems(): Flow<List<DownloadItem>> =
        dao.observeCompletedItems().map { list -> list.map(DatabaseMappers::toModel) }

    fun observeLibraryRecords(): Flow<List<LibraryRecord>> =
        dao.observeDownloadedRecords().map { list ->
            list.map { e ->
                LibraryRecord(
                    id = e.id,
                    itemId = e.itemId,
                    canonicalUrl = e.canonicalUrl,
                    providerId = ProviderId.fromId(e.providerId),
                    providerFileId = e.providerFileId,
                    albumId = e.albumId,
                    albumTitle = e.albumTitle,
                    relativeFolderPath = e.relativeFolderPath,
                    fileName = e.fileName,
                    mediaType = runCatching {
                        com.suraj.universaldownloader.core.model.MediaType.valueOf(e.mediaType)
                    }.getOrDefault(com.suraj.universaldownloader.core.model.MediaType.OTHER),
                    mimeType = e.mimeType,
                    sizeBytes = e.sizeBytes,
                    sha256 = e.sha256,
                    providerChecksum = e.providerChecksum,
                    verificationStatus = runCatching { VerificationStatus.valueOf(e.verificationStatus) }
                        .getOrDefault(VerificationStatus.INTEGRITY_UNKNOWN),
                    destinationUri = e.destinationUri,
                    downloadedAtMillis = e.downloadedAtMillis,
                )
            }
        }

    fun observeHistoryEvents(): Flow<List<HistoryEvent>> =
        dao.observeHistoryEvents().map { list -> list.map(DatabaseMappers::toHistoryModel) }

    suspend fun getById(id: String): DownloadItem? =
        dao.getById(id)?.let(DatabaseMappers::toModel)

    suspend fun getNextQueuedBatch(limit: Int): List<DownloadItem> =
        dao.getNextQueuedBatch(limit).map(DatabaseMappers::toModel)

    suspend fun getAutoPausedItems(): List<DownloadItem> =
        dao.getAutoPausedItems().map(DatabaseMappers::toModel)

    suspend fun getRetryableItems(): List<DownloadItem> =
        dao.getRetryableItems().map(DatabaseMappers::toModel)

    suspend fun nextQueueOrder(): Long = dao.getMaxQueueOrder() + 1L

    suspend fun insertItem(item: DownloadItem) {
        dao.insertItem(DatabaseMappers.toEntity(item))
    }

    suspend fun findDuplicateInQueueOrActive(
        canonicalUrl: String,
        providerId: ProviderId,
        providerFileId: String?,
    ): DownloadItem? {
        if (!providerFileId.isNullOrBlank()) {
            dao.findExistingByProviderFile(providerId.id, providerFileId)?.let {
                return DatabaseMappers.toModel(it)
            }
        }
        return dao.findExistingByCanonicalUrl(canonicalUrl)?.let(DatabaseMappers::toModel)
    }

    suspend fun findDuplicateCompletedRecord(
        canonicalUrl: String,
        providerId: ProviderId,
        providerFileId: String?,
        providerChecksum: String? = null,
    ): DownloadedRecordEntity? {
        if (!providerFileId.isNullOrBlank()) {
            dao.findCompletedRecordByProviderFile(providerId.id, providerFileId)?.let { return it }
        }
        if (!providerChecksum.isNullOrBlank()) {
            dao.findCompletedRecordByProviderChecksum(providerChecksum.lowercase())?.let { return it }
        }
        return dao.findCompletedRecordByUrl(canonicalUrl)
    }

    suspend fun findCompletedBySha256(sha256: String): DownloadedRecordEntity? =
        dao.findCompletedRecordBySha256(sha256.lowercase())

    suspend fun transitionState(
        itemId: String,
        targetState: DownloadState,
        resolvedDownloadUrl: String? = null,
        fileName: String? = null,
        mimeType: String? = null,
        expectedSizeBytes: Long? = null,
        downloadedBytes: Long? = null,
        eTag: String? = null,
        lastModified: String? = null,
        supportsRangeResume: Boolean? = null,
        partFilePath: String? = null,
        destinationUri: String? = null,
        computedSha256: String? = null,
        verificationStatus: VerificationStatus? = null,
        retryCount: Int? = null,
        expiresAtEpochMillis: Long? = null,
        pauseReason: String? = null,
        clearPauseReason: Boolean = false,
        errorReason: String? = null,
        clearErrorReason: Boolean = false,
        recordHistoryReason: String? = null,
    ): DownloadItem = DatabaseMappers.toModel(
        dao.transitionState(
            itemId = itemId,
            targetState = targetState,
            nowMillis = clock.nowEpochMillis(),
            resolvedDownloadUrl = resolvedDownloadUrl,
            fileName = fileName,
            mimeType = mimeType,
            expectedSizeBytes = expectedSizeBytes,
            downloadedBytes = downloadedBytes,
            eTag = eTag,
            lastModified = lastModified,
            supportsRangeResume = supportsRangeResume,
            partFilePath = partFilePath,
            destinationUri = destinationUri,
            computedSha256 = computedSha256,
            verificationStatus = verificationStatus,
            retryCount = retryCount,
            expiresAtEpochMillis = expiresAtEpochMillis,
            pauseReason = pauseReason,
            clearPauseReason = clearPauseReason,
            errorReason = errorReason,
            clearErrorReason = clearErrorReason,
            recordHistoryReason = recordHistoryReason,
        ),
    )

    suspend fun updateProgress(
        itemId: String,
        downloadedBytes: Long,
        speedBytesPerSec: Long,
        expectedSizeBytes: Long? = null,
    ) {
        dao.updateProgress(
            itemId = itemId,
            downloadedBytes = downloadedBytes,
            speedBytesPerSec = speedBytesPerSec,
            expectedSizeBytes = expectedSizeBytes,
            updatedAtMillis = clock.nowEpochMillis(),
        )
    }

    suspend fun updateTransferMetadata(
        itemId: String,
        fileName: String? = null,
        mimeType: String? = null,
        expectedSizeBytes: Long? = null,
        downloadedBytes: Long? = null,
        eTag: String? = null,
        lastModified: String? = null,
        supportsRangeResume: Boolean? = null,
        pauseReason: String? = null,
    ) {
        dao.updateTransferMetadata(
            itemId = itemId,
            fileName = fileName,
            mimeType = mimeType,
            expectedSizeBytes = expectedSizeBytes,
            downloadedBytes = downloadedBytes,
            eTag = eTag,
            lastModified = lastModified,
            supportsRangeResume = supportsRangeResume,
            pauseReason = pauseReason,
            updatedAtMillis = clock.nowEpochMillis(),
        )
    }

    suspend fun completeDownloadAtomically(
        itemId: String,
        destinationUri: String,
        finalFileName: String,
        finalSizeBytes: Long,
        computedSha256: String?,
        verificationStatus: VerificationStatus,
    ): DownloadItem = DatabaseMappers.toModel(
        dao.completeDownloadAtomically(
            itemId = itemId,
            destinationUri = destinationUri,
            finalFileName = finalFileName,
            finalSizeBytes = finalSizeBytes,
            computedSha256 = computedSha256,
            verificationStatus = verificationStatus,
            nowMillis = clock.nowEpochMillis(),
        ),
    )

    suspend fun recoverInterruptedOnStartup(): Int =
        dao.recoverInterruptedOnStartup(clock.nowEpochMillis())

    suspend fun swapQueueOrder(firstId: String, secondId: String) {
        dao.swapQueueOrder(firstId, secondId, clock.nowEpochMillis())
    }

    suspend fun clearCompletedQueueEntries() {
        dao.clearCompletedQueueEntries()
    }

    suspend fun deleteLibraryRecord(recordId: Long) {
        dao.deleteDownloadedRecord(recordId)
    }

    suspend fun clearHistory() {
        dao.clearHistory()
    }

    suspend fun deleteItem(itemId: String) {
        dao.deleteItemById(itemId)
    }
}
