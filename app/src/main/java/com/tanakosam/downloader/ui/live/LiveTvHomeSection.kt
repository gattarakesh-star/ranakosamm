package com.tanakosam.downloader.ui.live

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.data.engine.FastLinkAnalyzer
import com.tanakosam.downloader.data.live.IptvChannel
import com.tanakosam.downloader.data.live.IptvPlaylist
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ResolvedLiveChannel(
    val channel: IptvChannel,
    val sourceUrl: String,
    val streamUrl: String,
    val formatLabel: String,
    val userAgent: String?
)

/**
 * Home-screen "Record live channels" card. Fetches the up-to-date iptv-org Telugu playlist,
 * drops News/Religious channels, groups the rest category-wise in a dropdown, then resolves
 * the selected channel through [FastLinkAnalyzer] and opens the live recording dialog.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveTvHomeSection(onOpenDownloads: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    var channels by remember { mutableStateOf<List<IptvChannel>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var fromCache by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var expanded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<IptvChannel?>(null) }
    var resolving by remember { mutableStateOf(false) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    var resolved by remember { mutableStateOf<ResolvedLiveChannel?>(null) }

    fun refresh() {
        if (loading && channels.isNotEmpty()) return
        loading = true
        loadError = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { IptvPlaylist.load(context) }
            channels = result.channels
            fromCache = result.fromCache
            loadError = result.error
            loading = false
            val current = selected
            if (current != null) {
                selected = result.channels.firstOrNull { it.url == current.url }
            }
        }
    }

    LaunchedEffect(Unit) {
        refresh()
    }

    fun chooseChannel(channel: IptvChannel) {
        expanded = false
        if (resolving) return
        selected = channel
        resolveError = null
        resolved = null
        resolving = true
        scope.launch {
            val meta = runCatching { FastLinkAnalyzer.analyze(channel.url) }.getOrNull()
            val liveFormat = meta?.takeIf { it.isLive }?.formats?.firstOrNull()
            if (meta != null && meta.isLive && liveFormat != null) {
                resolved = ResolvedLiveChannel(
                    channel = channel,
                    sourceUrl = channel.url,
                    streamUrl = liveFormat.mediaUrl ?: channel.url,
                    formatLabel = liveFormat.label,
                    userAgent = channel.userAgent ?: liveFormat.mediaUserAgent
                )
            } else {
                resolveError = "Couldn't open this channel right now. " +
                    "It may be offline or geo-blocked."
            }
            resolving = false
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.32f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.primaryContainer,
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.LiveTv,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Record live channels",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        color = colors.onSurface
                    )
                    Text(
                        text = when {
                            loading && channels.isEmpty() -> "Updating playlist..."
                            channels.isEmpty() -> "Telugu live TV"
                            else -> "Telugu live TV • ${channels.size} channels"
                        },
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant
                    )
                }
                IconButton(onClick = { refresh() }, enabled = !loading) {
                    if (loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh channels"
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            when {
                channels.isEmpty() && loading -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Loading channels from the playlist...",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                channels.isEmpty() -> {
                    Text(
                        text = loadError ?: "Couldn't load the channel list.",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = colors.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { refresh() },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Retry")
                    }
                }

                else -> {
                    if (fromCache) {
                        Text(
                            text = "Showing the saved channel list. Tap refresh when you're online.",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }

                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { if (!resolving) expanded = it }
                    ) {
                        OutlinedTextField(
                            value = selected?.let { ch ->
                                ch.quality?.let { "${ch.name} ($it)" } ?: ch.name
                            }.orEmpty(),
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Channel") },
                            placeholder = { Text("Select a channel") },
                            trailingIcon = {
                                if (resolving) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(),
                            shape = RoundedCornerShape(14.dp),
                            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                        )

                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            modifier = Modifier.heightIn(max = 400.dp)
                        ) {
                            val grouped = channels.groupBy { it.category }
                            for (category in IptvPlaylist.CATEGORY_ORDER) {
                                val list = grouped[category] ?: continue
                                Text(
                                    text = category.uppercase(Locale.US),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.primary,
                                    modifier = Modifier.padding(
                                        start = 16.dp,
                                        end = 16.dp,
                                        top = 10.dp,
                                        bottom = 4.dp
                                    )
                                )
                                list.forEach { channel ->
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text(
                                                    text = channel.name,
                                                    fontSize = 14.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                channel.quality?.let { quality ->
                                                    Spacer(modifier = Modifier.width(10.dp))
                                                    Text(
                                                        text = quality,
                                                        fontSize = 11.sp,
                                                        color = colors.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        },
                                        onClick = { chooseChannel(channel) }
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    when {
                        resolving -> {
                            Text(
                                text = "Checking stream...",
                                fontSize = 11.sp,
                                color = colors.primary
                            )
                        }

                        resolveError != null -> {
                            Text(
                                text = resolveError ?: "",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = colors.error
                            )
                        }

                        selected != null -> {
                            Text(
                                text = "Choose Record now or Schedule in the next step.",
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant
                            )
                        }

                        else -> {
                            Text(
                                text = "Pick a channel to record now or schedule it for later. " +
                                    "News and Religious channels are excluded.",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    resolved?.let { target ->
        ScheduleLiveRecordingDialog(
            sourceUrl = target.sourceUrl,
            streamUrl = target.streamUrl,
            defaultTitle = target.channel.name,
            formatLabel = target.formatLabel,
            userAgent = target.userAgent,
            allowImmediate = true,
            onDismiss = { resolved = null },
            onSaved = {
                resolved = null
                onOpenDownloads()
            }
        )
    }
}
