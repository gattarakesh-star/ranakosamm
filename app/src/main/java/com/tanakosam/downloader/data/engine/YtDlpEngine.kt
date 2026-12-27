package com.tanakosam.downloader.data.engine

import com.yausername.youtubedl_android.mapper.VideoInfo

interface YtDlpEngine {
    suspend fun initialize(): Result<Unit>
    suspend fun getVideoInfo(url: String): Result<VideoInfo>
    fun isInitialized(): Boolean
    fun version(): String?
}
