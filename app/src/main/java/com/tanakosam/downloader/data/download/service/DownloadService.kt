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
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tanakosam.downloader.MainActivity
import com.tanakosam.downloader.data.cloud.CloudManager
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadStatus
import com.tanakosam.downloader.data.download.DownloadTask
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.data.drive.DriveUploadState
import com.tanakosam.downloader.data.drive.UploadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Single foreground service that keeps the process alive while any local download, cloud
 * (GitHub/Oracle) job or direct Google Drive upload is active, shows live progress in an
 * ongoing notification, and posts a completion / failure alert when something finishes.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val previous = HashMap<String, String>()
    private var seeded = false
    private var foregroundStarted = false
    private var collectorJob: kotlinx.coroutines.Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            startForeground(FOREGROUND_SERVICE_ID, buildOngoingNotification("Preparing…", null))
            foregroundStarted = true
        }
        if (collectorJob == null) {
            collectorJob = scope.launch { observeWork() }
        }
        return START_STICKY
    }

    private suspend fun observeWork() {
        combine(
            DownloadManager.tasks,
            CloudManager.tasks,
            DriveManager.uploads
        ) { local, cloud, uploads -> Triple(local, cloud, uploads) }
            .collect { (local, cloud, uploads) ->
                val active = collectActive(local, cloud, uploads)
                if (active.isEmpty()) {
                    stopForegroundCompat()
                    stopSelf()
                    return@collect
                }
                val summary = buildSummary(active)
                val notif = buildOngoingNotification(summary.text, summary.progress)
                startForeground(FOREGROUND_SERVICE_ID, notif)
                foregroundStarted = true
                handleTransitions(local, cloud, uploads)
            }
    }

    private data class ActiveItem(
        val key: String,
        val title: String,
        val status: String,
        val progress: Float,
        val message: String,
        val kind: String
    )

    private data class Summary(val text: String, val progress: Float?)

    private fun collectActive(
        local: List<DownloadTask>,
        cloud: List<DownloadTask>,
        uploads: Map<String, DriveUploadState>
    ): List<ActiveItem> {
        val list = ArrayList<ActiveItem>()
        for (t in local) {
            if (t.isCloud) continue
            if (t.status == DownloadStatus.RUNNING || t.status == DownloadStatus.QUEUED ||
                t.status == DownloadStatus.PAUSED
            ) {
                list += ActiveItem(
                    key = "local:${t.id}",
                    title = t.title,
                    status = t.status.name,
                    progress = t.progress.coerceIn(0f, 100f),
                    message = t.downloadedText.ifBlank {
                        when (t.status) {
                            DownloadStatus.QUEUED -> "Queued"
                            DownloadStatus.PAUSED -> "Paused"
                            else -> "Downloading…"
                        }
                    },
                    kind = "download"
                )
            }
        }
        for (t in cloud) {
            if (!t.isCloud) continue
            if (t.status == DownloadStatus.RUNNING || t.status == DownloadStatus.QUEUED) {
                list += ActiveItem(
                    key = "cloud:${t.id}",
                    title = t.title,
                    status = t.status.name,
                    progress = t.progress.coerceIn(0f, 100f),
                    message = t.cloudMessage?.takeIf { it.isNotBlank() }
                        ?: if (t.status == DownloadStatus.QUEUED) "Queued on cloud" else "Working on cloud",
                    kind = "cloud"
                )
            }
        }
        val titleById = (local + cloud).associate { it.id to it.title }
        for ((id, u) in uploads) {
            if (u.status != UploadStatus.UPLOADING) continue
            list += ActiveItem(
                key = "drive:$id",
                title = titleById[id] ?: "File",
                status = u.status.name,
                progress = u.progress.coerceIn(0f, 100f),
                message = "Uploading to Google Drive…",
                kind = "upload"
            )
        }
        return list
    }

    private fun buildSummary(active: List<ActiveItem>): Summary {
        val first = active.first()
        val text = if (active.size == 1) {
            val pct = if (first.status == "QUEUED") "" else "${first.progress.toInt()}% • "
            "${first.message} • $pct${first.title}"
        } else {
            val prefix = when (first.kind) {
                "upload" -> "Uploading ${active.count { it.kind == "upload" }} to Drive"
                "cloud" -> "Cloud jobs running"
                else -> "Downloading ${active.size} items"
            }
            val avg = active.map { it.progress }.average().toFloat()
            "$prefix • ${avg.toInt()}%"
        }
        val progress = if (first.status == "QUEUED" && active.size == 1) null
        else active.map { it.progress }.average().toFloat().coerceIn(0f, 100f)
        return Summary(text, progress)
    }

    private fun handleTransitions(
        local: List<DownloadTask>,
        cloud: List<DownloadTask>,
        uploads: Map<String, DriveUploadState>
    ) {
        val current = LinkedHashMap<String, String>()
        val info = LinkedHashMap<String, Triple<String, String, String>>() // key -> title, status, detail
        for (t in local) {
            val key = "local:${t.id}"
            current[key] = t.status.name
            info[key] = Triple(t.title, t.status.name, t.error ?: t.downloadedText)
        }
        for (t in cloud) {
            val key = "cloud:${t.id}"
            current[key] = t.status.name
            info[key] = Triple(t.title, t.status.name, t.error ?: "Tap to view cloud job")
        }
        val titleById = (local + cloud).associate { it.id to it.title }
        for ((id, u) in uploads) {
            val key = "drive:$id"
            current[key] = u.status.name
            info[key] = Triple(titleById[id] ?: "File", u.status.name, u.error ?: u.remotePath ?: "")
        }

        if (!seeded) {
            previous.clear()
            previous.putAll(current)
            seeded = true
            return
        }

        // Keys that disappeared were removed by the user; forget them so a future object with
        // the same key (unlikely) starts fresh.
        previous.keys.retainAll(current.keys)

        for ((key, now) in current) {
            val old = previous[key]
            previous[key] = now
            if (old == null || old == now) continue
            val (title, status, detail) = info[key] ?: continue
            val wasActive = old == DownloadStatus.QUEUED.name ||
                old == DownloadStatus.RUNNING.name || old == DownloadStatus.PAUSED.name ||
                old == UploadStatus.UPLOADING.name
            if (!wasActive) continue
            when {
                key.startsWith("drive:") -> {
                    when (status) {
                        UploadStatus.UPLOADED.name -> postStatus(
                            title,
                            "Uploaded to Google Drive" + if (detail.isNotBlank()) " • $detail" else ""
                        )
                        UploadStatus.FAILED.name -> postStatus(
                            title,
                            "Google Drive upload failed" + if (detail.isNotBlank()) ": $detail" else ""
                        )
                    }
                }
                else -> {
                    when (status) {
                        DownloadStatus.COMPLETED.name -> postStatus(title, "Download complete" +
                            if (key.startsWith("cloud:")) " on cloud" else "")
                        DownloadStatus.FAILED.name -> postStatus(
                            title,
                            (if (key.startsWith("cloud:")) "Cloud job failed" else "Download failed") +
                                if (detail.isNotBlank()) ": $detail" else ""
                        )
                    }
                }
            }
        }
    }

    private fun postStatus(title: String, text: String) {
        val notification = NotificationCompat.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title.take(80))
            .setContentText(text.take(160))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(400)))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(this)
                .notify(STATUS_NOTIFICATION_BASE + (title + text).hashCode().and(0x0FFFFFFF), notification)
        } catch (_: Throwable) {
            // Notification permission denied on Android 13+; this is a silent no-op.
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        collectorJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        if (!foregroundStarted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        foregroundStarted = false
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ongoing = NotificationChannel(
                CHANNEL_ID,
                "Active downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live progress for downloads, cloud jobs and Drive uploads"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            }
            val status = NotificationChannel(
                STATUS_CHANNEL_ID,
                "Download alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when downloads and Drive uploads finish or fail"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(ongoing)
            manager.createNotificationChannel(status)
        }
    }

    private fun buildOngoingNotification(contentText: String, progress: Float?): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Tana Kosam")
            .setContentText(contentText.take(160))
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText.take(400)))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentIntent())
        if (progress == null) {
            builder.setProgress(0, 0, true)
        } else {
            val pct = progress.coerceIn(0f, 100f).toInt()
            builder.setProgress(100, pct, false)
            builder.setSubText("$pct%")
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "tanakosam_downloads"
        const val STATUS_CHANNEL_ID = "tanakosam_status"
        const val FOREGROUND_SERVICE_ID = 1001
        private const val STATUS_NOTIFICATION_BASE = 2000

        /** Safe entry point used by download, cloud and Drive managers. */
        fun start(context: Context) {
            try {
                val appContext = context.applicationContext
                ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, DownloadService::class.java)
                )
            } catch (_: Throwable) {
                // Background start restrictions / missing permission should never crash a task.
            }
        }
    }
}
