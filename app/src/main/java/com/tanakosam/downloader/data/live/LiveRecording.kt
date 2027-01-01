package com.tanakosam.downloader.data.live

enum class LiveRecordingStatus { SCHEDULED, RECORDING, COMPLETED, FAILED, CANCELED }

data class LiveRecording(
    val id: String,
    /** The link the user pasted (used for Referer and as the original source). */
    val sourceUrl: String,
    /** The selected HLS variant/media playlist URL handed to ffmpeg. */
    val streamUrl: String,
    val title: String,
    val formatLabel: String,
    val userAgent: String? = null,
    val startAt: Long,
    val durationSeconds: Long,
    val endAt: Long,
    val status: LiveRecordingStatus = LiveRecordingStatus.SCHEDULED,
    /** Seconds recorded so far (kept in memory while recording, persisted on status changes). */
    val recordedSeconds: Long = 0L,
    val outputPath: String? = null,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val endedAt: Long? = null
) {
    val progress: Float
        get() {
            if (status == LiveRecordingStatus.COMPLETED) return 1f
            if (durationSeconds <= 0L) return 0f
            return (recordedSeconds.toFloat() / durationSeconds.toFloat()).coerceIn(0f, 1f)
        }
}
