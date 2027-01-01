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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Divider
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.cloud.CloudManager
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.drive.DriveAuthState
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.ui.common.DriveConnectDialog
import com.tanakosam.downloader.ui.live.ScheduleLiveRecordingDialog
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.PlaylistEntry
import com.tanakosam.downloader.ui.common.formatBytes
import org.json.JSONArray

private enum class FormatCategory(val title: String, val subtitle: String) {
    VIDEO_AUDIO("Video + Audio", "Video with sound, one merged file"),
    AUDIO_ONLY("Audio only", "Music / audio track, MP3, M4A or Opus"),
    IMAGES("Images", "Photos from this post, saved to Pictures/TanaKosam"),
    THUMBNAIL("Thumbnail", "Cover image only")
}

private data class DriveUploadRequest(
    val url: String,
    val title: String,
    val thumbnail: String?,
    val formatId: String,
    val formatLabel: String,
    val isAudioOnly: Boolean,
    val audioFormat: String?,
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    val sizeBytes: Long? = null,
    val ext: String? = null,
    val mediaUrl: String? = null,
    val mediaAudioUrl: String? = null,
    val mediaIsHls: Boolean = false,
    val mediaUserAgent: String? = null,
    val mediaSourceCodec: String? = null,
    val durationSeconds: Long? = null
)

// GitHub Actions runners have ~14 GB of temporary disk; keep cloud jobs to 10 GB and
// fall back to a normal local download (using the user's own internet) above that.
private const val CLOUD_MAX_BYTES = 10L * 1024L * 1024L * 1024L

