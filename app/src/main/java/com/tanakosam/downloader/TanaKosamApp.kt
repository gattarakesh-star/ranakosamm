package com.tanakosam.downloader

import android.app.Application
import android.util.Log
import com.tanakosam.downloader.data.engine.YtDlpEngine
import com.tanakosam.downloader.data.engine.YtDlpEngineImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TanaKosamApp : Application() {

    lateinit var engine: YtDlpEngine
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        instance = this
        engine = YtDlpEngineImpl(applicationContext)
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
