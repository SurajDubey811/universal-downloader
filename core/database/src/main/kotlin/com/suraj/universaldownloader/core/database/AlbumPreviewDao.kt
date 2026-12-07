package com.suraj.universaldownloader.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.model.AlbumPreview
import com.suraj.universaldownloader.core.model.ContentTransformSpec
import com.suraj.universaldownloader.core.model.ItemResolutionStatus
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.ResolvedMediaItem
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Dao
interface AlbumPreviewDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPreview(preview: AlbumPreviewEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntries(entries: List<AlbumEntryEntity>)

    @Query("DELETE FROM album_entries WHERE previewId = :previewId")
    suspend fun deleteEntriesForPreview(previewId: String)

    @Query("SELECT * FROM album_previews WHERE previewId = :previewId")
    fun observePreview(previewId: String): Flow<AlbumPreviewEntity?>

    @Query("SELECT * FROM album_entries WHERE previewId = :previewId ORDER BY ordinal ASC")
    fun observeEntries(previewId: String): Flow<List<AlbumEntryEntity>>

    @Query("SELECT COUNT(*) FROM album_entries WHERE previewId = :previewId")
    suspend fun countEntries(previewId: String): Int

    @Query("SELECT * FROM album_entries WHERE previewId = :previewId AND selected = 1 ORDER BY ordinal ASC")
    suspend fun getSelectedEntries(previewId: String): List<AlbumEntryEntity>

    @Query("UPDATE album_entries SET selected = :selected WHERE id = :entryId")
    suspend fun setEntrySelected(entryId: Long, selected: Boolean)

    @Query("UPDATE album_entries SET selected = :selected WHERE previewId = :previewId AND resolutionStatus = 'RESOLVED'")
    suspend fun setAllResolvedSelected(previewId: String, selected: Boolean)

    @Transaction
    suspend fun replacePreview(preview: AlbumPreviewEntity, entries: List<AlbumEntryEntity>) {
        upsertPreview(preview)
        deleteEntriesForPreview(preview.previewId)
        insertEntries(entries)
    }

    @Transaction
    suspend fun appendPreviewPage(
        preview: AlbumPreviewEntity,
        newEntries: List<AlbumEntryEntity>,
    ) {
        upsertPreview(preview)
        insertEntries(newEntries)
    }
}

data class PersistedAlbumEntry(
    val rowId: Long,
    val ordinal: Int,
    val item: ResolvedMediaItem,
    val selected: Boolean,
)

data class PersistedAlbumPreview(
    val previewId: String,
    val albumId: String,
    val providerId: ProviderId,
    val title: String,
    val sourceUrl: String,
    val hasMorePages: Boolean,
    val nextCursor: String?,
    val totalEstimatedBytes: Long?,
    val isNestedTree: Boolean,
    val entries: List<PersistedAlbumEntry>,
)

