package com.tanakosam.downloader.data.live.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tanakosam.downloader.MainActivity
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.download.DownloadNaming
import com.tanakosam.downloader.data.live.LiveRecording
import com.tanakosam.downloader.data.live.LiveRecordingScheduler
import com.tanakosam.downloader.data.live.LiveRecordingStatus
import com.tanakosam.downloader.data.live.LiveRecordingStorage
import com.tanakosam.downloader.data.live.LiveRecordingStore
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that records one scheduled live HLS stream with bundled ffmpeg.
 * It holds a partial wake lock and a high-performance Wi-Fi lock while recording, starts at
 * the scheduled instant (or retries briefly when the stream is offline), stops at the exact
 * scheduled end, remuxes to MP4, and saves the result into Downloads/TanaKosam.
 */
class LiveRecordingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopMode = AtomicReference<StopRequest?>(null)
    private var recordingJob: Job? = null
    private var activeId: String? = null
    private var foregroundStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var currentProcessId: String? = null

    private enum class StopRequest { STOP_AND_SAVE, CANCEL_DISCARD }

    private data class FinalFile(val file: File, val ext: String)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannels()
        val action = intent?.action
        val id = intent?.getStringExtra(EXTRA_RECORDING_ID)?.takeIf { it.isNotBlank() }

        if (action == ACTION_STOP || action == ACTION_CANCEL) {
            val target = activeId
            if (target == null || (id != null && id != target)) {
                stopSelf()
                return START_NOT_STICKY
            }
            val requested = if (action == ACTION_CANCEL) {
                StopRequest.CANCEL_DISCARD
            } else {
                StopRequest.STOP_AND_SAVE
            }
            stopMode.compareAndSet(null, requested)
            currentProcessId?.let { procId ->
                runCatching { TanaKosamApp.instance.engine.cancel(procId) }
            }
            val rec = LiveRecordingStore.get(applicationContext, target)
            if (rec != null) {
                val now = System.currentTimeMillis()
                val elapsed = (((now - (rec.startedAt ?: rec.startAt)) / 1000L).coerceAtLeast(0L))
                updateNotification(rec.copy(recordedSeconds = elapsed), elapsed, null, stopping = true)
            }
            return START_NOT_STICKY
        }

        // Any start request is delivered through startForegroundService(), so promote to
        // foreground immediately (within the 5-second ANR window) before doing validation.
        if (!foregroundStarted) {
            startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(null, 0L, null, false))
            foregroundStarted = true
        }

        LiveRecordingStore.init(applicationContext)
        if (id == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val recording = LiveRecordingStore.get(applicationContext, id)
        if (recording == null || recording.status != LiveRecordingStatus.SCHEDULED) {
            if (activeId == null) stopSelf()
            return START_NOT_STICKY
        }
        if (activeId != null) {
            // Only one live recording can run at a time. The second schedule fails cleanly
            // instead of overwriting the first recording's output/notification.
            if (activeId != id) {
                val now = System.currentTimeMillis()
                LiveRecordingStore.update(applicationContext, id) {
                    it.copy(
                        status = LiveRecordingStatus.FAILED,
                        error = "Another live recording is already running.",
                        updatedAt = now,
                        endedAt = now
                    )
                }
                postStatusNotification(recording.title, "Another live recording is already running.", false)
            }
            return START_NOT_STICKY
        }

        activeId = id
        stopMode.set(null)
        startForeground(
            FOREGROUND_NOTIFICATION_ID,
            buildNotification(recording, 0L, null, false)
        )
        foregroundStarted = true
        acquireLocks(recording)
        recordingJob = scope.launch { runRecording(id) }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        recordingJob?.cancel()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runRecording(id: String) {
        val app = applicationContext
        var recording = LiveRecordingStore.get(app, id) ?: return
        var tickerJob: Job? = null
        try {
            // Wait until the exact scheduled start if the alarm fired a moment early.
            while (true) {
                if (stopMode.get() != null) {
                    markCanceled(id, "Canceled before recording started.")
                    return
                }
                val waitMs = recording.startAt - System.currentTimeMillis()
                if (waitMs <= 0L) break
                val waitSec = (waitMs + 999L) / 1000L
                updateNotification(recording, 0L, waitSec, false)
                delay(minOf(waitMs, 1000L))
            }

            val actualStart = System.currentTimeMillis()
            val latest = LiveRecordingStore.get(app, id) ?: return
            if (latest.status != LiveRecordingStatus.SCHEDULED) return
            if (actualStart - recording.startAt > LiveRecordingScheduler.START_GRACE_MS) {
                failRecording(id, "Missed the scheduled start time (the alarm was delayed or the device was off).")
                return
            }

            val started = LiveRecordingStore.update(app, id, persist = true) {
                it.copy(
                    status = LiveRecordingStatus.RECORDING,
                    recordedSeconds = 0L,
                    error = null,
                    startedAt = actualStart,
                    endedAt = null,
                    updatedAt = actualStart
                )
            } ?: return
            recording = started

            tickerJob = scope.launch { runTicker(id, actualStart) }

            val workDir = LiveRecordingStorage.tempDir(app, id)
            workDir.listFiles()?.forEach { runCatching { it.delete() } }

            val parts = ArrayList<File>()
            var lastError: String? = null
            var attempt = 0
            val engine = TanaKosamApp.instance.engine
            val processId = "live-$id"

            while (true) {
                if (stopMode.get() != null) break
                val now = System.currentTimeMillis()
                if (now >= recording.endAt) break
                val remainingMs = recording.endAt - now
                if (remainingMs <= 100L) break

                val part = File(workDir, "part_%03d.ts".format(Locale.US, attempt++))
                val args = buildFfmpegArgs(app, recording, part, remainingMs / 1000.0)
                currentProcessId = processId
                var lastOutUs = 0L
                val result = engine.runFfmpeg(args, processId) { line ->
                    val outUs = when {
                        line.startsWith("out_time_us=") ->
                            line.removePrefix("out_time_us=").trim().toLongOrNull()
                        line.startsWith("out_time_ms=") ->
                            line.removePrefix("out_time_ms=").trim().toLongOrNull()
                        else -> null
                    }
                    if (outUs != null && outUs > lastOutUs) {
                        lastOutUs = outUs
                    }
                }
                currentProcessId = null

                val partOk = part.exists() && part.length() > 0L
                if (partOk) parts += part
                val stopped = stopMode.get()
                if (stopped == StopRequest.CANCEL_DISCARD) break

                if (result.isSuccess) {
                    break
                }
                if (stopped == StopRequest.STOP_AND_SAVE) break

                val errMsg = friendlyError(result.exceptionOrNull())
                lastError = errMsg
                Log.w(TAG, "Live recording attempt $attempt failed (partOk=$partOk): $errMsg")
                if (!partOk) runCatching { part.delete() }

                val nowAfter = System.currentTimeMillis()
                if (nowAfter >= recording.endAt) break
                val hasAnyData = parts.any { it.exists() && it.length() > 0L }
                if (!hasAnyData && nowAfter - actualStart >= NO_DATA_RETRY_WINDOW_MS) {
                    failRecording(id, "Could not connect to the live stream: $errMsg")
                    return
                }
                // Retry after a short pause (stream offline at start, or dropped mid-stream).
                var waited = 0L
                while (waited < RETRY_DELAY_MS && stopMode.get() == null) {
                    delay(250L)
                    waited += 250L
                }
            }

            tickerJob?.cancel()
            runCatching { tickerJob?.join() }
            tickerJob = null

            if (stopMode.get() == StopRequest.CANCEL_DISCARD) {
                markCanceled(id, "Canceled")
                return
            }

            val recordedParts = parts.filter { it.exists() && it.length() > 0L }
            if (recordedParts.isEmpty()) {
                failRecording(
                    id,
                    lastError?.let { "Could not record the live stream: $it" }
                        ?: "No video was recorded."
                )
                return
            }

            // Show a finalizing state while remuxing/publishing.
            val elapsedNow = ((System.currentTimeMillis() - actualStart) / 1000L).coerceAtLeast(0L)
            updateNotification(recording.copy(recordedSeconds = elapsedNow), elapsedNow, null, true)

            try {
                val combined = combineTsParts(workDir, recordedParts)
                val finalized = finalizeToMp4(app, id, workDir, combined)
                val safeTitle = DownloadNaming.baseName(recording.title, "Live recording")
                val labelQuality = DownloadNaming.qualityFromLabel(recording.formatLabel)
                val stem = DownloadNaming.finalVideoStem(safeTitle, labelQuality, null)
                val savedPath = LiveRecordingStorage.publishToDownloads(
                    app,
                    finalized.file,
                    stem,
                    finalized.ext
                )
                val endedAt = System.currentTimeMillis()
                val recorded = ((endedAt - actualStart) / 1000L)
                    .coerceIn(1L, recording.durationSeconds)
                val updated = LiveRecordingStore.update(app, id, persist = true) {
                    it.copy(
                        status = LiveRecordingStatus.COMPLETED,
                        recordedSeconds = recorded,
                        outputPath = savedPath,
                        error = null,
                        endedAt = endedAt,
                        updatedAt = endedAt
                    )
                }
                LiveRecordingStorage.cleanupTemp(app, id)
                postStatusNotification(
                    updated?.title ?: recording.title,
                    "Live recording saved to Downloads/TanaKosam.",
                    true
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Could not finalize live recording", t)
                failRecording(id, "Could not save recording: ${t.message ?: "unknown error"}")
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "Live recording failed unexpectedly", t)
            runCatching { failRecording(id, friendlyError(t)) }
        } finally {
            tickerJob?.cancel()
            currentProcessId = null
            finishService()
        }
    }

    private suspend fun runTicker(id: String, actualStart: Long) {
        val app = applicationContext
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val rec = LiveRecordingStore.get(app, id) ?: break
            if (rec.status != LiveRecordingStatus.RECORDING) break
            val now = System.currentTimeMillis()
            val elapsed = ((now - actualStart) / 1000L).coerceAtLeast(0L)
            LiveRecordingStore.update(app, id, persist = false) {
                it.copy(recordedSeconds = elapsed)
            }
            updateNotification(rec.copy(recordedSeconds = elapsed), elapsed, null, false)
            val total = rec.durationSeconds.coerceAtLeast(1L)
            if (elapsed >= total) {
                // Keep the notification alive with "Finalizing" while ffmpeg finishes.
                delay(1000L)
            } else {
                delay(1000L)
            }
        }
    }

    private fun combineTsParts(workDir: File, parts: List<File>): File {
        if (parts.size == 1) return parts[0]
        val combined = File(workDir, "combined.ts")
        combined.outputStream().use { out ->
            for (part in parts) {
                part.inputStream().use { input -> input.copyTo(out) }
            }
        }
        return combined
    }

    private suspend fun finalizeToMp4(
        context: Context,
        id: String,
        workDir: File,
        source: File
    ): FinalFile {
        val engine = TanaKosamApp.instance.engine
        val common = listOf(
            "-y", "-hide_banner", "-loglevel", "error", "-nostats",
            "-fflags", "+genpts",
            "-i", source.absolutePath,
            "-map", "0:v:0?", "-map", "0:a:0?",
            "-dn", "-sn", "-c", "copy"
        )
        val mp4 = File(workDir, "final.mp4")
        val mp4Result = engine.runFfmpeg(
            common + listOf(
                "-movflags", "+faststart",
                "-avoid_negative_ts", "make_zero",
                mp4.absolutePath
            ),
            "live-final-$id"
        ) { }
        if (mp4Result.isSuccess && mp4.exists() && mp4.length() > 0L) {
            return FinalFile(mp4, "mp4")
        }

        val mkv = File(workDir, "final.mkv")
        val mkvResult = engine.runFfmpeg(
            common + listOf(mkv.absolutePath),
            "live-final-mkv-$id"
        ) { }
        if (mkvResult.isSuccess && mkv.exists() && mkv.length() > 0L) {
            return FinalFile(mkv, "mkv")
        }

        // Last resort: publish the raw MPEG-TS capture so the recording is not lost.
        val ts = File(workDir, "final.ts")
        if (source.renameTo(ts) || source.copyTo(ts, overwrite = true).let { source.delete(); true }) {
            if (ts.exists() && ts.length() > 0L) return FinalFile(ts, "ts")
        }
        if (source.exists() && source.length() > 0L) return FinalFile(source, "ts")
        throw RuntimeException("Recording could not be converted")
    }

    private fun buildFfmpegArgs(
        context: Context,
        recording: LiveRecording,
        output: File,
        durationSeconds: Double
    ): List<String> {
        val ua = recording.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_UA
        val args = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "warning", "-nostats", "-progress", "pipe:1",
            "-live_start_index", "-1",
            "-user_agent", ua
        )
        if (recording.sourceUrl.startsWith("http://", ignoreCase = true) ||
            recording.sourceUrl.startsWith("https://", ignoreCase = true)
        ) {
            args += listOf("-referer", recording.sourceUrl)
        }
        val cert = File(
            File(context.noBackupFilesDir, "youtubedl-android/packages/python"),
            "usr/etc/tls/cert.pem"
        )
        if (cert.exists()) args += listOf("-ca_file", cert.absolutePath)
        args += listOf("-i", recording.streamUrl)
        args += listOf("-t", String.format(Locale.US, "%.3f", durationSeconds.coerceAtLeast(0.1)))
        args += listOf(
            "-map", "0:v:0?", "-map", "0:a:0?",
            "-dn", "-sn",
            "-c", "copy",
            "-f", "mpegts",
            output.absolutePath
        )
        return args
    }

    private fun failRecording(id: String, message: String) {
        val app = applicationContext
        val now = System.currentTimeMillis()
        val updated = LiveRecordingStore.update(app, id, persist = true) {
            it.copy(
                status = LiveRecordingStatus.FAILED,
                error = message,
                endedAt = now,
                updatedAt = now
            )
        }
        LiveRecordingStorage.cleanupTemp(app, id)
        postStatusNotification(updated?.title ?: "Live recording", message, false)
    }

    private fun markCanceled(id: String, message: String) {
        val app = applicationContext
        val now = System.currentTimeMillis()
        LiveRecordingStore.update(app, id, persist = true) {
            it.copy(
                status = LiveRecordingStatus.CANCELED,
                error = message,
                endedAt = now,
                updatedAt = now
            )
        }
        LiveRecordingStorage.cleanupTemp(app, id)
    }

    private fun finishService() {
        activeId = null
        releaseLocks()
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun acquireLocks(recording: LiveRecording) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val remaining = (recording.endAt - System.currentTimeMillis()).coerceAtLeast(60_000L)
            val timeout = remaining + 15 * 60_000L
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TanaKosam:LiveRecording"
            )?.apply {
                setReferenceCounted(false)
                acquire(timeout)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not acquire wake lock: ${t.message}")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "TanaKosam:LiveRecording"
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not acquire Wi-Fi lock: ${t.message}")
        }
    }

    private fun releaseLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private fun updateNotification(
        recording: LiveRecording,
        elapsedSec: Long,
        startingInSec: Long?,
        stopping: Boolean
    ) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(
                FOREGROUND_NOTIFICATION_ID,
                buildNotification(recording, elapsedSec, startingInSec, stopping)
            )
        } catch (_: Throwable) {
            // Notification permission denied on Android 13+: recording still continues.
        }
    }

    private fun buildNotification(
        recording: LiveRecording?,
        elapsedSec: Long,
        startingInSec: Long?,
        stopping: Boolean
    ): Notification {
        val total = recording?.durationSeconds?.coerceAtLeast(1L) ?: 1L
        val isRecording = recording?.status == LiveRecordingStatus.RECORDING
        val contentTitle = when {
            recording == null -> "Live recording"
            isRecording -> if (stopping) "Stopping live recording" else "Recording live stream"
            else -> "Live recording"
        }
        val contentText = when {
            recording == null -> "Preparing live recording…"
            stopping -> "Saving recording… • ${recording.title}"
            !isRecording -> {
                val wait = startingInSec ?: 0L
                "Starts in ${formatClock(wait)} • ${recording.title}"
            }
            elapsedSec >= total -> "Finalizing recording… • ${recording.title}"
            else -> "${formatClock(elapsedSec)} / ${formatClock(total)} • ${recording.title}"
        }
        val builder = NotificationCompat.Builder(this, RECORDING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(contentTitle)
            .setContentText(contentText.take(160))
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText.take(400)))
            .setOngoing(!stopping)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (isRecording && !stopping && startingInSec == null) {
            val pct = ((elapsedSec.toDouble() / total.toDouble()) * 100.0)
                .toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        } else if (!stopping) {
            builder.setProgress(0, 0, true)
        }
        if (recording != null && !stopping) {
            val stopIntent = Intent(this, LiveRecordingService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_RECORDING_ID, recording.id)
            }
            val stopPending = PendingIntent.getService(
                this,
                5001,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
        }
        return builder.build()
    }

    private fun postStatusNotification(title: String, text: String, success: Boolean) {
        val notification = NotificationCompat.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done
                else android.R.drawable.stat_notify_error
            )
            .setContentTitle(if (success) "Live recording complete" else "Live recording failed")
            .setContentText(text.take(160))
            .setStyle(
                NotificationCompat.BigTextStyle().bigText("$title\n$text".take(400))
            )
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(
                STATUS_NOTIFICATION_BASE + (title + text).hashCode().and(0x0FFFFFFF),
                notification
            )
        } catch (_: Throwable) {
            // Notification permission denied; schedule status is still saved in the app.
        }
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val recording = NotificationChannel(
            RECORDING_CHANNEL_ID,
            "Live recordings",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Ongoing scheduled live stream recordings"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        val status = NotificationChannel(
            STATUS_CHANNEL_ID,
            "Live recording alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Alerts when a scheduled live recording finishes or fails"
        }
        manager.createNotificationChannel(recording)
        manager.createNotificationChannel(status)
    }

    private fun formatClock(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%02d:%02d", m, sec)
        }
    }

    private fun friendlyError(t: Throwable?): String {
        val raw = t?.message.orEmpty()
        val lower = raw.lowercase(Locale.US)
        return when {
            lower.contains("no space") -> "Not enough storage space."
            lower.contains("403") -> "Access denied (403)."
            lower.contains("404") -> "Stream not found (404)."
            lower.contains("timed out") || lower.contains("timeout") -> "Network timed out."
            lower.contains("unable to open") || lower.contains("connection") ||
                lower.contains("failed to resolve") || lower.contains("network") ->
                "Network error. Check your connection."
            lower.contains("404") || lower.contains("not found") -> "Stream not found."
            else -> raw.ifBlank { "Unknown error" }.take(180)
        }
    }

    companion object {
        private const val TAG = "LiveRecordingService"
        const val ACTION_START = "com.tanakosam.downloader.action.LIVE_RECORDING_START"
        const val ACTION_STOP = "com.tanakosam.downloader.action.LIVE_RECORDING_STOP"
        const val ACTION_CANCEL = "com.tanakosam.downloader.action.LIVE_RECORDING_CANCEL"
        const val EXTRA_RECORDING_ID = "com.tanakosam.downloader.extra.LIVE_RECORDING_ID"
        const val RECORDING_CHANNEL_ID = "tanakosam_live_recording"
        const val STATUS_CHANNEL_ID = "tanakosam_live_status"
        const val FOREGROUND_NOTIFICATION_ID = 1002
        private const val STATUS_NOTIFICATION_BASE = 4000
        private const val NO_DATA_RETRY_WINDOW_MS = 60_000L
        private const val RETRY_DELAY_MS = 2_000L
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0 Mobile Safari/537.36"

        fun start(context: Context, recordingId: String) {
            val app = context.applicationContext
            ContextCompat.startForegroundService(
                app,
                Intent(app, LiveRecordingService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_RECORDING_ID, recordingId)
                }
            )
        }

        /** Stops the currently recording stream early and saves what was captured. */
        fun requestStop(context: Context, recordingId: String) {
            val app = context.applicationContext
            runCatching {
                app.startService(
                    Intent(app, LiveRecordingService::class.java).apply {
                        action = ACTION_STOP
                        putExtra(EXTRA_RECORDING_ID, recordingId)
                    }
                )
            }
        }

        /** Stops the currently recording stream and discards the partial recording. */
        fun requestCancel(context: Context, recordingId: String) {
            val app = context.applicationContext
            runCatching {
                app.startService(
                    Intent(app, LiveRecordingService::class.java).apply {
                        action = ACTION_CANCEL
                        putExtra(EXTRA_RECORDING_ID, recordingId)
                    }
                )
            }
        }
    }
}
