package com.suraj.universaldownloader.core.database

import android.util.Log
import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.common.LogLevel
import com.suraj.universaldownloader.core.common.LogRedactor
import com.suraj.universaldownloader.core.model.DiagnosticLogEntry
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Singleton
class RoomAppLogger @Inject constructor(
    private val dao: DownloadDao,
    private val clock: Clock,
) : AppLogger {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun observeLogs(): Flow<List<DiagnosticLogEntry>> =
        dao.observeLogs().map { rows -> rows.map(DatabaseMappers::toLogModel) }

    override fun log(
        level: LogLevel,
        tag: String,
        message: String,
        source: String?,
        throwable: Throwable?,
    ) {
        val redactedMessage = buildString {
            append(LogRedactor.redact(message))
            if (throwable != null) {
                append(" | ")
                append(throwable.javaClass.simpleName)
                throwable.message?.let { errMsg ->
                    append(": ")
                    append(LogRedactor.redact(errMsg))
                }
            }
        }
        val redactedSource = source?.let(LogRedactor::redact)

        when (level) {
            LogLevel.DEBUG -> Log.d(tag, redactedMessage)
            LogLevel.INFO -> Log.i(tag, redactedMessage)
            LogLevel.WARN -> Log.w(tag, redactedMessage)
            LogLevel.ERROR -> Log.e(tag, redactedMessage)
        }

        scope.launch {
            runCatching {
                dao.insertLog(
                    DiagnosticLogEntity(
                        timestampMillis = clock.nowEpochMillis(),
                        level = level.name,
                        tag = tag,
                        message = redactedMessage,
                        source = redactedSource,
                    ),
                )
                dao.trimLogs(500)
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LoggingBindModule {
    @Binds
    abstract fun bindAppLogger(impl: RoomAppLogger): AppLogger
}
