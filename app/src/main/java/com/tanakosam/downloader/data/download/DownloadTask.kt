package com.tanakosam.downloader.data.download

enum class DownloadStatus { QUEUED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELED }

data class DownloadTask(
    val id: String,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val formatId: String?,
    val formatLabel: String,
    val isAudioOnly: Boolean,
    val audioFormat: String? = null, // mp3/m4a/wav or null
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Float = 0f,
    val speed: String = "",
    val eta: String = "",
    val downloadedText: String = "",
    val outputPath: String? = null,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    // Transient fast-download info from the selected FormatOption (not persisted): lets
    // supported sites download directly without starting yt-dlp. Retried tasks after an app
    // restart fall back to the regular yt-dlp path.
    val mediaUrl: String? = null,
    val mediaAudioUrl: String? = null,
    val mediaIsHls: Boolean = false,
    val mediaUserAgent: String? = null,
    val mediaSourceCodec: String? = null,
    val mediaExt: String? = null,
    val durationSeconds: Long? = null,
    // Cloud (GitHub Actions / Oracle worker) jobs keep these extra fields in prefs only.
    val isCloud: Boolean = false,
    val cloudJobId: String? = null,
    val cloudRoute: String? = null,
    val cloudMessage: String? = null,
    val cloudSizeHint: Long = 0L,
    val cloudDirectExt: String? = null
)
