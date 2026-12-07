package com.suraj.universaldownloader.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.database.DownloadRepository
import com.suraj.universaldownloader.core.download.DownloadEngine
import com.suraj.universaldownloader.core.download.DownloadNotifier
import com.suraj.universaldownloader.core.download.DownloadServiceController
import com.suraj.universaldownloader.core.security.SettingsStore
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DownloadForegroundService : Service() {

    @Inject lateinit var repository: DownloadRepository
    @Inject lateinit var engine: DownloadEngine
    @Inject lateinit var notifier: DownloadNotifier
    @Inject lateinit var settingsStore: SettingsStore
    @Inject lateinit var serviceController: DownloadServiceController
    @Inject lateinit var logger: AppLogger

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var idleObserverJob: Job? = null

    @Volatile
    private var latestStartId: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val notification = notifier.buildForegroundNotification(emptyList())
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

        // Always invoke startForeground() immediately whenever started via startForegroundService(),
        // even when POST_NOTIFICATIONS is denied on Android 13+, to avoid ForegroundServiceDidNotStartInTimeException.
        try {
            ServiceCompat.startForeground(
                this,
                DownloadNotifier.FOREGROUND_NOTIFICATION_ID,
                notification,
                type,
            )
        } catch (t: Throwable) {
            logger.w(
                "Service",
                "Failed to enter foreground (${t.javaClass.simpleName}); scheduling deferred recovery",
                throwable = t,
            )
            scope.launch {
                val settings = runCatching { settingsStore.current() }.getOrDefault(com.suraj.universaldownloader.core.model.AppSettings())
                serviceController.scheduleDeferredRecovery(settings)
            }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (!notifier.canPostNotifications()) {
            logger.i("Service", "Notification permission not granted; foreground transfer running quietly")
        }

        observeIdleShutdown()
        return START_NOT_STICKY
    }

    private fun observeIdleShutdown() {
        idleObserverJob?.cancel()
        idleObserverJob = scope.launch {
            var idleTicks = 0
            repository.observeAllItems().collectLatest { items ->
                val hasActive = items.any { it.state.isQueuedOrActive }
                if (hasActive) {
                    idleTicks = 0
                } else {
                    idleTicks++
                    if (idleTicks >= 2) {
                        delay(1500)
                        ServiceCompat.stopForeground(this@DownloadForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelfResult(latestStartId)
                    }
                }
            }
        }
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout("Paused: Android foreground execution limit reached; scheduled for recovery")
        super.onTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout("Paused: Android 15+ dataSync time limit reached; scheduled for recovery")
        super.onTimeout(startId, fgsType)
    }

    private fun handleForegroundTimeout(reason: String) {
        logger.w("Service", reason)
        scope.launch {
            val settings = settingsStore.current()
            engine.pauseActiveItemsForCondition(reason, settings)
            serviceController.scheduleDeferredRecovery(settings)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
