package com.suraj.universaldownloader.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.DownloadStateMachine
import com.suraj.universaldownloader.core.model.VerificationStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

    @Query("SELECT * FROM download_items ORDER BY queueOrder ASC, createdAtMillis ASC")
    fun observeAllItems(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE state IN ('PENDING', 'RESOLVING', 'READY', 'DOWNLOADING', 'PAUSED', 'VERIFYING', 'FAILED', 'AMBIGUOUS') ORDER BY queueOrder ASC, createdAtMillis ASC")
    fun observeQueueItems(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE state = 'COMPLETED' ORDER BY completedAtMillis DESC")
    fun observeCompletedItems(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE id = :id")
    suspend fun getById(id: String): DownloadItemEntity?

    @Query("SELECT * FROM download_items WHERE state IN ('PENDING', 'RESOLVING', 'READY') ORDER BY queueOrder ASC, createdAtMillis ASC LIMIT :limit")
    suspend fun getNextQueuedBatch(limit: Int): List<DownloadItemEntity>

    @Query("SELECT * FROM download_items WHERE state = 'PAUSED' AND pauseReason IS NOT NULL ORDER BY queueOrder ASC")
    suspend fun getAutoPausedItems(): List<DownloadItemEntity>

    @Query("SELECT * FROM download_items WHERE state IN ('FAILED', 'AMBIGUOUS') ORDER BY queueOrder ASC")
    suspend fun getRetryableItems(): List<DownloadItemEntity>

    @Query("SELECT * FROM download_items WHERE state IN ('DOWNLOADING', 'RESOLVING', 'VERIFYING')")
    suspend fun getInterruptedActiveItems(): List<DownloadItemEntity>

    @Query("SELECT COALESCE(MAX(queueOrder), 0) FROM download_items")
    suspend fun getMaxQueueOrder(): Long

    @Query("SELECT * FROM download_items WHERE canonicalUrl = :canonicalUrl AND state IN ('PENDING', 'RESOLVING', 'READY', 'DOWNLOADING', 'PAUSED', 'VERIFYING') LIMIT 1")
    suspend fun findExistingByCanonicalUrl(canonicalUrl: String): DownloadItemEntity?

    @Query("SELECT * FROM download_items WHERE providerId = :providerId AND providerFileId = :providerFileId AND state IN ('PENDING', 'RESOLVING', 'READY', 'DOWNLOADING', 'PAUSED', 'VERIFYING') LIMIT 1")
    suspend fun findExistingByProviderFile(providerId: String, providerFileId: String): DownloadItemEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertItem(item: DownloadItemEntity)

    @Update
    suspend fun updateItem(item: DownloadItemEntity)

    @Query("UPDATE download_items SET downloadedBytes = :downloadedBytes, speedBytesPerSec = :speedBytesPerSec, expectedSizeBytes = COALESCE(:expectedSizeBytes, expectedSizeBytes), updatedAtMillis = :updatedAtMillis WHERE id = :itemId")
    suspend fun updateProgress(
        itemId: String,
        downloadedBytes: Long,
        speedBytesPerSec: Long,
        expectedSizeBytes: Long?,
        updatedAtMillis: Long,
    )

    @Query(
        """
        UPDATE download_items SET
            fileName = COALESCE(:fileName, fileName),
            mimeType = COALESCE(:mimeType, mimeType),
            expectedSizeBytes = COALESCE(:expectedSizeBytes, expectedSizeBytes),
            downloadedBytes = COALESCE(:downloadedBytes, downloadedBytes),
            eTag = COALESCE(:eTag, eTag),
            lastModified = COALESCE(:lastModified, lastModified),
            supportsRangeResume = COALESCE(:supportsRangeResume, supportsRangeResume),
            pauseReason = :pauseReason,
            updatedAtMillis = :updatedAtMillis
        WHERE id = :itemId
        """,
    )
    suspend fun updateTransferMetadata(
        itemId: String,
        fileName: String?,
        mimeType: String?,
        expectedSizeBytes: Long?,
        downloadedBytes: Long?,
        eTag: String?,
        lastModified: String?,
        supportsRangeResume: Boolean?,
        pauseReason: String?,
        updatedAtMillis: Long,
    )

    @Query("UPDATE download_items SET queueOrder = :newOrder, updatedAtMillis = :updatedAtMillis WHERE id = :itemId")
    suspend fun updateQueueOrder(itemId: String, newOrder: Long, updatedAtMillis: Long)

    @Query("DELETE FROM download_items WHERE id = :itemId")
    suspend fun deleteItemById(itemId: String)

    @Query("DELETE FROM download_items WHERE state = 'COMPLETED'")
    suspend fun clearCompletedQueueEntries()

    @Insert
    suspend fun insertDownloadedRecord(record: DownloadedRecordEntity): Long

    @Query("SELECT * FROM downloaded_records ORDER BY downloadedAtMillis DESC")
    fun observeDownloadedRecords(): Flow<List<DownloadedRecordEntity>>

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM downloaded_records")
    fun observeTotalDownloadedBytes(): Flow<Long>

    @Query("SELECT * FROM downloaded_records WHERE canonicalUrl = :canonicalUrl LIMIT 1")
    suspend fun findCompletedRecordByUrl(canonicalUrl: String): DownloadedRecordEntity?

    @Query("SELECT * FROM downloaded_records WHERE providerId = :providerId AND providerFileId = :providerFileId LIMIT 1")
    suspend fun findCompletedRecordByProviderFile(providerId: String, providerFileId: String): DownloadedRecordEntity?

    @Query("SELECT * FROM downloaded_records WHERE sha256 = :sha256 LIMIT 1")
    suspend fun findCompletedRecordBySha256(sha256: String): DownloadedRecordEntity?

    @Query("SELECT * FROM downloaded_records WHERE providerChecksum = :checksum LIMIT 1")
    suspend fun findCompletedRecordByProviderChecksum(checksum: String): DownloadedRecordEntity?

    @Query("DELETE FROM downloaded_records WHERE id = :recordId")
    suspend fun deleteDownloadedRecord(recordId: Long)

    @Query("DELETE FROM downloaded_records WHERE id IN (:recordIds)")
    suspend fun deleteDownloadedRecords(recordIds: List<Long>)

    @Insert
    suspend fun insertHistoryEvent(event: HistoryEventEntity): Long

    @Query("SELECT * FROM history_events ORDER BY timestampMillis DESC LIMIT 500")
    fun observeHistoryEvents(): Flow<List<HistoryEventEntity>>

    @Query("DELETE FROM history_events WHERE id NOT IN (SELECT id FROM history_events ORDER BY timestampMillis DESC, id DESC LIMIT 500)")
    suspend fun trimHistoryEvents()

    @Query("DELETE FROM history_events")
    suspend fun clearHistory()

    @Insert
    suspend fun insertLog(entry: DiagnosticLogEntity): Long

    @Query("SELECT * FROM diagnostic_logs ORDER BY timestampMillis DESC LIMIT 500")
    fun observeLogs(): Flow<List<DiagnosticLogEntity>>

    @Query("DELETE FROM diagnostic_logs WHERE id NOT IN (SELECT id FROM diagnostic_logs ORDER BY timestampMillis DESC LIMIT :keepCount)")
    suspend fun trimLogs(keepCount: Int = 500)

    @Transaction
    suspend fun transitionState(
        itemId: String,
        targetState: DownloadState,
        nowMillis: Long,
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
    ): DownloadItemEntity {
        val current = getById(itemId)
            ?: throw IllegalStateException("Download item $itemId not found")
        val currentState = DownloadState.valueOf(current.state)
        DownloadStateMachine.requireTransition(currentState, targetState, recordHistoryReason ?: errorReason)

        val updated = current.copy(
            state = targetState.name,
            resolvedDownloadUrl = resolvedDownloadUrl ?: current.resolvedDownloadUrl,
            fileName = fileName ?: current.fileName,
            mimeType = mimeType ?: current.mimeType,
            expectedSizeBytes = expectedSizeBytes ?: current.expectedSizeBytes,
            downloadedBytes = downloadedBytes ?: current.downloadedBytes,
            speedBytesPerSec = if (targetState == DownloadState.DOWNLOADING) current.speedBytesPerSec else 0L,
            eTag = eTag ?: current.eTag,
            lastModified = lastModified ?: current.lastModified,
            supportsRangeResume = supportsRangeResume ?: current.supportsRangeResume,
            partFilePath = partFilePath ?: current.partFilePath,
            destinationUri = destinationUri ?: current.destinationUri,
            computedSha256 = computedSha256 ?: current.computedSha256,
            verificationStatus = verificationStatus?.name ?: current.verificationStatus,
            retryCount = retryCount ?: current.retryCount,
            expiresAtEpochMillis = expiresAtEpochMillis ?: current.expiresAtEpochMillis,
            pauseReason = if (clearPauseReason) null else (pauseReason ?: current.pauseReason),
            errorReason = if (clearErrorReason) null else (errorReason ?: current.errorReason),
            updatedAtMillis = nowMillis,
            completedAtMillis = if (targetState == DownloadState.COMPLETED) nowMillis else current.completedAtMillis,
        )
        updateItem(updated)

        if (targetState in setOf(
                DownloadState.COMPLETED,
                DownloadState.FAILED,
                DownloadState.CANCELLED,
                DownloadState.AMBIGUOUS,
            )
        ) {
            insertHistoryEvent(
                HistoryEventEntity(
                    itemId = updated.id,
                    providerId = updated.providerId,
                    fileName = updated.fileName,
                    originalUrl = updated.originalUrl,
                    finalState = targetState.name,
                    verificationStatus = updated.verificationStatus,
                    sizeBytes = updated.expectedSizeBytes ?: updated.downloadedBytes.takeIf { it > 0 },
                    reason = recordHistoryReason ?: updated.errorReason ?: updated.pauseReason,
                    timestampMillis = nowMillis,
                ),
            )
            trimHistoryEvents()
        }
        return updated
    }

    @Transaction
    suspend fun completeDownloadAtomically(
        itemId: String,
        destinationUri: String,
        finalFileName: String,
        finalSizeBytes: Long,
        computedSha256: String?,
        verificationStatus: VerificationStatus,
        nowMillis: Long,
    ): DownloadItemEntity {
        val completed = transitionState(
            itemId = itemId,
            targetState = DownloadState.COMPLETED,
            nowMillis = nowMillis,
            fileName = finalFileName,
            expectedSizeBytes = finalSizeBytes,
            downloadedBytes = finalSizeBytes,
            destinationUri = destinationUri,
            computedSha256 = computedSha256,
            verificationStatus = verificationStatus,
            clearPauseReason = true,
            clearErrorReason = true,
            recordHistoryReason = verificationStatus.label,
        )
        insertDownloadedRecord(
            DownloadedRecordEntity(
                itemId = completed.id,
                canonicalUrl = completed.canonicalUrl,
                providerId = completed.providerId,
                providerFileId = completed.providerFileId,
                albumId = completed.albumId,
                albumTitle = completed.albumTitle,
                relativeFolderPath = completed.relativeFolderPath,
                fileName = completed.fileName,
                mediaType = completed.mediaType,
                mimeType = completed.mimeType,
                sizeBytes = finalSizeBytes,
                sha256 = computedSha256,
                providerChecksum = completed.expectedChecksum,
                verificationStatus = verificationStatus.name,
                destinationUri = destinationUri,
                downloadedAtMillis = nowMillis,
            ),
        )
        return completed
    }

    @Transaction
    suspend fun recoverInterruptedOnStartup(nowMillis: Long): Int {
        val interrupted = getInterruptedActiveItems()
        var count = 0
        for (item in interrupted) {
            val currentState = DownloadState.valueOf(item.state)
            val target = when (currentState) {
                DownloadState.DOWNLOADING, DownloadState.VERIFYING -> DownloadState.AMBIGUOUS
                DownloadState.RESOLVING -> DownloadState.READY
                else -> continue
            }
            val reason = if (target == DownloadState.AMBIGUOUS) {
                "Interrupted during transfer (process death or reboot); awaiting safe verification"
            } else {
                "Resolution interrupted; ready to resume"
            }
            transitionState(
                itemId = item.id,
                targetState = target,
                nowMillis = nowMillis,
                pauseReason = reason,
                recordHistoryReason = reason,
            )
            count++
        }
        return count
    }

    @Transaction
    suspend fun swapQueueOrder(firstId: String, secondId: String, nowMillis: Long) {
        val first = getById(firstId) ?: return
        val second = getById(secondId) ?: return
        updateQueueOrder(first.id, second.queueOrder, nowMillis)
        updateQueueOrder(second.id, first.queueOrder, nowMillis)
    }
}
