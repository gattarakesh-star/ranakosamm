package com.tanakosam.downloader.ui.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.data.drive.DriveUploadState
import com.tanakosam.downloader.data.drive.UploadStatus
import com.tanakosam.downloader.data.live.LiveRecording
import com.tanakosam.downloader.data.live.LiveRecordingPermissions
import com.tanakosam.downloader.data.live.LiveRecordingStatus
import com.tanakosam.downloader.ui.common.formatBytes
import com.tanakosam.downloader.ui.common.outputFileSizeBytes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

@Composable
fun LiveReliabilityBanners() {
    val context = LocalContext.current
    val permissions = rememberLiveRecordingPermissions()
    val state = permissions.state
    if (state.exactAlarm && state.ignoringBattery && state.notifications) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.exactAlarm) {
            ReliabilityWarningCard(
                text = "Exact alarms are off. Scheduled recordings may start late while the phone is idle.",
                actionLabel = "Allow exact alarms",
                onAction = { LiveRecordingPermissions.openExactAlarmSettings(context) }
            )
        }
        if (!state.ignoringBattery) {
            ReliabilityWarningCard(
                text = "Battery optimization can interrupt recordings while the screen is off.",
                actionLabel = "Disable optimization",
                onAction = { LiveRecordingPermissions.requestIgnoreBatteryOptimizations(context) }
            )
        }
        if (!state.notifications) {
            ReliabilityWarningCard(
                text = "Notifications are off. Allow them to see and control live recordings.",
                actionLabel = "Notification settings",
                onAction = { LiveRecordingPermissions.openNotificationSettings(context) }
            )
        }
    }
}

