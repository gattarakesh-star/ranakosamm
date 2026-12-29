package com.tanakosam.downloader.data.drive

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

/**
 * Keeps the app process (and rclone's OAuth callback server on 127.0.0.1:53682) alive while
 * the user finishes Google sign-in in the browser. Without a foreground service Android can
 * freeze/kill the backgrounded app, so Google's redirect back to localhost fails with
 * "site can't be reached".
 */
class DriveAuthService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Google Drive sign-in")
            .setContentText("Finish signing in with Google in your browser, then return to Tana Kosam.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Google Drive sign-in",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Keeps Google sign-in alive while you use the browser" }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "tanakosam_drive_auth"
        const val NOTIFICATION_ID = 1002
    }
}
