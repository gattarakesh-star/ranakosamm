package com.tanakosam.downloader.ui.history

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadTask
import com.tanakosam.downloader.ui.common.formatBytes
import com.tanakosam.downloader.ui.common.outputFileSizeBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(onBack: () -> Unit) {

    val tasksState =
        DownloadManager.completed.collectAsState(initial = emptyList())

    val tasks = tasksState.value
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Download history",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "${tasks.size} completed downloads",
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

        if (tasks.isEmpty()) {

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
                        modifier = Modifier.size(100.dp),
                        shape = RoundedCornerShape(28.dp),
                        color = colors.primaryContainer
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.History,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(48.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(22.dp))

                    Text(
                        "No history yet",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(Modifier.height(8.dp))

                    Text(
                        "Your successfully completed downloads will appear here.",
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

                items(
                    items = tasks,
                    key = { it.id }
                ) { task ->

                    HistoryRow(
                        task = task,
                        context = context,
                        onDelete = {
                            DownloadManager.delete(context, task.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(
    task: DownloadTask,
    context: Context,
    onDelete: () -> Unit
) {

    val colors = MaterialTheme.colorScheme

    val fileSize = remember(task.outputPath) {
        outputFileSizeBytes(context, task.outputPath)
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
                            Icons.Default.History,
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
                        task.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(Modifier.height(5.dp))

                    Text(
                        "${task.formatLabel} • ${formatDate(task.createdAt)}",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(15.dp))

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceVariant.copy(alpha = 0.6f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 13.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "File size",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )

                    Text(
                        fileSize?.let { formatBytes(it) } ?: "Unknown",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Divider(color = colors.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {

                if (!task.outputPath.isNullOrBlank()) {

                    TextButton(
                        onClick = {
                            openFile(context, task)
                        }
                    ) {
                        Icon(
                            Icons.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("Open")
                    }

                    TextButton(
                        onClick = {
                            shareFile(context, task)
                        }
                    ) {
                        Icon(
                            Icons.Outlined.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("Share")
                    }
                }

                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = "Delete",
                        tint = colors.error
                    )
                }
            }
        }
    }
}

private fun openFile(context: Context, task: DownloadTask) {

    val path = task.outputPath ?: return
    val uri = Uri.parse(path)

    val intent = Intent(Intent.ACTION_VIEW).apply {

        if (path.startsWith("content://")) {
            setData(uri)
        } else {
            setDataAndType(uri, mimeFor(task))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    if (intent.resolveActivity(context.packageManager) != null) {
        context.startActivity(intent)
    }
}

private fun shareFile(context: Context, task: DownloadTask) {

    val path = task.outputPath ?: return
    val uri = Uri.parse(path)

    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeFor(task)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    context.startActivity(
        Intent.createChooser(intent, "Share")
    )
}

private fun mimeFor(task: DownloadTask): String {

    val name = (task.outputPath ?: task.title).lowercase()

    return when {
        name.endsWith(".mp3") -> "audio/mpeg"
        name.endsWith(".m4a") -> "audio/mp4"
        name.endsWith(".wav") -> "audio/wav"
        name.endsWith(".mp4") -> "video/mp4"
        name.endsWith(".webm") -> "video/webm"
        task.isAudioOnly -> "audio/mpeg"
        else -> "video/mp4"
    }
}

private fun formatDate(millis: Long): String {

    val date = java.util.Date(millis)

    return java.text.SimpleDateFormat(
        "MMM d, HH:mm",
        java.util.Locale.getDefault()
    ).format(date)
}
