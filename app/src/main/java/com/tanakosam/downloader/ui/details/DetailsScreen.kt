package com.tanakosam.downloader.ui.details

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.ui.common.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailsScreen(
    url: String,
    onBack: () -> Unit,
    onOpenDownloads: () -> Unit,
    vm: DetailsViewModel = viewModel()
) {
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val audioPref = TanaKosamApp.instance.settings.defaultAudioFormat

    LaunchedEffect(url) {
        vm.load(url)
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "Video details",
                        fontWeight = FontWeight.Bold
                    )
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
        },
        bottomBar = {
            val meta = state.meta
            val selected = meta?.formats?.find {
                it.formatId == state.selectedFormatId
            }

            if (meta != null && selected != null) {
                Surface(
                    tonalElevation = 4.dp,
                    color = colors.surface
                ) {
                    Button(
                        onClick = {
                            DownloadManager.enqueue(
                                context = context,
                                url = meta.url,
                                title = meta.title,
                                thumbnail = meta.thumbnail,
                                formatId = selected.formatId,
                                formatLabel = selected.label,
                                isAudioOnly = selected.isAudioOnly,
                                audioFormat = when {
                                    !selected.isAudioOnly -> null
                                    selected.formatId.startsWith("audiomp3:") -> "mp3"
                                    selected.formatId.startsWith("audiom4a:") -> "m4a"
                                    selected.formatId.startsWith("audioopus:") -> "opus"
                                    else -> audioPref
                                }
                            )

                            onOpenDownloads()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                            .height(54.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "Download now",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    ) { padding ->

        when {
            state.loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "Analyzing video...",
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            state.error != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = colors.surface
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = colors.error,
                                modifier = Modifier.size(44.dp)
                            )

                            Spacer(Modifier.height(16.dp))

                            Text(
                                "Unable to analyze video",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )

                            Spacer(Modifier.height(8.dp))

                            Text(
                                state.error ?: "Something went wrong.",
                                color = colors.onSurfaceVariant
                            )

                            Spacer(Modifier.height(20.dp))

                            Button(onClick = onBack) {
                                Text("Go back")
                            }
                        }
                    }
                }
            }

            state.meta != null -> {
                val meta = state.meta!!

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentPadding = PaddingValues(
                        start = 20.dp,
                        end = 20.dp,
                        top = 12.dp,
                        bottom = 24.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {

                    if (!meta.thumbnail.isNullOrBlank()) {
                        item {
                            AsyncImage(
                                model = meta.thumbnail,
                                contentDescription = "Video thumbnail",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(210.dp)
                                    .clip(RoundedCornerShape(22.dp)),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }

                    item {
                        Column {
                            Text(
                                meta.title,
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                lineHeight = 28.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )

                            val uploader = meta.uploader?.takeIf { it.isNotBlank() }
                            val duration = formatDuration(meta.durationSeconds)
                            if (uploader != null || duration != null) {
                                Spacer(Modifier.height(8.dp))

                                Row(
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (uploader != null) {
                                        Icon(
                                            Icons.Default.Person,
                                            contentDescription = null,
                                            tint = colors.primary,
                                            modifier = Modifier.size(18.dp)
                                        )

                                        Spacer(Modifier.width(5.dp))

                                        Text(
                                            uploader,
                                            fontSize = 13.sp,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                    }

                                    if (uploader != null && duration != null) {
                                        Spacer(Modifier.width(14.dp))
                                    }

                                    if (duration != null) {
                                        Icon(
                                            Icons.Default.Schedule,
                                            contentDescription = null,
                                            tint = colors.primary,
                                            modifier = Modifier.size(18.dp)
                                        )

                                        Spacer(Modifier.width(5.dp))

                                        Text(
                                            duration,
                                            fontSize = 13.sp,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Divider(
                            color = colors.outlineVariant
                        )
                    }

                    item {
                        Column {
                            Text(
                                "Choose quality",
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold
                            )

                            Spacer(Modifier.height(5.dp))

                            Text(
                                "Every video option includes video + audio in one file. Sizes are for the final file.",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    items(meta.formats, key = { it.formatId + it.label }) { format ->
                        val selected =
                            state.selectedFormatId == format.formatId

                        val bytes = format.fileSizeBytes
                        val sizeText = if (bytes != null && bytes > 0) {
                            if (format.sizeIsEstimate) {
                                "Size: ≈ ${formatBytes(bytes)} (estimated)"
                            } else {
                                "Size: ${formatBytes(bytes)}"
                            }
                        } else {
                            "Size: unknown"
                        }

                        Card(
                            onClick = {
                                vm.selectFormat(format.formatId)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) {
                                    colors.primaryContainer
                                } else {
                                    colors.surface
                                }
                            ),
                            border = if (selected) {
                                BorderStroke(1.5.dp, colors.primary)
                            } else null
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = {
                                        vm.selectFormat(format.formatId)
                                    }
                                )

                                Spacer(Modifier.width(10.dp))

                                Column(
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        format.label,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp
                                    )

                                    Spacer(Modifier.height(4.dp))

                                    Text(
                                        sizeText,
                                        fontSize = 12.sp,
                                        color = if (selected) colors.primary else colors.onSurfaceVariant
                                    )
                                }

                                if (format.isAudioOnly) {
                                    SuggestionChip(
                                        onClick = {
                                            vm.selectFormat(format.formatId)
                                        },
                                        label = {
                                            Text("Audio")
                                        }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Card(
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = colors.surfaceVariant
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(15.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Info,
                                    contentDescription = null,
                                    tint = colors.primary
                                )

                                Spacer(Modifier.width(10.dp))

                                Text(
                                    "Videos are saved as a single MP4 or WebM. Audio-only options: MP3, M4A and Opus. " +
                                        "4K videos also offer MP3 and Opus audio muxed with the video.",
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatDuration(seconds: Long?): String? {
    if (seconds == null || seconds <= 0) return null

    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remainingSeconds = seconds % 60

    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, remainingSeconds)
    } else {
        "%d:%02d".format(minutes, remainingSeconds)
    }
}