@Singleton
class AlbumPreviewStore @Inject constructor(
    private val dao: AlbumPreviewDao,
    private val clock: Clock,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun observePreview(previewId: String): Flow<PersistedAlbumPreview?> =
        combine(dao.observePreview(previewId), dao.observeEntries(previewId)) { preview, entries ->
            if (preview == null) return@combine null
            PersistedAlbumPreview(
                previewId = preview.previewId,
                albumId = preview.albumId,
                providerId = ProviderId.fromId(preview.providerId),
                title = preview.title,
                sourceUrl = preview.sourceUrl,
                hasMorePages = preview.hasMorePages,
                nextCursor = preview.nextCursor,
                totalEstimatedBytes = preview.totalEstimatedBytes,
                isNestedTree = preview.isNestedTree,
                entries = entries.map { it.toPersistedEntry() },
            )
        }

    suspend fun savePreview(preview: AlbumPreview) {
        val entity = preview.toEntity(clock.nowEpochMillis())
        val entryEntities = preview.entries.mapIndexed { index, item ->
            item.toEntity(preview.previewId, ordinal = index)
        }
        dao.replacePreview(entity, entryEntities)
    }

    suspend fun appendPage(preview: AlbumPreview, nextPageEntries: List<ResolvedMediaItem>) {
        val baseOrdinal = dao.countEntries(preview.previewId)
        val entity = preview.toEntity(clock.nowEpochMillis())
        val entryEntities = nextPageEntries.mapIndexed { offset, item ->
            item.toEntity(preview.previewId, ordinal = baseOrdinal + offset)
        }
        dao.appendPreviewPage(entity, entryEntities)
    }

    suspend fun setSelected(entryRowId: Long, selected: Boolean) {
        dao.setEntrySelected(entryRowId, selected)
    }

    suspend fun setAllSelected(previewId: String, selected: Boolean) {
        dao.setAllResolvedSelected(previewId, selected)
    }

    suspend fun getSelectedItems(previewId: String): List<ResolvedMediaItem> =
        dao.getSelectedEntries(previewId).map { it.toPersistedEntry().item }

    private fun AlbumPreview.toEntity(nowMillis: Long) = AlbumPreviewEntity(
        previewId = previewId,
        albumId = albumId,
        providerId = providerId.id,
        title = title,
        sourceUrl = sourceUrl,
        hasMorePages = hasMorePages,
        nextCursor = nextCursor,
        totalEstimatedBytes = totalEstimatedBytes,
        isNestedTree = isNestedTree,
        createdAtMillis = nowMillis,
    )

    private fun ResolvedMediaItem.toEntity(previewId: String, ordinal: Int) = AlbumEntryEntity(
        previewId = previewId,
        ordinal = ordinal,
        providerId = providerId.id,
        providerFileId = providerFileId,
        originalUrl = originalUrl,
        sourcePageUrl = sourcePageUrl,
        downloadUrl = downloadUrl,
        filename = filename,
        relativeFolderPath = relativeFolderPath,
        mediaType = mediaType.name,
        mimeType = mimeType,
        expectedSizeBytes = expectedSizeBytes,
        thumbnailUrl = thumbnailUrl,
        expectedChecksum = expectedChecksum,
        checksumAlgorithm = checksumAlgorithm,
        headersJson = json.encodeToString(DatabaseMappers.sanitizeHeadersForPersistence(headers)),
        contentTransformJson = json.encodeToString(contentTransform),
        supportsRangeResume = supportsRangeResume,
        expiresAtEpochMillis = expiresAtEpochMillis,
        resolutionStatus = resolutionStatus.name,
        errorReason = errorReason,
        selected = resolutionStatus == ItemResolutionStatus.RESOLVED,
    )

    private fun AlbumEntryEntity.toPersistedEntry(): PersistedAlbumEntry = PersistedAlbumEntry(
        rowId = id,
        ordinal = ordinal,
        item = ResolvedMediaItem(
            providerId = ProviderId.fromId(providerId),
            providerFileId = providerFileId,
            originalUrl = originalUrl,
            sourcePageUrl = sourcePageUrl,
            downloadUrl = downloadUrl,
            filename = filename,
            relativeFolderPath = relativeFolderPath,
            mediaType = runCatching { MediaType.valueOf(mediaType) }.getOrDefault(MediaType.OTHER),
            mimeType = mimeType,
            expectedSizeBytes = expectedSizeBytes,
            thumbnailUrl = thumbnailUrl,
            expectedChecksum = expectedChecksum,
            checksumAlgorithm = checksumAlgorithm,
            headers = runCatching { json.decodeFromString<Map<String, String>>(headersJson) }
                .getOrDefault(emptyMap()),
            expiresAtEpochMillis = expiresAtEpochMillis,
            supportsRangeResume = supportsRangeResume,
            contentTransform = runCatching {
                json.decodeFromString<ContentTransformSpec>(contentTransformJson)
            }.getOrDefault(ContentTransformSpec.None),
            resolutionStatus = runCatching { ItemResolutionStatus.valueOf(resolutionStatus) }
                .getOrDefault(ItemResolutionStatus.RESOLVED),
            errorReason = errorReason,
        ),
        selected = selected,
    )
}
