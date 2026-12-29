package com.tanakosam.downloader.data.download.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tanakosam.downloader.MainActivity
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(FOREGROUND_SERVICE_ID, buildNotification("Initializing", 0f))
        scope.launch {
            DownloadManager.tasks.collect { tasks ->
                val running = tasks.filter { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }
                if (running.isEmpty()) {
                    stopForeground(true)
                    stopSelf()
                } else {
                    val first = running.first()
                    val progress = first.progress / 100f
                    val label = when (first.status) {
                        DownloadStatus.QUEUED -> "Queued: ${first.title}"
                        DownloadStatus.RUNNING -> {
                            val stage = first.downloadedText.takeIf { it.isNotBlank() }
                            if (stage != null) {
                                "${first.progress.toInt()}% • $stage • ${first.title}"
                            } else {
                                "${first.progress.toInt()}% • ${first.title}"
                            }
                        }
                        else -> first.title
                    }
                    startForeground(FOREGROUND_SERVICE_ID, buildNotification(label, progress))
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active downloads"
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String, progress: Float): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Tana Kosam")
            .setContentText(contentText)
            .setProgress(100, (progress * 100).toInt(), progress < 0.001f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "tanakosam_downloads"
        const val FOREGROUND_SERVICE_ID = 1001
    }
}
