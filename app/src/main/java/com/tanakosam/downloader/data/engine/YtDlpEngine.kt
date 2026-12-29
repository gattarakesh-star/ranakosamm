package com.tanakosam.downloader.data.engine

import com.tanakosam.downloader.domain.model.VideoMeta
import com.yausername.youtubedl_android.YoutubeDLRequest

data class DownloadProgress(
    val percent: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speed: String = "",
    val eta: String = "",
    val line: String = ""
)

interface YtDlpEngine {
    suspend fun initialize(): Result<Unit>
    suspend fun getVideoMeta(url: String): Result<VideoMeta>
    suspend fun download(
        request: YoutubeDLRequest,
        processId: String,
        onProgress: (DownloadProgress) -> Unit
    ): Result<String>
    fun cancel(processId: String): Boolean
    fun isInitialized(): Boolean
    fun isAria2cAvailable(): Boolean = false
    /** Absolute path of the bundled aria2c binary, or null to fall back to the built-in downloader. */
    fun aria2cDownloaderPath(): String? = null
    /** Full `--downloader-args` value (including the `aria2c:` prefix) for the bundled aria2c. */
    fun aria2cDownloaderArgs(): String? = null
    fun version(): String?
    fun setCookies(content: String): Result<Unit>
    fun hasCookies(): Boolean
}
