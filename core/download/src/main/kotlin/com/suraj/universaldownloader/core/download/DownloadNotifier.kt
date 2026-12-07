package com.suraj.universaldownloader.core.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.suraj.universaldownloader.core.common.Formatters
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DownloadState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

interface DownloadServiceController {
    fun ensureForegroundTransferRunning()
    fun stopForegroundTransferIfIdle()
    fun scheduleDeferredRecovery(settings: AppSettings)
}

class NoOpDownloadServiceController : DownloadServiceController {
    override fun ensureForegroundTransferRunning() = Unit
    override fun stopForegroundTransferIfIdle() = Unit
    override fun scheduleDeferredRecovery(settings: AppSettings) = Unit
}

@Singleton
class DownloadNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val manager: NotificationManager by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS,
                "Active Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Ongoing file and album download progress"
                setShowBadge(false)
            }
            val alertsChannel = NotificationChannel(
                CHANNEL_ALERTS,
                "Download Status & Completion",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Completed, paused, and failed transfer alerts"
            }
            manager.createNotificationChannel(progressChannel)
            manager.createNotificationChannel(alertsChannel)
        }
    }

    fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun buildForegroundNotification(items: List<DownloadItem>): Notification {
        ensureChannels()
        val active = items.filter { it.state.isActive }
        val queued = items.count { it.state == DownloadState.PENDING || it.state == DownloadState.READY }
        val current = active.firstOrNull()

        val title = when {
            active.size > 1 -> "Downloading ${active.size} files ($queued queued)"
            current != null -> "Downloading ${current.fileName}"
            queued > 0 -> "Preparing $queued queued download(s)"
            else -> "Universal Downloader"
        }

        val totalSpeed = active.sumOf { it.speedBytesPerSec }
        val progressPct: Int
        val indeterminate: Boolean
        val subtitle: String

        if (current != null) {
            val expected = current.expectedSizeBytes
            if (expected != null && expected > 0L) {
                progressPct = ((current.downloadedBytes * 100L) / expected).toInt().coerceIn(0, 100)
                indeterminate = false
                val remaining = (expected - current.downloadedBytes).coerceAtLeast(0L)
                val eta = Formatters.formatEta(remaining, totalSpeed)
                subtitle = "${Formatters.formatBytes(current.downloadedBytes)} / ${Formatters.formatBytes(expected)} • ${Formatters.formatSpeed(totalSpeed)} • ETA $eta"
            } else {
                progressPct = 0
                indeterminate = true
                subtitle = "${Formatters.formatBytes(current.downloadedBytes)} • ${Formatters.formatSpeed(totalSpeed)}"
            }
        } else {
            progressPct = 0
            indeterminate = true
            subtitle = "Starting download queue…"
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        return NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct, indeterminate)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()
    }

    fun updateForegroundNotification(items: List<DownloadItem>, notificationsEnabled: Boolean) {
        if (!notificationsEnabled || !canPostNotifications()) return
        try {
            NotificationManagerCompat.from(context)
                .notify(FOREGROUND_NOTIFICATION_ID, buildForegroundNotification(items))
        } catch (_: SecurityException) {
            // Permission revoked concurrently
        }
    }

    fun notifyOutcome(title: String, message: String, notificationsEnabled: Boolean, idSeed: Int) {
        if (!notificationsEnabled || !canPostNotifications()) return
        ensureChannels()
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(10_000 + (idSeed and 0x7FFF), notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently
        }
    }

    companion object {
        const val CHANNEL_PROGRESS = "uad_download_progress"
        const val CHANNEL_ALERTS = "uad_download_alerts"
        const val FOREGROUND_NOTIFICATION_ID = 4101
    }
}
