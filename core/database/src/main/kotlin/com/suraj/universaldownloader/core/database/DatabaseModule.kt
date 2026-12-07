package com.suraj.universaldownloader.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.common.DefaultDispatcherProvider
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Database(
    entities = [
        DownloadItemEntity::class,
        DownloadedRecordEntity::class,
        HistoryEventEntity::class,
        DiagnosticLogEntity::class,
        AlbumPreviewEntity::class,
        AlbumEntryEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class UniversalDownloaderDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun albumPreviewDao(): AlbumPreviewDao
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): UniversalDownloaderDatabase =
        Room.databaseBuilder(
            context,
            UniversalDownloaderDatabase::class.java,
            "universal_downloader.db",
        )
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()

    @Provides
    fun provideDownloadDao(db: UniversalDownloaderDatabase): DownloadDao = db.downloadDao()

    @Provides
    fun provideAlbumPreviewDao(db: UniversalDownloaderDatabase): AlbumPreviewDao = db.albumPreviewDao()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class CommonBindingsModule {
    @Binds
    abstract fun bindClock(impl: SystemClock): Clock

    @Binds
    abstract fun bindDispatcherProvider(impl: DefaultDispatcherProvider): DispatcherProvider
}
