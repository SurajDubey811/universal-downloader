package com.suraj.universaldownloader.core.network

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.model.AppSettings
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import okhttp3.CookieJar
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkBindModule {
    @Binds
    abstract fun bindCookieJar(impl: InMemoryDomainCookieJar): CookieJar

    @Binds
    abstract fun bindConditionChecker(impl: AndroidDeviceConditionChecker): DeviceConditionChecker
}

@Module
@InstallIn(SingletonComponent::class)
object NetworkProvideModule {
    @Provides
    @Singleton
    @ScraperHttpClient
    fun provideScraperClient(
        cookieJar: CookieJar,
        logger: AppLogger,
    ): OkHttpClient = NetworkFactory.buildScraperClient(
        cookieJar = cookieJar,
        userAgentProvider = { AppSettings.DEFAULT_BROWSER_USER_AGENT },
        logger = logger,
    )

    @Provides
    @Singleton
    @DownloadHttpClient
    fun provideDownloadClient(
        cookieJar: CookieJar,
        logger: AppLogger,
    ): OkHttpClient = NetworkFactory.buildDownloadClient(
        cookieJar = cookieJar,
        userAgentProvider = { AppSettings.DEFAULT_BROWSER_USER_AGENT },
        logger = logger,
    )
}