@Composable
fun LiveRecordingCard(
    recording: LiveRecording,
    nowMs: Long,
    uploadState: DriveUploadState?,
    onEdit: () -> Unit,
    onCancelSchedule: () -> Unit,
    onStopAndSave: () -> Unit,
    onCancelRecording: () -> Unit,
    onDelete: () -> Unit,
    onUploadToDrive: (allowMetered: Boolean) -> Unit,
    onDismissMobilePrompt: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val outputSize = remember(recording.outputPath, recording.status) {
        if (recording.status == LiveRecordingStatus.COMPLETED) {
            outputFileSizeBytes(context, recording.outputPath)
        } else null
    }
    val status = recording.status
    val isActive = status == LiveRecordingStatus.SCHEDULED ||
        status == LiveRecordingStatus.RECORDING
    val statusColor = when (status) {
        LiveRecordingStatus.COMPLETED -> colors.primary
        LiveRecordingStatus.FAILED -> colors.error
        LiveRecordingStatus.CANCELED -> colors.onSurfaceVariant
        else -> colors.secondary
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(17.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.primaryContainer,
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            when (status) {
                                LiveRecordingStatus.SCHEDULED -> Icons.Default.Schedule
                                LiveRecordingStatus.RECORDING -> Icons.Default.Download
                                LiveRecordingStatus.COMPLETED -> Icons.Default.CheckCircle
                                LiveRecordingStatus.FAILED -> Icons.Default.ErrorOutline
                                LiveRecordingStatus.CANCELED -> Icons.Default.Close
                            },
                            contentDescription = null,
                            tint = colors.primary
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        recording.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${recording.formatLabel} • Live recording",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            if (status == LiveRecordingStatus.SCHEDULED || status == LiveRecordingStatus.RECORDING) {
                Spacer(Modifier.height(14.dp))
                val progress = when (status) {
                    LiveRecordingStatus.SCHEDULED -> {
                        val wait = recording.startAt - nowMs
                        if (wait > 0L) {
                            val total = (recording.endAt - recording.startAt).coerceAtLeast(1L)
                            1f - (wait.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        } else 1f
                    }
                    else -> (recording.recordedSeconds.toFloat() /
                        recording.durationSeconds.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                }
                LinearProgressIndicator(
                    progress = progress,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp),
                    color = colors.primary,
                    trackColor = colors.surfaceVariant
                )
                Spacer(Modifier.height(10.dp))
            }

            val statusText = when (status) {
                LiveRecordingStatus.SCHEDULED -> {
                    val waitMs = recording.startAt - nowMs
                    val startsIn = if (waitMs > 0L) {
                        "Starts in ${formatClock(ceil(waitMs / 1000.0).toLong())}"
                    } else {
                        "Starting now…"
                    }
                    "$startsIn • ${formatDateTime(recording.startAt)}\n" +
                        "Records ${formatClock(recording.durationSeconds)} • ends ${formatTime(recording.endAt)}"
                }
                LiveRecordingStatus.RECORDING -> {
                    val elapsed = maxOf(
                        recording.recordedSeconds,
                        ((nowMs - (recording.startedAt ?: recording.startAt)) / 1000L)
                            .coerceIn(0L, recording.durationSeconds)
                    )
                    "Recording • ${formatClock(elapsed)} / ${formatClock(recording.durationSeconds)}\n" +
                        "Screen can stay off • keep internet on"
                }
                LiveRecordingStatus.COMPLETED -> {
                    val size = if (outputSize != null && outputSize > 0) {
                        " • ${formatBytes(outputSize)}"
                    } else ""
                    "Completed • ${formatClock(recording.recordedSeconds.coerceAtLeast(0L))} saved$size"
                }
                LiveRecordingStatus.FAILED -> "Failed: ${recording.error.orEmpty()}"
                LiveRecordingStatus.CANCELED -> recording.error?.takeIf { it.isNotBlank() } ?: "Canceled"
            }
            Text(
                statusText,
                fontSize = 12.sp,
                color = statusColor,
                lineHeight = 18.sp
            )

            if (status == LiveRecordingStatus.SCHEDULED || status == LiveRecordingStatus.RECORDING) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Saves to Downloads/TanaKosam",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant
                )
            }

            if (status == LiveRecordingStatus.COMPLETED) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Downloads/TanaKosam",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(10.dp))
                Divider(color = colors.outlineVariant)
                when (uploadState?.status) {
                    UploadStatus.UPLOADING -> {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Uploading to Drive",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${uploadState.progress.toInt()}%",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.primary
                            )
                        }
                        Spacer(Modifier.height(7.dp))
                        LinearProgressIndicator(
                            progress = (uploadState.progress / 100f).coerceIn(0f, 1f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp),
                            color = colors.primary,
                            trackColor = colors.surfaceVariant
                        )
                    }
                    UploadStatus.UPLOADED -> {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.CloudDone,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "Uploaded to Google Drive",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary
                            )
                        }
                        uploadState.remotePath?.takeIf { it.isNotBlank() }?.let { remote ->
                            Spacer(Modifier.height(3.dp))
                            Text(
                                remote,
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    UploadStatus.NEEDS_MOBILE_CONFIRMATION -> {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Upload paused — mobile data is on",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            uploadState.error ?: "Uploading to Google Drive will use your internet data.",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = colors.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onDismissMobilePrompt) { Text("Not now") }
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(Icons.Default.CloudUpload, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Use mobile data")
                            }
                        }
                    }
                    UploadStatus.FAILED -> {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Upload failed: ${uploadState.error.orEmpty()}",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = colors.error,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(Icons.Default.CloudUpload, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Retry upload")
                            }
                        }
                    }
                    null -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(Icons.Default.CloudUpload, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Upload to Drive")
                            }
                        }
                    }
                }
            }

            if (isActive || status == LiveRecordingStatus.COMPLETED ||
                status == LiveRecordingStatus.FAILED || status == LiveRecordingStatus.CANCELED
            ) {
                Spacer(Modifier.height(8.dp))
                Divider(color = colors.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    when (status) {
                        LiveRecordingStatus.SCHEDULED -> {
                            TextButton(onClick = onEdit) {
                                Icon(Icons.Default.Edit, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Edit")
                            }
                            TextButton(onClick = onCancelSchedule) {
                                Icon(Icons.Default.Close, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Cancel")
                            }
                        }
                        LiveRecordingStatus.RECORDING -> {
                            TextButton(onClick = onStopAndSave) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Stop & save")
                            }
                            TextButton(onClick = onCancelRecording) {
                                Icon(Icons.Default.Close, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Cancel")
                            }
                        }
                        LiveRecordingStatus.COMPLETED -> {
                            TextButton(onClick = onDelete) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Remove")
                            }
                        }
                        LiveRecordingStatus.FAILED,
                        LiveRecordingStatus.CANCELED -> {
                            TextButton(onClick = onDelete) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null)
                                Spacer(Modifier.width(5.dp))
                                Text("Delete")
                            }
                        }
                    }
                }
            }
        }
    }
}

fun liveStatusSortOrder(status: LiveRecordingStatus): Int = when (status) {
    LiveRecordingStatus.RECORDING -> 0
    LiveRecordingStatus.SCHEDULED -> 1
    LiveRecordingStatus.COMPLETED -> 2
    LiveRecordingStatus.FAILED -> 3
    LiveRecordingStatus.CANCELED -> 4
}

fun formatClock(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600L
    val m = (s % 3600L) / 60L
    val sec = s % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
    } else {
        String.format(Locale.US, "%02d:%02d", m, sec)
    }
}

private fun formatDateTime(ms: Long): String =
    SimpleDateFormat("EEE, d MMM • h:mm a", Locale.getDefault()).format(Date(ms))

private fun formatTime(ms: Long): String =
    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ms))