private val THUMBNAIL_OPTION = FormatOption(
    formatId = DownloadManager.THUMBNAIL_FORMAT_ID,
    label = "Thumbnail • Image",
    ext = "jpg",
    height = null,
    vcodec = null,
    acodec = null,
    fileSizeBytes = null,
    isAudioOnly = false,
    isVideoOnly = false
)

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
    val uriHandler = LocalUriHandler.current
    val colors = MaterialTheme.colorScheme
    val audioPref = TanaKosamApp.instance.settings.defaultAudioFormat
    val driveAuth by DriveManager.auth.collectAsState()

    var category by remember(url) { mutableStateOf<FormatCategory?>(null) }
    var categoryExpanded by remember { mutableStateOf(false) }
    var pendingDriveUpload by remember { mutableStateOf<DriveUploadRequest?>(null) }
    var tooLargeRequest by remember { mutableStateOf<DriveUploadRequest?>(null) }
    var cloudNotConfigured by remember { mutableStateOf(false) }
    var showScheduleLive by remember { mutableStateOf(false) }

    LaunchedEffect(url) {
        vm.load(url)
    }

    // Live HLS links don't need a category picker: preselect the best quality automatically.
    LaunchedEffect(state.meta?.isLive, state.meta?.formats?.firstOrNull()?.formatId) {
        val m = state.meta
        if (m?.isLive == true && state.selectedFormatId == null && m.formats.isNotEmpty()) {
            vm.selectFormat(m.formats.first().formatId)
        }
    }

    fun enqueueRequest(req: DriveUploadRequest, uploadToDrive: Boolean) {
        if (req.playlistEntries.isNotEmpty()) {
            DownloadManager.enqueuePlaylist(
                context = context,
                playlistTitle = req.title,
                entries = req.playlistEntries,
                formatId = req.formatId,
                formatLabel = req.formatLabel,
                isAudioOnly = req.isAudioOnly,
                audioFormat = req.audioFormat,
                uploadToDrive = uploadToDrive
            )
        } else {
            DownloadManager.enqueue(
                context = context,
                url = req.url,
                title = req.title,
                thumbnail = req.thumbnail,
                formatId = req.formatId,
                formatLabel = req.formatLabel,
                isAudioOnly = req.isAudioOnly,
                audioFormat = req.audioFormat,
                uploadToDrive = uploadToDrive,
                mediaUrl = req.mediaUrl,
                mediaAudioUrl = req.mediaAudioUrl,
                mediaIsHls = req.mediaIsHls,
                mediaUserAgent = req.mediaUserAgent,
                mediaSourceCodec = req.mediaSourceCodec,
                mediaExt = req.ext,
                durationSeconds = req.durationSeconds
            )
        }
        onOpenDownloads()
    }

    fun screenshotExtension(formatId: String): String {
        val lower = formatId.substringBefore('?').substringBefore('#').lowercase()
        return when {
            lower.endsWith(".png") -> "png"
            lower.endsWith(".webp") -> "webp"
            lower.endsWith(".gif") -> "gif"
            else -> "jpg"
        }
    }

    fun submitCloudUpload(req: DriveUploadRequest) {
        when {
            req.playlistEntries.isNotEmpty() -> {
                // One GitHub Actions job per playlist entry; each video is uploaded to Drive
                // from GitHub's runner, so the phone only sends small JSON status polls.
                req.playlistEntries.forEach { entry ->
                    CloudManager.submit(
                        context = context,
                        url = entry.url,
                        title = entry.title,
                        thumbnail = req.thumbnail,
                        formatId = req.formatId,
                        formatLabel = req.formatLabel,
                        isAudioOnly = req.isAudioOnly,
                        audioFormat = req.audioFormat,
                        sizeHintBytes = 0L
                    )
                }
            }
            req.formatId.startsWith("images:") -> {
                val arr = runCatching {
                    JSONArray(req.formatId.removePrefix("images:"))
                }.getOrNull()
                val urls = arr?.let { a ->
                    (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
                } ?: emptyList()
                urls.forEachIndexed { index, imageUrl ->
                    CloudManager.submit(
                        context = context,
                        url = imageUrl,
                        title = if (urls.size > 1) "${req.title}_${index + 1}" else req.title,
                        thumbnail = imageUrl,
                        formatId = "image:$imageUrl",
                        formatLabel = req.formatLabel,
                        isAudioOnly = false,
                        audioFormat = null,
                        sizeHintBytes = 0L,
                        directExt = screenshotExtension(imageUrl)
                    )
                }
            }
            else -> {
                CloudManager.submit(
                    context = context,
                    url = req.url,
                    title = req.title,
                    thumbnail = req.thumbnail,
                    formatId = req.formatId,
                    formatLabel = req.formatLabel,
                    isAudioOnly = req.isAudioOnly,
                    audioFormat = req.audioFormat,
                    sizeHintBytes = req.sizeBytes ?: 0L,
                    directExt = req.ext
                )
            }
        }
        onOpenDownloads()
    }

    fun startDriveUpload(req: DriveUploadRequest) {
        // Files over 10 GB are too big for GitHub's runners. Warn the user that the download
        // will use their own internet (Wi-Fi or mobile data), then download locally.
        if (req.playlistEntries.isEmpty() && (req.sizeBytes ?: 0L) > CLOUD_MAX_BYTES) {
            tooLargeRequest = req
            return
        }
        val settings = TanaKosamApp.instance.settings
        if (settings.cloudWorkerUrl.isBlank() || settings.cloudApiKey.isBlank()) {
            cloudNotConfigured = true
            return
        }
        if (DriveManager.hasConfig()) {
            submitCloudUpload(req)
        } else {
            // Not connected yet: open the Google Drive sign-in page and continue with the
            // GitHub cloud upload automatically when the user comes back signed in.
            if (driveAuth is DriveAuthState.Success || driveAuth is DriveAuthState.Error) {
                DriveManager.resetAuthState()
            }
            pendingDriveUpload = req
            DriveManager.startBrowserAuth()
        }
    }

    // Once Google sign-in succeeds, send the requested upload to the GitHub cloud relay.
    LaunchedEffect(driveAuth, pendingDriveUpload) {
        val req = pendingDriveUpload
        if (req != null && driveAuth is DriveAuthState.Success) {
            pendingDriveUpload = null
            submitCloudUpload(req)
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            state.meta?.isPlaylist == true -> "Playlist details"
                            state.meta?.isLive == true -> "Live stream"
                            else -> "Video details"
                        },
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
            val selected = when {
                meta == null -> null
                meta.isLive -> {
                    meta.formats.find { it.formatId == state.selectedFormatId }
                        ?: meta.formats.firstOrNull()
                }
                category == null -> null
                state.selectedFormatId == DownloadManager.THUMBNAIL_FORMAT_ID -> THUMBNAIL_OPTION
                else -> meta.formats.find { it.formatId == state.selectedFormatId }
            }

            if (meta != null && selected != null) {
                val audioFormat = when {
                    !selected.isAudioOnly -> null
                    selected.formatId.startsWith("audiomp3:") -> "mp3"
                    selected.formatId.startsWith("audiom4a:") -> "m4a"
                    selected.formatId.startsWith("audioopus:") -> "opus"
                    selected.formatId.startsWith("plaudio:") ->
                        selected.formatId.removePrefix("plaudio:")
                    else -> audioPref
                }
                Surface(
                    tonalElevation = 4.dp,
                    color = colors.surface
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                    ) {
                        if (meta.isLive) {
                            Text(
                                "Records ${selected.label} from the start time onward • saved to Downloads/TanaKosam",
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = colors.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = { showScheduleLive = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Icon(
                                    Icons.Default.Schedule,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    "Schedule live recording",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else {
                        Button(
                            onClick = {
                                if (meta.isPlaylist) {
                                    DownloadManager.enqueuePlaylist(
                                        context = context,
                                        playlistTitle = meta.title,
                                        entries = meta.playlistEntries,
                                        formatId = selected.formatId,
                                        formatLabel = selected.label,
                                        isAudioOnly = selected.isAudioOnly,
                                        audioFormat = audioFormat
                                    )
                                } else {
                                    DownloadManager.enqueue(
                                        context = context,
                                        url = meta.url,
                                        title = meta.title,
                                        thumbnail = meta.thumbnail,
                                        formatId = selected.formatId,
                                        formatLabel = selected.label,
                                        isAudioOnly = selected.isAudioOnly,
                                        audioFormat = audioFormat,
                                        mediaUrl = selected.mediaUrl,
                                        mediaAudioUrl = selected.mediaAudioUrl,
                                        mediaIsHls = selected.mediaIsHls,
                                        mediaUserAgent = selected.mediaUserAgent,
                                        mediaSourceCodec = selected.mediaSourceCodec,
                                        mediaExt = selected.ext,
                                        durationSeconds = meta.durationSeconds
                                    )
                                }

                                onOpenDownloads()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(
                                Icons.Default.Download,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (meta.isPlaylist) {
                                    "Download all ${meta.playlistEntries.size} videos"
                                } else {
                                    "Download now"
                                },
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = {
                                startDriveUpload(
                                    DriveUploadRequest(
                                        url = meta.url,
                                        title = meta.title,
                                        thumbnail = meta.thumbnail,
                                        formatId = selected.formatId,
                                        formatLabel = selected.label,
                                        isAudioOnly = selected.isAudioOnly,
                                        audioFormat = audioFormat,
                                        playlistEntries = meta.playlistEntries,
                                        sizeBytes = selected.fileSizeBytes,
                                        ext = selected.ext,
                                        mediaUrl = selected.mediaUrl,
                                        mediaAudioUrl = selected.mediaAudioUrl,
                                        mediaIsHls = selected.mediaIsHls,
                                        mediaUserAgent = selected.mediaUserAgent,
                                        mediaSourceCodec = selected.mediaSourceCodec,
                                        durationSeconds = meta.durationSeconds
                                    )
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(
                                Icons.Default.CloudUpload,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (meta.isPlaylist) {
                                    "Upload playlist to Google Drive"
                                } else {
                                    "Upload to Google Drive"
                                },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        }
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
                            "Analyzing link...",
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
                                "Unable to analyze link",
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
                val hasVideoOptions = meta.formats.any { !it.isAudioOnly && !it.isImage }
                val hasAudioOptions = meta.formats.any { it.isAudioOnly }
                val hasImageOptions = meta.formats.any { it.isImage }
                val imageOnlyPost = hasImageOptions && !hasVideoOptions
                val categories = buildList {
                    if (hasVideoOptions) add(FormatCategory.VIDEO_AUDIO)
                    if (hasAudioOptions) add(FormatCategory.AUDIO_ONLY)
                    if (hasImageOptions) add(FormatCategory.IMAGES)
                    // Image posts only have photos: skip the duplicate thumbnail option.
                    // Playlists download every entry, so a single thumbnail option is not offered.
                    if (!imageOnlyPost && !meta.isPlaylist) add(FormatCategory.THUMBNAIL)
                }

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

                            if (meta.isPlaylist) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "Playlist • ${meta.playlistEntries.size} videos",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary
                                )
                            } else if (meta.isLive) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "LIVE • HLS stream • schedule a recording",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary
                                )
                            }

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
                                if (meta.isLive) "Choose live quality" else "Choose what to download",
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold
                            )

                            Spacer(Modifier.height(5.dp))

                            Text(
                                when {
                                    meta.isLive ->
                                        "This link is a live HLS stream. Pick a quality, then schedule the exact start time and recording length."
                                    imageOnlyPost ->
                                        "Pick the Images category to download the photo(s) from this post."
                                    meta.isPlaylist ->
                                        "Pick a category, then a quality or audio format. The same choice is applied to all ${meta.playlistEntries.size} videos in this playlist."
                                    else ->
                                        "Pick a category, then a quality. Every video option includes video + audio in one file."
                                },
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant
                            )

                            Spacer(Modifier.height(12.dp))

                            if (!meta.isLive) ExposedDropdownMenuBox(
                                expanded = categoryExpanded,
                                onExpandedChange = { categoryExpanded = !categoryExpanded }
                            ) {
                                OutlinedTextField(
                                    value = category?.title ?: "",
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("Download type") },
                                    placeholder = { Text("Select an option") },
                                    supportingText = {
                                        Text(category?.subtitle ?: "Choose what you want to download")
                                    },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(
                                            expanded = categoryExpanded
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .menuAnchor(),
                                    shape = RoundedCornerShape(14.dp)
                                )

                                ExposedDropdownMenu(
                                    expanded = categoryExpanded,
                                    onDismissRequest = { categoryExpanded = false }
                                ) {
                                    categories.forEach { option ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(
                                                        option.title,
                                                        fontWeight = if (option == category) {
                                                            FontWeight.Bold
                                                        } else {
                                                            FontWeight.Normal
                                                        }
                                                    )
                                                    Text(
                                                        option.subtitle,
                                                        fontSize = 11.sp,
                                                        color = colors.onSurfaceVariant
                                                    )
                                                }
                                            },
                                            onClick = {
                                                categoryExpanded = false
                                                category = option
                                                when (option) {
                                                    FormatCategory.THUMBNAIL -> {
                                                        vm.selectFormat(DownloadManager.THUMBNAIL_FORMAT_ID)
                                                    }
                                                    FormatCategory.AUDIO_ONLY -> {
                                                        val current = meta.formats.find {
                                                            it.formatId == state.selectedFormatId
                                                        }
                                                        if (current == null || !current.isAudioOnly) {
                                                            meta.formats.firstOrNull { it.isAudioOnly }
                                                                ?.let { vm.selectFormat(it.formatId) }
                                                        }
                                                    }
                                                    FormatCategory.IMAGES -> {
                                                        val current = meta.formats.find {
                                                            it.formatId == state.selectedFormatId
                                                        }
                                                        if (current == null || !current.isImage) {
                                                            meta.formats.firstOrNull { it.isImage }
                                                                ?.let { vm.selectFormat(it.formatId) }
                                                        }
                                                    }
                                                    FormatCategory.VIDEO_AUDIO -> {
                                                        val current = meta.formats.find {
                                                            it.formatId == state.selectedFormatId
                                                        }
                                                        if (current == null || current.isAudioOnly || current.isImage) {
                                                            val videos = meta.formats
                                                                .filter { !it.isAudioOnly && !it.isImage }
                                                                .sortedByDescending { it.height ?: 0 }
                                                            (videos.firstOrNull { (it.height ?: 0) <= 1080 }
                                                                ?: videos.firstOrNull())
                                                                ?.let { vm.selectFormat(it.formatId) }
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (category == FormatCategory.THUMBNAIL) {
                        item {
                            val selected =
                                state.selectedFormatId == DownloadManager.THUMBNAIL_FORMAT_ID

                            Card(
                                onClick = {
                                    vm.selectFormat(DownloadManager.THUMBNAIL_FORMAT_ID)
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
                                            vm.selectFormat(DownloadManager.THUMBNAIL_FORMAT_ID)
                                        }
                                    )

                                    Spacer(Modifier.width(10.dp))

                                    Column(
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            "Thumbnail image",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp
                                        )

                                        Spacer(Modifier.height(4.dp))

                                        Text(
                                            if (meta.thumbnail.isNullOrBlank()) {
                                                "No thumbnail available for this video"
                                            } else {
                                                "Cover image only • saved to Pictures/TanaKosam"
                                            },
                                            fontSize = 12.sp,
                                            color = if (selected) {
                                                colors.primary
                                            } else {
                                                colors.onSurfaceVariant
                                            }
                                        )
                                    }

                                    Icon(
                                        Icons.Default.Image,
                                        contentDescription = null,
                                        tint = colors.primary
                                    )
                                }
                            }
                        }
                    }

                    val visibleFormats = if (meta.isLive) {
                        meta.formats.filter { !it.isAudioOnly && !it.isImage }
                    } else when (category) {
                        FormatCategory.VIDEO_AUDIO -> meta.formats.filter { !it.isAudioOnly && !it.isImage }
                        FormatCategory.AUDIO_ONLY -> meta.formats.filter { it.isAudioOnly }
                        FormatCategory.IMAGES -> meta.formats.filter { it.isImage }
                        FormatCategory.THUMBNAIL -> emptyList()
                        null -> emptyList()
                    }

                    if (!meta.isLive && category != null && visibleFormats.isEmpty() && category != FormatCategory.THUMBNAIL) {
                        item {
                            Text(
                                when (category) {
                                    FormatCategory.AUDIO_ONLY -> "No audio-only options available for this link."
                                    FormatCategory.IMAGES -> "No images available for this link."
                                    else -> "No video + audio options available for this link."
                                },
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    items(visibleFormats, key = { it.formatId + it.label }) { format ->
                        val selected =
                            state.selectedFormatId == format.formatId

                        val bytes = format.fileSizeBytes
                        val sizeText = when {
                            meta.isLive ->
                                "Live stream • recorded from the start time onward • saved to Downloads/TanaKosam"
                            meta.isPlaylist -> if (format.isAudioOnly) {
                                "Audio for every video • saved to Music/TanaKosam"
                            } else {
                                "Quality cap for every video • saved to Movies/TanaKosam"
                            }
                            format.isImage -> if (format.ext == null) {
                                "Downloads all photos to Pictures/TanaKosam"
                            } else {
                                "Photo • saved to Pictures/TanaKosam"
                            }
                            bytes != null && bytes > 0 -> {
                                if (format.sizeIsEstimate) {
                                    "Size: ≈ ${formatBytes(bytes)} (estimated)"
                                } else {
                                    "Size: ${formatBytes(bytes)}"
                                }
                            }
                            else -> "Size: unknown"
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
                                    when {
                                        meta.isLive ->
                                            "Live recordings start at your scheduled time and stop at the exact length or end time you choose. " +
                                                "The screen can stay off and the phone locked as long as internet is on; Tana Kosam keeps a notification " +
                                                "while recording. Only the live stream from the start time onward is captured. DRM-protected streams " +
                                                "cannot be recorded. Finished clips are saved to Downloads/TanaKosam."
                                        meta.isPlaylist ->
                                            "Every video in this playlist becomes its own download in the Downloads tab, " +
                                                "so you can track progress, cancel, retry, or upload each one to Google Drive. " +
                                                "Videos are saved to Movies/TanaKosam, audio to Music/TanaKosam."
                                        else ->
                                            "Videos are saved as a single MP4 or WebM. Audio-only options: MP3, M4A and Opus. " +
                                                "4K videos also offer MP3 and Opus audio muxed with the video. " +
                                                "Thumbnails and Instagram image posts are saved as photos in Pictures/TanaKosam."
                                    },
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }

                    if (meta.isPlaylist && meta.playlistEntries.isNotEmpty()) {
                        item {
                            Column {
                                Text(
                                    "Videos in this playlist",
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "${meta.playlistEntries.size} videos • tap Download all to get the entire playlist",
                                    fontSize = 13.sp,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }

                        itemsIndexed(
                            items = meta.playlistEntries,
                            key = { index, entry -> "${index}_${entry.id ?: entry.url}" }
                        ) { index, entry ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = colors.surface
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${index + 1}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.primary,
                                        modifier = Modifier.width(28.dp)
                                    )

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            entry.title,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )

                                        val entryDuration = formatDuration(entry.durationSeconds)
                                        if (entryDuration != null) {
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                entryDuration,
                                                fontSize = 11.sp,
                                                color = colors.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val liveMeta = state.meta?.takeIf { it.isLive }
    if (showScheduleLive && liveMeta != null) {
        val liveFormat = liveMeta.formats.firstOrNull { it.formatId == state.selectedFormatId }
            ?: liveMeta.formats.firstOrNull()
        if (liveFormat != null) {
            ScheduleLiveRecordingDialog(
                sourceUrl = liveMeta.url,
                streamUrl = liveFormat.mediaUrl ?: liveMeta.url,
                defaultTitle = liveMeta.title.removeSuffix(" (Live)"),
                formatLabel = liveFormat.label,
                userAgent = liveFormat.mediaUserAgent,
                onDismiss = { showScheduleLive = false },
                onSaved = {
                    showScheduleLive = false
                    onOpenDownloads()
                }
            )
        }
    }

    if (pendingDriveUpload != null) {
        DriveConnectDialog(onCancel = { pendingDriveUpload = null })
    }

    tooLargeRequest?.let { req ->
        AlertDialog(
            onDismissRequest = { tooLargeRequest = null },
            title = { Text("File is over 10 GB") },
            text = {
                Text(
                    "GitHub cloud can't handle files over 10 GB. Downloading it locally will use your own internet (Wi-Fi or mobile data). You can upload it to Google Drive after it finishes."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    tooLargeRequest = null
                    enqueueRequest(req, uploadToDrive = false)
                }) {
                    Text("Download locally")
                }
            },
            dismissButton = {
                TextButton(onClick = { tooLargeRequest = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (cloudNotConfigured) {
        AlertDialog(
            onDismissRequest = { cloudNotConfigured = false },
            title = { Text("Cloud upload unavailable") },
            text = {
                Text("This build has no cloud relay configured. Use Download now, then Upload to Drive from Downloads.")
            },
            confirmButton = {
                TextButton(onClick = { cloudNotConfigured = false }) {
                    Text("OK")
                }
            }
        )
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
