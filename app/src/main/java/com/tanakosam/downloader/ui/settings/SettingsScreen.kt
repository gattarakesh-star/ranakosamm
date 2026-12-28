package com.tanakosam.downloader.ui.settings

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.BuildConfig
import com.tanakosam.downloader.R
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.drive.DriveAuthState
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.data.engine.YtDlpEngine
import com.tanakosam.downloader.data.settings.AppIcon
import com.tanakosam.downloader.data.settings.AppIconManager
import com.tanakosam.downloader.data.settings.SettingsRepository
import com.tanakosam.downloader.data.update.AppUpdateInfo
import com.tanakosam.downloader.data.update.AppUpdateManager
import com.tanakosam.downloader.data.update.UpdateInfo
import com.tanakosam.downloader.data.update.YtDlpUpdateManager
import com.tanakosam.downloader.ui.update.AppUpdateDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class UpdateStage {
    Idle, Checking, Available, Downloading, Done, Error
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    settings: SettingsRepository = TanaKosamApp.instance.settings,
    engine: YtDlpEngine = TanaKosamApp.instance.engine
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme

    var dark by remember { mutableStateOf(settings.isDarkTheme) }
    var quality by remember { mutableStateOf(settings.defaultQuality) }
    var audio by remember { mutableStateOf(settings.defaultAudioFormat) }
    var maxConcurrent by remember {
        mutableStateOf(settings.maxConcurrentDownloads.toString())
    }
    var downloadEngine by remember { mutableStateOf(settings.downloadEngine) }
    var aria2cReady by remember { mutableStateOf(engine.isAria2cAvailable()) }
    var cookies by remember { mutableStateOf("") }

    var updateStage by remember { mutableStateOf(UpdateStage.Idle) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateMessage by remember { mutableStateOf("") }

    var checkingApp by remember { mutableStateOf(false) }
    var appUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var appCheckMessage by remember { mutableStateOf("") }
    var appCheckError by remember { mutableStateOf(false) }
    var showAppUpdateDialog by remember { mutableStateOf(false) }

    val driveStatus by DriveManager.status.collectAsState()
    val driveAuth by DriveManager.auth.collectAsState()
    var tokenInput by remember { mutableStateOf("") }
    var cloudWorkerUrl by remember { mutableStateOf(settings.cloudWorkerUrl) }
    var cloudApiKey by remember { mutableStateOf(settings.cloudApiKey) }
    val uriHandler = LocalUriHandler.current

    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        aria2cReady = engine.isAria2cAvailable()
        DriveManager.refreshStatus()
    }

    DisposableEffect(Unit) {
        onDispose {
            DriveManager.cancelBrowserAuth()
            DriveManager.resetAuthState()
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Settings",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Customize your experience",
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

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 30.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {

            Spacer(Modifier.height(4.dp))

            // APP ICON

            SettingsSection(
                title = "App icon",
                subtitle = "Change Tana Kosam's icon on your home screen",
                icon = Icons.Default.Palette
            ) {
                AppIconPicker()
            }

            // APPEARANCE AND PREFERENCES

            SettingsSection(
                title = "Preferences",
                subtitle = "Control how your downloads work",
                icon = Icons.Default.Tune
            ) {

                // Dark theme

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Dark theme",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Use a darker appearance",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Switch(
                        checked = dark,
                        onCheckedChange = {
                            dark = it
                            settings.setDarkTheme(it)
                        }
                    )
                }

                SettingsDivider()

                // Download engine

                SettingsLabel(
                    title = "Download engine",
                    subtitle = "aria2c downloads with many connections for faster speeds; it falls back to the built-in engine for streaming formats (HLS/DASH)"
                )

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("aria2c" to "aria2c (fast)", "native" to "Built-in").forEach { (value, label) ->
                        FilterChip(
                            selected = downloadEngine == value,
                            onClick = {
                                downloadEngine = value
                                settings.setDownloadEngine(value)
                            },
                            label = { Text(label) }
                        )
                    }
                }

                if (!aria2cReady) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "aria2c is not loaded (still starting up) — the built-in engine is used meanwhile.",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant
                    )
                }

                SettingsDivider()

                // Default quality

                SettingsLabel(
                    title = "Default video quality",
                    subtitle = "Example: best, 1080p, 720p"
                )

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = quality,
                    onValueChange = {
                        quality = it
                        settings.setDefaultQuality(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("best") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                SettingsDivider()

                // Audio format

                SettingsLabel(
                    title = "Default audio format",
                    subtitle = "MP3, M4A and Opus are always listed for audio-only downloads"
                )

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("mp3", "m4a", "wav", "opus").forEach { format ->

                        val selected = audio.equals(
                            format,
                            ignoreCase = true
                        )

                        FilterChip(
                            selected = selected,
                            onClick = {
                                audio = format
                                settings.setDefaultAudioFormat(format)
                            },
                            label = {
                                Text(format.uppercase())
                            }
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = audio,
                    onValueChange = {
                        audio = it
                        settings.setDefaultAudioFormat(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("mp3") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                SettingsDivider()

                // Concurrent downloads

                SettingsLabel(
                    title = "Simultaneous downloads",
                    subtitle = "Maximum number of downloads at once"
                )

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = maxConcurrent,
                    onValueChange = {
                        maxConcurrent = it.filter { char ->
                            char.isDigit()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("2") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(12.dp))

                Button(
                    onClick = {
                        settings.setMaxConcurrentDownloads(
                            maxConcurrent.toIntOrNull() ?: 2
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Save preferences")
                }
            }

            // COOKIES

            SettingsSection(
                title = "Cookies",
                subtitle = "For sign-in and restricted videos",
                icon = Icons.Default.Cookie
            ) {

                Text(
                    "Paste your YouTube/Netscape cookie text here so sign-in or age-restricted videos can work.",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant,
                    lineHeight = 19.sp
                )

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = cookies,
                    onValueChange = { cookies = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(145.dp),
                    placeholder = {
                        Text("# Netscape HTTP Cookie File...")
                    },
                    maxLines = 8,
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {

                    Button(
                        onClick = {
                            val result = engine.setCookies(cookies)
                            result.onSuccess {
                                cookies = ""
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Save cookies")
                    }

                    OutlinedButton(
                        onClick = {
                            cookies = ""
                            engine.setCookies("").onSuccess {}
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = colors.error
                        )
                    ) {
                        Text("Clear")
                    }
                }

                Spacer(Modifier.height(8.dp))

                val cookieActive = engine.hasCookies()

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (cookieActive) {
                        colors.primaryContainer
                    } else {
                        colors.surfaceVariant
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (cookieActive) {
                                Icons.Default.CheckCircle
                            } else {
                                Icons.Default.Info
                            },
                            contentDescription = null,
                            tint = if (cookieActive) {
                                colors.primary
                            } else {
                                colors.onSurfaceVariant
                            }
                        )

                        Spacer(Modifier.width(9.dp))

                        Text(
                            "Cookies active: ${if (cookieActive) "Yes" else "No"}",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // GOOGLE DRIVE

            SettingsSection(
                title = "Google Drive",
                subtitle = "Upload finished downloads with rclone",
                icon = Icons.Default.CloudUpload
            ) {
                val waiting = driveAuth as? DriveAuthState.WaitingForBrowser
                val busy = driveAuth is DriveAuthState.Starting ||
                    driveAuth is DriveAuthState.Finishing

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (driveStatus.connected) {
                        colors.primaryContainer
                    } else {
                        colors.surfaceVariant
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (driveStatus.connected) {
                                Icons.Default.CheckCircle
                            } else {
                                Icons.Default.Info
                            },
                            contentDescription = null,
                            tint = if (driveStatus.connected) {
                                colors.primary
                            } else {
                                colors.onSurfaceVariant
                            }
                        )

                        Spacer(Modifier.width(9.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (driveStatus.connected) {
                                    "Connected to Google Drive"
                                } else {
                                    "Not connected"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            if (driveStatus.connected && !driveStatus.quotaText.isNullOrBlank()) {
                                Text(
                                    "Drive storage: ${driveStatus.quotaText}",
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            if (!driveStatus.connected && !driveStatus.error.isNullOrBlank()) {
                                Text(
                                    driveStatus.error.orEmpty(),
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    color = colors.error,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                when (val a = driveAuth) {
                    is DriveAuthState.Starting, is DriveAuthState.Finishing -> {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (a is DriveAuthState.Starting) {
                                "Starting Google sign-in…"
                            } else {
                                "Finishing sign-in…"
                            },
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    is DriveAuthState.WaitingForBrowser -> {
                        Spacer(Modifier.height(12.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.primaryContainer.copy(alpha = 0.6f)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    "Complete sign-in in your browser",
                                    fontWeight = FontWeight.Bold,
                                    color = colors.primary
                                )
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    "After you tap Allow, Google sends you back to Tana Kosam automatically. " +
                                        "If the browser did not open, tap the link below:",
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = colors.onSurfaceVariant
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    a.url,
                                    fontSize = 11.sp,
                                    color = colors.primary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.clickable {
                                        runCatching { uriHandler.openUri(a.url) }
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { DriveManager.cancelBrowserAuth() },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Cancel sign-in")
                        }
                    }

                    is DriveAuthState.Success -> {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Google Drive connected successfully.",
                            fontSize = 12.sp,
                            color = colors.primary
                        )
                    }

                    is DriveAuthState.Error -> {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            a.message,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.error
                        )
                        TextButton(onClick = { DriveManager.resetAuthState() }) {
                            Text("Dismiss")
                        }
                    }

                    DriveAuthState.Idle -> Unit
                }

                if (!driveStatus.connected) {
                    Spacer(Modifier.height(12.dp))

                    Button(
                        onClick = { DriveManager.startBrowserAuth() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        enabled = !busy && waiting == null
                    ) {
                        Text("Sign in with Google")
                    }

                    if (waiting == null && !busy) {
                        Spacer(Modifier.height(12.dp))

                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(118.dp),
                            placeholder = {
                                Text("{\"access_token\":\"...\",\"refresh_token\":\"...\"}")
                            },
                            label = { Text("Or paste rclone token JSON") },
                            maxLines = 4,
                            shape = RoundedCornerShape(14.dp)
                        )

                        Spacer(Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = {
                                val raw = tokenInput
                                tokenInput = ""
                                DriveManager.connectWithToken(raw)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            enabled = tokenInput.isNotBlank()
                        ) {
                            Text("Connect with token")
                        }

                        Spacer(Modifier.height(10.dp))

                        Text(
                            "Token method: on a computer or another phone run " +
                                "rclone authorize \"drive\", approve in the browser, then copy the JSON " +
                                "line it prints and paste it here.",
                            fontSize = 11.sp,
                            lineHeight = 17.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                } else {
                    Spacer(Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            DriveManager.disconnect()
                            tokenInput = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = colors.error
                        )
                    ) {
                        Text("Disconnect Google Drive")
                    }
                }
            }

            // CLOUD UPLOAD

            SettingsSection(
                title = "Cloud upload",
                subtitle = "Download & upload to Google Drive from the cloud",
                icon = Icons.Default.CloudQueue
            ) {
                Text(
                    "Cloud upload sends only the link, your chosen format and your Google Drive sign-in to the cloud worker. " +
                        "The file itself is downloaded and uploaded on the cloud, so the phone uses almost no data. " +
                        "Small files use GitHub cloud runners in parallel; large files use the Oracle worker queue.",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant,
                    lineHeight = 19.sp
                )

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = cloudWorkerUrl,
                    onValueChange = {
                        cloudWorkerUrl = it
                        settings.setCloudWorkerUrl(it.trim())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Worker URL") },
                    placeholder = { Text("https://your-worker.example.com") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri
                    ),
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = cloudApiKey,
                    onValueChange = {
                        cloudApiKey = it
                        settings.setCloudApiKey(it.trim())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Invite key") },
                    placeholder = { Text("Shared worker key") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(10.dp))

                Text(
                    "You only need to connect Google Drive above. The worker URL and invite key come built in " +
                        "with the app when the publisher sets them; leave them empty to use the built-in values.",
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    color = colors.onSurfaceVariant
                )
            }

            // APP UPDATES

            SettingsSection(
                title = "App updates",
                subtitle = "Get notified when a new version is released",
                icon = Icons.Default.SystemUpdate
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Installed version",
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Tana Kosam app",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.primaryContainer
                    ) {
                        Text(
                            "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            modifier = Modifier.padding(
                                horizontal = 12.dp,
                                vertical = 8.dp
                            ),
                            color = colors.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                SettingsDivider()

                Button(
                    onClick = {
                        checkingApp = true
                        appCheckMessage = ""
                        appCheckError = false
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                AppUpdateManager(context).checkForUpdate()
                            }
                            checkingApp = false
                            result.onSuccess { info ->
                                if (info != null) {
                                    appUpdate = info
                                    showAppUpdateDialog = true
                                    appCheckMessage = "Update available: ${info.versionName}"
                                } else {
                                    appUpdate = null
                                    appCheckMessage =
                                        "You're using the latest version (${BuildConfig.VERSION_NAME})."
                                }
                            }.onFailure {
                                appCheckError = true
                                appCheckMessage = "Update check failed: ${it.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    enabled = !checkingApp
                ) {
                    Text(if (checkingApp) "Checking…" else "Check for app updates")
                }

                if (checkingApp) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (appCheckMessage.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        appCheckMessage,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = if (appCheckError) colors.error else colors.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(8.dp))

                Text(
                    "New versions are also checked automatically when you open the app.",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant
                )
            }

            if (showAppUpdateDialog && appUpdate != null) {
                AppUpdateDialog(
                    info = appUpdate!!,
                    onDismiss = { showAppUpdateDialog = false }
                )
            }

            // ENGINE AND UPDATES

            SettingsSection(
                title = "yt-dlp engine",
                subtitle = "yt-dlp version and updates",
                icon = Icons.Default.SystemUpdate
            ) {

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Installed version",
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Current yt-dlp engine",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.primaryContainer
                    ) {
                        Text(
                            engine.version() ?: "bundled",
                            modifier = Modifier.padding(
                                horizontal = 12.dp,
                                vertical = 8.dp
                            ),
                            color = colors.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                SettingsDivider()

                Button(
                    onClick = {
                        updateStage = UpdateStage.Checking
                        updateMessage = ""

                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                YtDlpUpdateManager(
                                    context,
                                    engine.version()
                                ).checkForUpdates()
                            }

                            result.onSuccess { info ->
                                updateInfo = info

                                updateStage =
                                    if (info.hasUpdate) {
                                        UpdateStage.Available
                                    } else {
                                        UpdateStage.Idle
                                    }

                                updateMessage =
                                    if (info.hasUpdate) {
                                        "Update available: ${info.latestVersion}"
                                    } else {
                                        "yt-dlp is up to date (${info.latestVersion})"
                                    }
                            }.onFailure {
                                updateStage = UpdateStage.Error
                                updateMessage =
                                    "Update check failed: ${it.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    enabled = updateStage != UpdateStage.Checking &&
                            updateStage != UpdateStage.Downloading
                ) {
                    Text("Check for updates")
                }

                if (updateStage == UpdateStage.Checking) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (updateStage == UpdateStage.Available &&
                    updateInfo != null
                ) {
                    val info = updateInfo!!

                    Spacer(Modifier.height(12.dp))

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.primaryContainer.copy(alpha = 0.6f)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Text(
                                "New version available",
                                fontWeight = FontWeight.Bold,
                                color = colors.primary
                            )

                            Spacer(Modifier.height(5.dp))

                            Text(
                                "Latest: ${info.latestVersion}",
                                fontSize = 13.sp
                            )

                            Text(
                                "Installed: ${engine.version() ?: "?"}",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Button(
                        onClick = {
                            val url = info.downloadUrl
                                ?: return@Button

                            updateStage = UpdateStage.Downloading
                            updateMessage = "Downloading update..."

                            scope.launch {
                                val mgr = YtDlpUpdateManager(
                                    context,
                                    engine.version()
                                )

                                val dl = withContext(Dispatchers.IO) {
                                    mgr.downloadUpdate(
                                        url,
                                        info.checksumUrl
                                    )
                                }

                                dl.onSuccess { file ->
                                    updateMessage = "Installing update..."

                                    val inst = mgr.install(
                                        file,
                                        info.latestVersion
                                    )

                                    inst.onSuccess {
                                        updateStage = UpdateStage.Done
                                        updateMessage =
                                            "yt-dlp updated to ${info.latestVersion}. Restart app to use new version."
                                    }.onFailure {
                                        updateStage = UpdateStage.Error
                                        updateMessage =
                                            "Install failed (previous version kept): ${it.message}"
                                    }

                                }.onFailure {
                                    updateStage = UpdateStage.Error
                                    updateMessage =
                                        "Download/verification failed: ${it.message}"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        enabled = updateStage != UpdateStage.Downloading
                    ) {
                        Text("Download & install")
                    }
                }

                if (updateStage == UpdateStage.Downloading) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (updateMessage.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        updateMessage,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = if (updateStage == UpdateStage.Error) {
                            colors.error
                        } else {
                            colors.onSurfaceVariant
                        }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun AppIconPicker() {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var selected by remember { mutableStateOf(AppIconManager.current(context)) }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AppIcon.values().forEach { icon ->
                val isSelected = selected == icon
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            if (!isSelected) {
                                val ok = AppIconManager.apply(context, icon)
                                if (ok) {
                                    selected = icon
                                    Toast.makeText(
                                        context,
                                        "App icon changed to ${icon.label}. If your home screen doesn't update in a few seconds, restart your launcher.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        context,
                                        "Couldn't change the app icon on this device.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .then(
                                if (isSelected) {
                                    Modifier.border(2.dp, colors.primary, RoundedCornerShape(15.dp))
                                } else {
                                    Modifier.border(
                                        1.dp,
                                        colors.outlineVariant.copy(alpha = 0.6f),
                                        RoundedCornerShape(15.dp)
                                    )
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        when (icon) {
                            AppIcon.CLASSIC -> {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(
                                            Brush.linearGradient(
                                                listOf(Color(0xFF4C1D95), Color(0xFF3B0764))
                                            )
                                        )
                                )
                                Image(
                                    painter = painterResource(R.mipmap.ic_launcher_foreground),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.matchParentSize()
                                )
                            }
                            AppIcon.VIOLET -> {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(
                                            Brush.linearGradient(
                                                listOf(Color(0xFF6D28D9), Color(0xFF4C1D95))
                                            )
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                            AppIcon.OBSIDIAN -> {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(Color(0xFF050506)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(CircleShape)
                                            .background(Color(0xFF15161D))
                                            .border(1.dp, Color(0xFF3C3E4F), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Default.Download,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(21.dp)
                                        )
                                    }
                                }
                            }
                            AppIcon.OCEAN -> {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(
                                            Brush.linearGradient(
                                                listOf(Color(0xFF1D4ED8), Color(0xFF172554))
                                            )
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))

                    Text(
                        text = icon.label,
                        fontSize = 11.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected) colors.primary else colors.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Text(
            text = "Your chosen icon replaces the one on your home screen within a few seconds. If your launcher doesn't refresh it, restart the launcher or re-add the app shortcut.",
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = colors.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    subtitle: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.primaryContainer,
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = colors.primary
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column {
                    Text(
                        title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                    Text(
                        subtitle,
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            content()
        }
    }
}

@Composable
private fun SettingsDivider() {
    Divider(
        modifier = Modifier.padding(vertical = 14.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
private fun SettingsLabel(
    title: String,
    subtitle: String
) {
    Column {
        Text(
            title,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            subtitle,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
