package com.tanakosam.downloader.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.data.cloud.CloudManager
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadStatus
import com.tanakosam.downloader.data.download.DownloadTask
import com.tanakosam.downloader.data.drive.DriveAuthState
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.data.drive.DriveUploadState
import com.tanakosam.downloader.data.drive.UploadStatus
import com.tanakosam.downloader.data.live.LiveRecording
import com.tanakosam.downloader.data.live.LiveRecordingScheduler
import com.tanakosam.downloader.data.live.LiveRecordingStatus
import com.tanakosam.downloader.data.live.LiveRecordingStorage
import com.tanakosam.downloader.data.live.LiveRecordingStore
import com.tanakosam.downloader.data.live.service.LiveRecordingService
import com.tanakosam.downloader.ui.common.DriveConnectDialog
import com.tanakosam.downloader.ui.common.formatBytes
import com.tanakosam.downloader.ui.common.outputFileSizeBytes
import com.tanakosam.downloader.ui.live.LiveRecordingCard
import com.tanakosam.downloader.ui.live.LiveReliabilityBanners
import com.tanakosam.downloader.ui.live.ScheduleLiveRecordingDialog
import com.tanakosam.downloader.ui.live.liveStatusSortOrder
import kotlinx.coroutines.delay

private data class PendingDriveUpload(
    val taskId: String,
    val path: String,
    val allowMetered: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(onBack: () -> Unit) {

    val localTasks by DownloadManager.tasks.collectAsState()
    val cloudTasks by CloudManager.tasks.collectAsState()
    val uploads by DriveManager.uploads.collectAsState()
    val driveAuth by DriveManager.auth.collectAsState()
    val liveRecordings by LiveRecordingStore.recordings.collectAsState()
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tasks = remember(localTasks, cloudTasks) {
        (localTasks + cloudTasks).sortedByDescending { it.createdAt }
    }
    val sortedRecordings = remember(liveRecordings) {
        liveRecordings.sortedWith(
            compareBy<LiveRecording> { liveStatusSortOrder(it.status) }
                .thenBy { if (it.status == LiveRecordingStatus.SCHEDULED ||
                    it.status == LiveRecordingStatus.RECORDING) it.startAt
                else -it.updatedAt }
        )
    }
    val hasLiveActive = liveRecordings.any {
        it.status == LiveRecordingStatus.SCHEDULED ||
            it.status == LiveRecordingStatus.RECORDING
    }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasLiveActive) {
        while (true) {
            nowMs = System.currentTimeMillis()
            if (!hasLiveActive) break
            delay(1000L)
        }
    }

    var pendingDriveUpload by remember { mutableStateOf<PendingDriveUpload?>(null) }
    var editingLive by remember { mutableStateOf<LiveRecording?>(null) }
    var cancelRecordingConfirm by remember { mutableStateOf<LiveRecording?>(null) }

    fun cancelScheduledLive(rec: LiveRecording) {
        LiveRecordingScheduler.cancel(context, rec.id)
        val now = System.currentTimeMillis()
        LiveRecordingStore.update(context, rec.id) {
            it.copy(
                status = LiveRecordingStatus.CANCELED,
                error = "Canceled by user.",
                updatedAt = now,
                endedAt = now
            )
        }
        LiveRecordingStorage.cleanupTemp(context, rec.id)
    }

    fun deleteLive(rec: LiveRecording) {
        if (rec.status == LiveRecordingStatus.SCHEDULED) {
            LiveRecordingScheduler.cancel(context, rec.id)
            LiveRecordingStorage.cleanupTemp(context, rec.id)
        }
        LiveRecordingStore.remove(context, rec.id)
    }

    // Once Google sign-in succeeds, automatically upload the task the user tapped.
    LaunchedEffect(driveAuth, pendingDriveUpload) {
        val req = pendingDriveUpload
        if (req != null && driveAuth is DriveAuthState.Success) {
            pendingDriveUpload = null
            DriveManager.upload(req.taskId, req.path, allowMetered = req.allowMetered)
        }
    }

    fun requestDriveUpload(taskId: String, path: String, allowMetered: Boolean = false) {
        if (DriveManager.hasConfig()) {
            DriveManager.upload(taskId, path, allowMetered = allowMetered)
        } else {
            if (driveAuth is DriveAuthState.Success || driveAuth is DriveAuthState.Error) {
                DriveManager.resetAuthState()
            }
            pendingDriveUpload = PendingDriveUpload(taskId, path, allowMetered)
            DriveManager.startBrowserAuth()
        }
    }

    // After a local "Download now" finishes, show a simple completion message. Upload to
    // Drive stays available from the completed download card.
    var completionPromptTask by remember { mutableStateOf<DownloadTask?>(null) }
    val wasActive = remember { mutableSetOf<String>() }
    val promptedIds = remember { mutableSetOf<String>() }
    LaunchedEffect(localTasks, completionPromptTask) {
        localTasks.forEach { t ->
            if (!t.isCloud && (t.status == DownloadStatus.QUEUED ||
                    t.status == DownloadStatus.RUNNING ||
                    t.status == DownloadStatus.PAUSED)
            ) {
                wasActive += t.id
            }
        }
        if (completionPromptTask == null) {
            val finished = localTasks
                .filter {
                    !it.isCloud &&
                        it.status == DownloadStatus.COMPLETED &&
                        it.id in wasActive &&
                        it.id !in promptedIds &&
                        !it.outputPath.isNullOrBlank()
                }
                .minByOrNull { it.createdAt }
            if (finished != null) {
                promptedIds += finished.id
                completionPromptTask = finished
            }
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Downloads",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            buildString {
                                append("${tasks.size} download tasks")
                                if (liveRecordings.isNotEmpty()) {
                                    append(" • ${liveRecordings.size} live")
                                }
                            },
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.Default.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.background
                )
            )
        }
    ) { padding ->

        if (tasks.isEmpty() && liveRecordings.isEmpty()) {

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = colors.primaryContainer,
                        modifier = Modifier.size(100.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Download,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(48.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(22.dp))

                    Text(
                        "No downloads yet",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(Modifier.height(8.dp))

                    Text(
                        "Your downloads will appear here. Start by analyzing a video and choosing your preferred quality.",
                        fontSize = 14.sp,
                        color = colors.onSurfaceVariant,
                        lineHeight = 21.sp
                    )
                }
            }

        } else {

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(
                    horizontal = 18.dp,
                    vertical = 14.dp
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {

                if (sortedRecordings.isNotEmpty()) {
                    if (hasLiveActive) {
                        item(key = "live-banners") {
                            LiveReliabilityBanners()
                        }
                    }
                    item(key = "live-header") {
                        Column {
                            Text(
                                "Scheduled live recordings",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "Runs in the background with the screen off. Keep internet on.",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    items(
                        items = sortedRecordings,
                        key = { "live:${it.id}" }
                    ) { rec ->
                        LiveRecordingCard(
                            recording = rec,
                            nowMs = nowMs,
                            uploadState = uploads[rec.id],
                            onEdit = { editingLive = rec },
                            onCancelSchedule = { cancelScheduledLive(rec) },
                            onStopAndSave = {
                                LiveRecordingService.requestStop(context, rec.id)
                            },
                            onCancelRecording = { cancelRecordingConfirm = rec },
                            onDelete = { deleteLive(rec) },
                            onUploadToDrive = { allowMetered ->
                                rec.outputPath?.takeIf { it.isNotBlank() }?.let { path ->
                                    requestDriveUpload(rec.id, path, allowMetered)
                                }
                            },
                            onDismissMobilePrompt = {
                                DriveManager.clearUploadPrompt(rec.id)
                            }
                        )
                    }
                }

                if (tasks.isNotEmpty() && sortedRecordings.isNotEmpty()) {
                    item(key = "downloads-header") {
                        Text(
                            "Downloads",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }

                items(
                    items = tasks,
                    key = { "task:${it.id}" }
                ) { task ->

                    val outputSize = remember(
                        task.outputPath,
                        task.status,
                        task.isCloud
                    ) {
                        if (!task.isCloud && task.status == DownloadStatus.COMPLETED) {
                            outputFileSizeBytes(
                                context,
                                task.outputPath
                            )
                        } else {
                            null
                        }
                    }

                    DownloadTaskCard(
                        title = task.title,
                        format = task.formatLabel,
                        status = task.status,
                        progress = task.progress,
                        speed = task.speed,
                        eta = task.eta,
                        downloadedText = task.downloadedText,
                        error = task.error,
                        outputPath = task.outputPath,
                        outputSize = outputSize,
                        isCloud = task.isCloud,
                        cloudRoute = task.cloudRoute,
                        cloudMessage = task.cloudMessage,
                        onPause = {
                            DownloadManager.pause(context, task.id)
                        },
                        onResume = {
                            DownloadManager.resume(context, task.id)
                        },
                        onCancel = {
                            DownloadManager.cancel(task.id)
                        },
                        onRetry = {
                            if (task.isCloud) {
                                CloudManager.retry(task.id)
                            } else {
                                DownloadManager.retry(context, task.id)
                            }
                        },
                        onRemoveCloud = {
                            CloudManager.remove(task.id)
                        },
                        onDelete = {
                            if (task.isCloud) {
                                CloudManager.remove(task.id)
                            } else {
                                DownloadManager.delete(context, task.id)
                            }
                        },
                        uploadState = uploads[task.id],
                        onUploadToDrive = { allowMetered ->
                            task.outputPath?.takeIf { it.isNotBlank() }?.let { path ->
                                requestDriveUpload(task.id, path, allowMetered)
                            }
                        },
                        onDismissMobilePrompt = {
                            DriveManager.clearUploadPrompt(task.id)
                        }
                    )
                }
            }
        }
    }

    if (pendingDriveUpload != null) {
        DriveConnectDialog(onCancel = { pendingDriveUpload = null })
    }

    editingLive?.let { rec ->
        ScheduleLiveRecordingDialog(
            sourceUrl = rec.sourceUrl,
            streamUrl = rec.streamUrl,
            defaultTitle = rec.title,
            formatLabel = rec.formatLabel,
            userAgent = rec.userAgent,
            initial = rec,
            onDismiss = { editingLive = null },
            onSaved = { editingLive = null }
        )
    }

    cancelRecordingConfirm?.let { rec ->
        AlertDialog(
            onDismissRequest = { cancelRecordingConfirm = null },
            title = { Text("Cancel live recording?") },
            text = {
                Text("The recording in progress will stop and the partial clip will be discarded.")
            },
            confirmButton = {
                TextButton(onClick = {
                    cancelRecordingConfirm = null
                    LiveRecordingService.requestCancel(context, rec.id)
                }) {
                    Text("Discard recording")
                }
            },
            dismissButton = {
                TextButton(onClick = { cancelRecordingConfirm = null }) {
                    Text("Keep recording")
                }
            }
        )
    }

    completionPromptTask?.let { task ->
        AlertDialog(
            onDismissRequest = { completionPromptTask = null },
            title = { Text("Download complete") },
            text = {
                Text("\"${task.title}\" is saved on your device.")
            },
            confirmButton = {
                TextButton(onClick = { completionPromptTask = null }) {
                    Text("Done")
                }
            }
        )
    }
}

@Composable
private fun DownloadTaskCard(
    title: String,
    format: String,
    status: DownloadStatus,
    progress: Float,
    speed: String,
    eta: String,
    downloadedText: String = "",
    error: String?,
    outputPath: String?,
    outputSize: Long?,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit = {},
    isCloud: Boolean = false,
    cloudRoute: String? = null,
    cloudMessage: String? = null,
    onRemoveCloud: () -> Unit = {},
    uploadState: DriveUploadState? = null,
    onUploadToDrive: (allowMetered: Boolean) -> Unit = {},
    onDismissMobilePrompt: () -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme

    val isActive = status == DownloadStatus.RUNNING ||
            status == DownloadStatus.QUEUED ||
            status == DownloadStatus.PAUSED
    // Local yt-dlp spends a few seconds extracting the link before the first progress line.
    // Show an indeterminate bar during that wait instead of a frozen "0%" bar.
    val awaitingStart = !isCloud && status == DownloadStatus.RUNNING && progress <= 0f

    val routeLabel = when (cloudRoute) {
        "github" -> "GitHub"
        "oracle" -> "Oracle"
        else -> "Cloud"
    }

    val displayFormat = if (isCloud) "$format • Cloud ($routeLabel)" else format

    val statusColor = when (status) {
        DownloadStatus.COMPLETED -> colors.primary
        DownloadStatus.FAILED -> colors.error
        DownloadStatus.CANCELED -> colors.onSurfaceVariant
        else -> colors.secondary
    }

    val statusText = if (isCloud) {
        when (status) {
            DownloadStatus.QUEUED ->
                cloudMessage?.takeIf { it.isNotBlank() } ?: "Queued on $routeLabel cloud"

            DownloadStatus.RUNNING ->
                "${progress.toInt()}% • ${cloudMessage?.takeIf { it.isNotBlank() } ?: "Working on $routeLabel cloud"}"

            DownloadStatus.COMPLETED ->
                cloudMessage?.takeIf { it.isNotBlank() } ?: "Uploaded to Google Drive"

            DownloadStatus.FAILED ->
                "Failed: ${error.orEmpty()}"

            DownloadStatus.CANCELED -> "Canceled"

            DownloadStatus.PAUSED -> "Paused"
        }
    } else {
        when (status) {
            DownloadStatus.QUEUED -> "Waiting in queue"

            DownloadStatus.RUNNING ->
                if (awaitingStart) {
                    "Starting download…"
                } else {
                    "${progress.toInt()}% • ${speed.ifBlank { "Downloading" }} • ETA ${eta.ifBlank { "--" }}"
                }

            DownloadStatus.COMPLETED ->
                if (outputSize != null && outputSize > 0) {
                    "Completed • ${formatBytes(outputSize)}"
                } else {
                    "Completed"
                }

            DownloadStatus.FAILED ->
                "Failed: ${error.orEmpty()}"

            DownloadStatus.CANCELED -> "Download canceled"

            DownloadStatus.PAUSED -> "Paused • ${progress.toInt()}%"
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.surface
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 2.dp
        )
    ) {
        Column(
            modifier = Modifier.padding(17.dp)
        ) {

            Row(
                verticalAlignment = Alignment.Top
            ) {

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.primaryContainer,
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            when (status) {
                                DownloadStatus.COMPLETED ->
                                    Icons.Default.CheckCircle

                                DownloadStatus.FAILED ->
                                    Icons.Default.ErrorOutline

                                DownloadStatus.RUNNING ->
                                    Icons.Default.Download

                                DownloadStatus.PAUSED ->
                                    Icons.Default.Pause

                                else ->
                                    Icons.Default.Schedule
                            },
                            contentDescription = null,
                            tint = colors.primary
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(Modifier.height(4.dp))

                    Text(
                        displayFormat,
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            if (isActive) {
                if (awaitingStart) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp),
                        color = colors.primary,
                        trackColor = colors.surfaceVariant
                    )
                } else {
                    LinearProgressIndicator(
                        progress = (progress / 100f).coerceIn(0f, 1f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp),
                        color = colors.primary,
                        trackColor = colors.surfaceVariant
                    )
                }

                Spacer(Modifier.height(10.dp))
            }

            if (!isCloud && isActive && downloadedText.isNotBlank()) {
                Text(
                    downloadedText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                    lineHeight = 17.sp
                )
                Spacer(Modifier.height(4.dp))
            }

            Text(
                statusText,
                fontSize = 12.sp,
                color = statusColor,
                lineHeight = 18.sp
            )

            if (status == DownloadStatus.COMPLETED &&
                !outputPath.isNullOrBlank()
            ) {
                Spacer(Modifier.height(8.dp))

                Text(
                    if (isCloud) {
                        "Google Drive: " + outputPath
                            .removePrefix("gdrive:")
                            .removePrefix("Google Drive: ")
                            .trimStart('/')
                    } else {
                        outputPath
                    },
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (!isCloud) {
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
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
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = onDismissMobilePrompt) {
                                Text("Not now")
                            }
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(
                                    Icons.Default.CloudUpload,
                                    contentDescription = null
                                )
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
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(
                                    Icons.Default.CloudUpload,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(5.dp))
                                Text("Retry upload")
                            }
                        }
                    }

                    null -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = { onUploadToDrive(true) }) {
                                Icon(
                                    Icons.Default.CloudUpload,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(5.dp))
                                Text("Upload to Drive")
                            }
                        }
                    }
                }
                }
            }

            if ((isActive && !isCloud) ||
                status == DownloadStatus.FAILED ||
                status == DownloadStatus.CANCELED ||
                (isCloud && status == DownloadStatus.COMPLETED)
            ) {
                Spacer(Modifier.height(10.dp))

                Divider(color = colors.outlineVariant)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isActive && !isCloud) {
                        if (status == DownloadStatus.PAUSED) {
                            TextButton(onClick = onResume) {
                                Icon(
                                    Icons.Default.PlayArrow,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(5.dp))
                                Text("Resume")
                            }
                        } else {
                            TextButton(onClick = onPause) {
                                Icon(
                                    Icons.Default.Pause,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(5.dp))
                                Text("Pause")
                            }
                        }
                        TextButton(onClick = onCancel) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("Cancel")
                        }
                    }

                    if (status == DownloadStatus.FAILED ||
                        status == DownloadStatus.CANCELED
                    ) {
                        TextButton(onClick = onRetry) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("Retry")
                        }
                    }

                    if (status == DownloadStatus.CANCELED) {
                        TextButton(onClick = onDelete) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("Delete")
                        }
                    }

                    if (isCloud &&
                        (status == DownloadStatus.COMPLETED || status == DownloadStatus.FAILED)
                    ) {
                        TextButton(onClick = onRemoveCloud) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("Remove")
                        }
                    }
                }
            }
        }
    }
}
