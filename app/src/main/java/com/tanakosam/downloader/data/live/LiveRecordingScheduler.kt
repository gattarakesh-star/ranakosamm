package com.tanakosam.downloader.data.live

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.tanakosam.downloader.data.live.service.LiveRecordingService

/**
 * Schedules exact, doze-safe alarms for live recordings and restores them after reboots or
 * app updates. The alarm targets [LiveRecordingAlarmReceiver], which starts the foreground
 * recording service.
 */
object LiveRecordingScheduler {
    private const val TAG = "LiveRecScheduler"
    const val ACTION_START_RECORDING = "com.tanakosam.downloader.action.START_LIVE_RECORDING"
    const val EXTRA_RECORDING_ID = "com.tanakosam.downloader.extra.LIVE_RECORDING_ID"
    /** A recording may begin this late after the scheduled instant (alarm delivery jitter). */
    const val START_GRACE_MS = 30_000L

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, LiveRecordingAlarmReceiver::class.java).apply {
            action = ACTION_START_RECORDING
            putExtra(EXTRA_RECORDING_ID, id)
        }
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun schedule(context: Context, recording: LiveRecording): Boolean {
        if (recording.status != LiveRecordingStatus.SCHEDULED) return false
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        val pi = pendingIntent(app, recording.id)
        val triggerAt = recording.startAt.coerceAtLeast(System.currentTimeMillis() + 50L)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                // Exact alarm access is off. Fall back to a doze-safe inexact alarm so the
                // recording can still happen, while the UI prompts the user to grant exact
                // alarm access for precise timing.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                Log.w(TAG, "Exact alarm access missing; scheduled inexact for ${recording.id}")
                false
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                Log.i(TAG, "Scheduled exact live recording ${recording.id} at $triggerAt")
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Exact alarm failed, falling back to inexact: ${t.message}")
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
            false
        }
    }

    fun cancel(context: Context, id: String) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = pendingIntent(app, id)
        runCatching { am.cancel(pi) }
        runCatching { pi.cancel() }
    }

    /**
     * Re-registers pending schedules (and resolves missed/interrupted ones). Safe to call on
     * app start, boot, and app update.
     */
    fun restoreAll(context: Context) {
        val app = context.applicationContext
        LiveRecordingStore.init(app)
        val now = System.currentTimeMillis()
        val list = LiveRecordingStore.snapshot(app)

        // Any recording left in RECORDING while no service is alive was interrupted by a
        // process kill / reboot / app update. Its partial temp file cannot be resumed safely.
        for (rec in list) {
            when (rec.status) {
                LiveRecordingStatus.SCHEDULED -> {
                    when {
                        rec.startAt > now -> schedule(app, rec)
                        rec.endAt <= now -> {
                            LiveRecordingStore.update(app, rec.id) {
                                it.copy(
                                    status = LiveRecordingStatus.FAILED,
                                    error = "Scheduled time passed while the app was not running.",
                                    updatedAt = now
                                )
                            }
                            LiveRecordingStorage.cleanupTemp(app, rec.id)
                        }
                        now - rec.startAt <= START_GRACE_MS -> schedule(app, rec)
                        else -> {
                            LiveRecordingStore.update(app, rec.id) {
                                it.copy(
                                    status = LiveRecordingStatus.FAILED,
                                    error = "Missed the scheduled start time.",
                                    updatedAt = now
                                )
                            }
                            LiveRecordingStorage.cleanupTemp(app, rec.id)
                        }
                    }
                }
                LiveRecordingStatus.RECORDING -> {
                    LiveRecordingStore.update(app, rec.id) {
                        it.copy(
                            status = LiveRecordingStatus.FAILED,
                            error = "Recording was interrupted (the app was closed or the device restarted).",
                            updatedAt = now,
                            endedAt = now
                        )
                    }
                    LiveRecordingStorage.cleanupTemp(app, rec.id)
                }
                else -> Unit
            }
        }
    }

    /** Immediately triggers the service for a recording whose start time is due. */
    fun triggerNow(context: Context, id: String) {
        val app = context.applicationContext
        runCatching {
            androidx.core.content.ContextCompat.startForegroundService(
                app,
                Intent(app, LiveRecordingService::class.java).apply {
                    action = LiveRecordingService.ACTION_START
                    putExtra(EXTRA_RECORDING_ID, id)
                }
            )
        }
    }
}
