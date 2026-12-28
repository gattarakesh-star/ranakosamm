package com.tanakosam.downloader.domain.model

data class VideoMeta(
    val url: String,
    val id: String?,
    val title: String,
    val thumbnail: String?,
    val uploader: String?,
    val durationSeconds: Long?,
    val formats: List<FormatOption>
)

data class FormatOption(
    val formatId: String,
    val label: String,
    val ext: String?,
    val height: Int?,
    val vcodec: String?,
    val acodec: String?,
    val fileSizeBytes: Long?,
    val isAudioOnly: Boolean,
    val isVideoOnly: Boolean,
    /** True when fileSizeBytes is an estimate (from bitrate/duration or a converted audio size). */
    val sizeIsEstimate: Boolean = false,
    /** True for photo options from image posts (Instagram etc.); formatId carries the image URL. */
    val isImage: Boolean = false
)
