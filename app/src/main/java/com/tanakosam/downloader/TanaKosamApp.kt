package com.tanakosam.downloader

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.tanakosam.downloader.data.cloud.CloudManager
import com.tanakosam.downloader.data.db.AppDatabase
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.data.engine.FastLinkAnalyzer
import com.tanakosam.downloader.data.engine.YtDlpEngine
import com.tanakosam.downloader.data.engine.YtDlpEngineImpl
import com.tanakosam.downloader.data.live.LiveRecordingScheduler
import com.tanakosam.downloader.data.live.LiveRecordingStore
import com.tanakosam.downloader.data.settings.AppIconManager
import com.tanakosam.downloader.data.settings.SettingsRepository
import com.tanakosam.downloader.data.stats.InstallTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TanaKosamApp : Application() {

    lateinit var engine: YtDlpEngine
        private set
    lateinit var settings: SettingsRepository
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        instance = this
        engine = YtDlpEngineImpl(applicationContext)
        settings = SettingsRepository(applicationContext)
        AppIconManager.sync(applicationContext)
        DownloadManager.init(applicationContext)
        DriveManager.init(applicationContext)
        CloudManager.init(applicationContext)
        LiveRecordingStore.init(applicationContext)
        runCatching { LiveRecordingScheduler.restoreAll(applicationContext) }
            .onFailure { Log.w("TanaKosamApp", "Live schedule restore failed: ${it.message}") }
        appScope.launch {
            DriveManager.refreshStatus()
        }
        appScope.launch(Dispatchers.IO) {
            runCatching { FastLinkAnalyzer.prewarmTwitterGuestToken() }
        }
        appScope.launch {
            InstallTracker.pingIfNeeded(applicationContext)
        }
        appScope.launch {
            val result = engine.initialize()
            result.onSuccess {
                Log.i(TAG, "yt-dlp engine ready, version=${engine.version()}")
            }.onFailure {
                Log.e(TAG, "yt-dlp engine init failed", it)
            }
        }
    }

    companion object {
        private const val TAG = "TanaKosamApp"
        lateinit var instance: TanaKosamApp
            private set
    }
}
