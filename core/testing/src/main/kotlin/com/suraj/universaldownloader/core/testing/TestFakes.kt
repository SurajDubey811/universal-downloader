package com.suraj.universaldownloader.core.testing

import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.common.DispatcherProvider
import com.suraj.universaldownloader.core.common.LogLevel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher

class FakeClock(var currentMillis: Long = 1_765_100_000_000L) : Clock {
    override fun nowEpochMillis(): Long = currentMillis
    fun advanceBy(millis: Long) {
        currentMillis += millis
    }
}

class TestDispatcherProvider(
    val dispatcher: TestDispatcher = StandardTestDispatcher(),
) : DispatcherProvider {
    override val io: CoroutineDispatcher = dispatcher
    override val default: CoroutineDispatcher = dispatcher
    override val main: CoroutineDispatcher = dispatcher
}

class RecordingLogger : AppLogger {
    data class Entry(
        val level: LogLevel,
        val tag: String,
        val message: String,
        val source: String?,
        val throwable: Throwable?,
    )

    val entries = mutableListOf<Entry>()

    override fun log(
        level: LogLevel,
        tag: String,
        message: String,
        source: String?,
        throwable: Throwable?,
    ) {
        entries += Entry(level, tag, message, source, throwable)
    }
}
