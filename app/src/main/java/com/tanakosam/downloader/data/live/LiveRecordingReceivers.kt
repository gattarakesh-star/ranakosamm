package com.tanakosam.downloader.data.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.tanakosam.downloader.data.live.service.LiveRecordingService

/** Exact-alarm target: hands the scheduled recording over to the foreground service. */
class LiveRecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra(LiveRecordingScheduler.EXTRA_RECORDING_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        val app = context.applicationContext
        LiveRecordingStore.init(app)
        val recording = LiveRecordingStore.get(app, id) ?: return
        if (recording.status != LiveRecordingStatus.SCHEDULED) return
        try {
            LiveRecordingService.start(app, id)
        } catch (t: Throwable) {
            Log.e("LiveRecordingAlarm", "Could not start recording service: ${t.message}", t)
            LiveRecordingStore.update(app, id) { rec ->
                rec.copy(
                    status = LiveRecordingStatus.FAILED,
                    error = "Could not start background recording. Open the app and try again.",
                    updatedAt = System.currentTimeMillis()
                )
            }
        }
    }
}

/** Restores scheduled exact alarms after reboot, quick boot, or an app update. */
class LiveRecordingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                LiveRecordingScheduler.restoreAll(context.applicationContext)
            }
        }
    }
}
