package com.tanakosam.downloader.domain.model

data class PlaylistEntry(
    val id: String?,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val durationSeconds: Long?
)

data class VideoMeta(
    val url: String,
    val id: String?,
    val title: String,
    val thumbnail: String?,
    val uploader: String?,
    val durationSeconds: Long?,
    val formats: List<FormatOption>,
    /** True when this is a playlist link; formats then apply to every entry. */
    val isPlaylist: Boolean = false,
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    /** True when the link is a live HLS (m3u8) stream that can be scheduled for recording. */
    val isLive: Boolean = false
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
    val isImage: Boolean = false,
    /**
     * Direct media URL(s) captured during fast analysis so the download can start natively
     * without launching yt-dlp and repeating extraction. Null means fall back to yt-dlp.
     * For audio-only or combined single-stream options only [mediaUrl] is set; for
     * video+audio merges [mediaUrl] is the video stream and [mediaAudioUrl] the audio stream.
     */
    val mediaUrl: String? = null,
    val mediaAudioUrl: String? = null,
    /** True when [mediaUrl] is an HLS playlist that should be fetched/remuxed by ffmpeg. */
    val mediaIsHls: Boolean = false,
    /** User-Agent to send when downloading the direct media URL. */
    val mediaUserAgent: String? = null,
    /** Source audio codec (e.g. mp4a.40.2 / opus) used to choose copy vs transcode. */
    val mediaSourceCodec: String? = null
)
