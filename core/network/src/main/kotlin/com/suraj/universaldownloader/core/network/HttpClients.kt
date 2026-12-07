package com.suraj.universaldownloader.core.network

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.LogRedactor
import com.suraj.universaldownloader.core.model.AppSettings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ScraperHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DownloadHttpClient

/**
 * Thread-safe in-memory per-host CookieJar that isolates session cookies across domains
 * (e.g., DDoS-Guard __ddg* cookies on Cyberdrop, XSRF/session cookies on Erome)
 * without logging cookie payloads.
 */
@Singleton
class InMemoryDomainCookieJar @Inject constructor() : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val hostKey = rootHost(url.host)
        val bucket = store.computeIfAbsent(hostKey) { mutableListOf() }
        synchronized(bucket) {
            for (cookie in cookies) {
                bucket.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                if (cookie.expiresAt > System.currentTimeMillis()) {
                    bucket.add(cookie)
                }
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val hostKey = rootHost(url.host)
        val bucket = store[hostKey] ?: return emptyList()
        synchronized(bucket) {
            bucket.removeAll { it.expiresAt <= now }
            return bucket.filter { it.matches(url) }
        }
    }

    fun clearAll() {
        store.clear()
    }

    fun clearHost(host: String) {
        store.remove(rootHost(host))
    }

    private fun rootHost(host: String): String {
        val parts = host.lowercase().split('.')
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host.lowercase()
    }
}

/**
 * Lightweight per-host rate limiter so providers adhere to platform request spacing.
 */
@Singleton
class HostRateLimiter @Inject constructor() {
    private val mutexes = ConcurrentHashMap<String, Mutex>()
    private val lastRequestAt = ConcurrentHashMap<String, Long>()

    suspend fun <T> withRateLimit(host: String, minIntervalMillis: Long, block: suspend () -> T): T {
        if (minIntervalMillis <= 0L) return block()
        val key = host.lowercase()
        val mutex = mutexes.computeIfAbsent(key) { Mutex() }
        return mutex.withLock {
            val now = System.currentTimeMillis()
            val prev = lastRequestAt[key] ?: 0L
            val wait = (prev + minIntervalMillis) - now
            if (wait > 0L) delay(wait)
            try {
                block()
            } finally {
                lastRequestAt[key] = System.currentTimeMillis()
            }
        }
    }
}

class RedactingUserAgentInterceptor(
    private val userAgentProvider: () -> String,
    private val logger: AppLogger? = null,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val request = if (original.header("User-Agent") == null) {
            original.newBuilder()
                .header("User-Agent", userAgentProvider())
                .build()
        } else {
            original
        }
        val response = chain.proceed(request)
        logger?.d(
            "HTTP",
            LogRedactor.redact("${request.method} ${request.url.host}${request.url.encodedPath} -> ${response.code}"),
        )
        return response
    }
}

object NetworkFactory {
    fun buildScraperClient(
        cookieJar: CookieJar = InMemoryDomainCookieJar(),
        userAgentProvider: () -> String = { AppSettings.DEFAULT_BROWSER_USER_AGENT },
        logger: AppLogger? = null,
    ): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .addInterceptor(RedactingUserAgentInterceptor(userAgentProvider, logger))
        .build()

    fun buildDownloadClient(
        cookieJar: CookieJar = InMemoryDomainCookieJar(),
        userAgentProvider: () -> String = { AppSettings.DEFAULT_BROWSER_USER_AGENT },
        logger: AppLogger? = null,
    ): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(RedactingUserAgentInterceptor(userAgentProvider, logger))
        .build()
}
