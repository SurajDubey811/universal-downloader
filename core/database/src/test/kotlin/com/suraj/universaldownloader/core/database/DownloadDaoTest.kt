package com.suraj.universaldownloader.core.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import com.suraj.universaldownloader.core.model.IllegalStateTransitionException
import com.suraj.universaldownloader.core.model.MediaType
import com.suraj.universaldownloader.core.model.ProviderId
import com.suraj.universaldownloader.core.model.VerificationStatus
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadDaoTest {
    private lateinit var db: UniversalDownloaderDatabase
    private lateinit var dao: DownloadDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, UniversalDownloaderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `atomic completion transitions state and writes library and history`() = runTest {
        val item = sampleItem("item-1", DownloadState.PENDING)
        dao.insertItem(DatabaseMappers.toEntity(item))
        dao.transitionState("item-1", DownloadState.READY, 1001L)
        dao.transitionState("item-1", DownloadState.DOWNLOADING, 1002L)
        dao.transitionState("item-1", DownloadState.VERIFYING, 1003L)

        val completed = dao.completeDownloadAtomically(
            itemId = "item-1",
            destinationUri = "file:///downloads/sample.mp4",
            finalFileName = "sample.mp4",
            finalSizeBytes = 2048L,
            computedSha256 = "abc123",
            verificationStatus = VerificationStatus.SIZE_VERIFIED,
            nowMillis = 1004L,
        )

        assertEquals(DownloadState.COMPLETED.name, completed.state)
        assertNotNull(dao.findCompletedRecordByUrl(item.canonicalUrl))
        assertNotNull(dao.findCompletedRecordBySha256("abc123"))
    }

    @Test(expected = IllegalStateTransitionException::class)
    fun `invalid transition throws IllegalStateTransitionException`() = runTest {
        val item = sampleItem("item-2", DownloadState.PENDING)
        dao.insertItem(DatabaseMappers.toEntity(item))
        dao.transitionState("item-2", DownloadState.COMPLETED, 1001L)
    }

    @Test
    fun `startup recovery moves interrupted downloading items to ambiguous`() = runTest {
        val active = sampleItem("item-3", DownloadState.DOWNLOADING)
        val resolving = sampleItem("item-4", DownloadState.RESOLVING)
        dao.insertItem(DatabaseMappers.toEntity(active))
        dao.insertItem(DatabaseMappers.toEntity(resolving))

        val recoveredCount = dao.recoverInterruptedOnStartup(2000L)
        assertEquals(2, recoveredCount)
        assertEquals(DownloadState.AMBIGUOUS.name, dao.getById("item-3")?.state)
        assertEquals(DownloadState.READY.name, dao.getById("item-4")?.state)
    }

    @Test
    fun `headers sanitization strips authorization and cookies before persistence`() {
        val item = sampleItem("item-5", DownloadState.PENDING).copy(
            headers = mapOf(
                "Referer" to "https://www.erome.com/a/123",
                "Authorization" to "Bearer secret",
                "Cookie" to "accountToken=xyz",
            ),
        )
        val entity = DatabaseMappers.toEntity(item)
        val restored = DatabaseMappers.toModel(entity)
        assertEquals("https://www.erome.com/a/123", restored.headers["Referer"])
        assertNull(restored.headers["Authorization"])
        assertNull(restored.headers["Cookie"])
        assertTrue(entity.headersJson.contains("Referer"))
    }

    private fun sampleItem(id: String, state: DownloadState) = DownloadItem(
        id = id,
        providerId = ProviderId.DIRECT,
        originalUrl = "https://example.com/$id.mp4",
        canonicalUrl = "https://example.com/$id.mp4",
        resolvedDownloadUrl = "https://example.com/$id.mp4",
        fileName = "$id.mp4",
        mediaType = MediaType.VIDEO,
        state = state,
        createdAtMillis = 1000L,
        updatedAtMillis = 1000L,
    )
}
