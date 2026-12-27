package com.tanakosam.downloader.data.engine

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class YtDlpEngineImpl(private val appContext: Context) : YtDlpEngine {

    private val initMutex = Mutex()
    @Volatile private var initialized = false

    override fun isInitialized(): Boolean = initialized

    override fun version(): String? = try {
        YoutubeDL.getInstance().versionName(appContext)
    } catch (_: Throwable) {
        null
    }

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        initMutex.withLock {
            if (initialized) return@withContext Result.success(Unit)
            runCatching {
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                initialized = true
                Log.i(TAG, "Engine initialized. yt-dlp=${version()}")
                Unit
            }.onFailure {
                Log.e(TAG, "Engine init failed", it)
            }
        }
    }

    override suspend fun getVideoInfo(url: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        runCatching {
            check(initialized) { "Download engine is not initialized yet" }
            val request = YoutubeDLRequest(url)
            request.addOption("--dump-single-json")
            request.addOption("--no-playlist")
            request.addOption("--skip-download")
            YoutubeDL.getInstance().getInfo(request)
        }.onFailure {
            Log.e(TAG, "getVideoInfo failed for $url", it)
        }
    }

    companion object {
        private const val TAG = "YtDlpEngine"
    }
}
