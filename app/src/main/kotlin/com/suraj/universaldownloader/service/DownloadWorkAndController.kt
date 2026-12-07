package com.suraj.universaldownloader.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.download.DownloadServiceController
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.security.SettingsStore
import dagger.Binds
import dagger.Module
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@HiltWorker
class DownloadRecoveryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val repository: DownloadRepository,
    private val engine: DownloadEngine,
    private val logger: AppLogger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        logger.i("Worker", "Running WorkManager recovery and queue check")
        repository.recoverInterruptedOnStartup()
        engine.resumeAutoPausedItems()
        engine.kickQueue()
        return Result.success()
    }
}

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val req = OneTimeWorkRequestBuilder<DownloadRecoveryWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    req,
                )
            }
        }
    }

    companion object {
        const val WORK_NAME = "uad_boot_recovery"
    }
}

@Singleton
class AndroidDownloadServiceController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger,
) : DownloadServiceController {

    override fun ensureForegroundTransferRunning() {
        val intent = Intent(context, DownloadForegroundService::class.java)
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        } catch (t: Throwable) {
            logger.w("ServiceCtrl", "Unable to start FGS directly (${t.javaClass.simpleName}); scheduling WorkManager fallback")
            scheduleDeferredRecovery(AppSettings())
        }
    }

    override fun stopForegroundTransferIfIdle() {
        runCatching {
            context.stopService(Intent(context, DownloadForegroundService::class.java))
        }
    }

    override fun scheduleDeferredRecovery(settings: AppSettings) {
        val networkType = if (settings.wifiOnly || !settings.allowMobileData) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresBatteryNotLow(settings.pauseOnLowBattery)
            .build()

        val request = OneTimeWorkRequestBuilder<DownloadRecoveryWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                RECOVERY_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }.onFailure { err ->
            logger.w("ServiceCtrl", "Failed to schedule WorkManager recovery", throwable = err)
        }
    }

    companion object {
        const val RECOVERY_WORK_NAME = "uad_deferred_download_recovery"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ServiceBindingsModule {
    @Binds
    abstract fun bindServiceController(impl: AndroidDownloadServiceController): DownloadServiceController
}
