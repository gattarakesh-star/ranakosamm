package com.tanakosam.downloader.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import com.tanakosam.downloader.ui.live.LiveTvHomeSection

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun HomeScreen(
    onAnalyze: (String) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSettings: () -> Unit
) {
    var url by remember { mutableStateOf("") }

    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val colors = MaterialTheme.colorScheme

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.primaryContainer,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(23.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column {
                            Text(
                                text = "Tana Kosam",
                                fontWeight = FontWeight.Bold,
                                fontSize = 19.sp
                            )
                            Text(
                                text = "Video downloader",
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenHistory) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = "History"
                        )
                    }

                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = "Settings"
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
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {

            Spacer(modifier = Modifier.height(18.dp))

            // Hero section
            Text(
                text = "It is not like ur ex.",
                fontSize = 29.sp,
                fontWeight = FontWeight.ExtraBold,
                color = colors.onBackground
            )

            Text(
                text = "It will respond quickly.",
                fontSize = 27.sp,
                fontWeight = FontWeight.Bold,
                color = colors.primary
            )

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "Paste a video link below to get started.",
                fontSize = 14.sp,
                color = colors.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(28.dp))

            // URL input card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = colors.surface
                ),
                border = BorderStroke(1.dp, colors.outlineVariant),
                elevation = CardDefaults.cardElevation(
                    defaultElevation = 3.dp
                )
            ) {
                Column(
                    modifier = Modifier.padding(18.dp)
                ) {

                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Link,
                            contentDescription = null,
                            tint = colors.primary
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Text(
                            text = "Video URL",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text("Paste your video link here...")
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Language,
                                contentDescription = null
                            )
                        },
                        trailingIcon = {
                            if (url.isNotEmpty()) {
                                IconButton(
                                    onClick = { url = "" }
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Clear URL"
                                    )
                                }
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.primary,
                            unfocusedBorderColor = colors.outlineVariant
                        )
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            val copiedText = clipboardManager.getText()
                            if (copiedText != null) {
                                url = copiedText.text
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(13.dp),
                        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = colors.primary.copy(alpha = 0.07f),
                            contentColor = colors.primary
                        )
                    ) {
                        Icon(
                            Icons.Default.ContentPaste,
                            contentDescription = null
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Text("Paste link")
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            val cleanUrl = url.trim()
                            if (cleanUrl.isNotEmpty()) {
                                keyboardController?.hide()
                                onAnalyze(cleanUrl)
                            }
                        },
                        enabled = url.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = null
                        )

                        Spacer(modifier = Modifier.width(10.dp))

                        Text(
                            text = "Analyze video",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Icon(
                            Icons.Default.ArrowForward,
                            contentDescription = null
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(30.dp))

            // Quick access heading
            Text(
                text = "Your library",
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = colors.onBackground
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {

                QuickAccessCard(
                    title = "Downloads",
                    subtitle = "Your downloaded files",
                    icon = Icons.Default.Download,
                    accent = DownloadsAccent,
                    badgeTop = Color(0xFF6BB6FF),
                    badgeBottom = Color(0xFF1D5BFF),
                    modifier = Modifier.weight(1f),
                    onClick = onOpenDownloads
                )

                QuickAccessCard(
                    title = "History",
                    subtitle = "Previously downloaded",
                    icon = Icons.Default.History,
                    accent = HistoryAccent,
                    badgeTop = Color(0xFFB07CFF),
                    badgeBottom = Color(0xFF6D28D9),
                    modifier = Modifier.weight(1f),
                    onClick = onOpenHistory
                )
            }

            Spacer(modifier = Modifier.height(28.dp))

            // Tips card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = colors.surface
                ),
                border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.32f))
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Lightbulb,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(28.dp)
                    )

                    Spacer(modifier = Modifier.width(14.dp))

                    Column {
                        Text(
                            text = "Quick notes",
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = "always try women who are older than u...it will be a respect even if they dumped u🫠",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant,
                            lineHeight = 19.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            LiveTvHomeSection(onOpenDownloads = onOpenDownloads)

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Made by ece06 Rakesh",
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                fontSize = 12.sp,
                color = colors.onSurfaceVariant
            )
        }
    }
}

private val DownloadsAccent = Color(0xFF60A5FA)
private val HistoryAccent = Color(0xFFC4A1FF)
private val GlassTitleColor = Color(0xFFF7F7FA)
private val GlassSubtitleColor = Color(0xFFA0A6B4)

/**
 * Liquid Glass quick-access card (compact, pure black glass with a soft accent bloom on the
 * upper portion, thin rim highlight, accent icon bubble and a circular glass arrow button).
 */
@Composable
private fun QuickAccessCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    badgeTop: Color,
    badgeBottom: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(22.dp)

    Box(
        modifier = modifier
            .height(96.dp)
            .shadow(
                elevation = 10.dp,
                shape = shape,
                clip = false,
                ambientColor = accent.copy(alpha = 0.35f),
                spotColor = accent.copy(alpha = 0.35f)
            )
            .clip(shape)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val corner = CornerRadius(22.dp.toPx(), 22.dp.toPx())
                val baseBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF1A1B21),
                        Color(0xFF0A0A0D),
                        Color(0xFF050506)
                    ),
                    startY = 0f,
                    endY = h
                )
                // Soft coloured liquid light bleeding through the upper glass.
                val bloomBrush = Brush.radialGradient(
                    colors = listOf(
                        accent.copy(alpha = 0.40f),
                        accent.copy(alpha = 0.13f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.26f, h * 0.06f),
                    radius = w * 1.15f
                )
                // Glossy white sheen fading down from the top edge.
                val sheenBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.09f),
                        Color.White.copy(alpha = 0.02f),
                        Color.Transparent
                    ),
                    startY = 0f,
                    endY = h * 0.52f
                )
                // Semi-transparent glass border, brighter along the top.
                val rimBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.42f),
                        Color.White.copy(alpha = 0.10f),
                        Color.White.copy(alpha = 0.05f)
                    ),
                    startY = 0f,
                    endY = h
                )
                // Accent rim light fading away from the top-left corner.
                val accentRimBrush = Brush.linearGradient(
                    colors = listOf(
                        accent.copy(alpha = 0.85f),
                        accent.copy(alpha = 0.22f),
                        Color.Transparent
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w * 0.72f, h * 0.72f)
                )
                val rimWidth = 1.dp.toPx()
                val accentWidth = 1.6.dp.toPx()

                onDrawBehind {
                    drawRoundRect(brush = baseBrush, cornerRadius = corner, size = size)
                    drawRoundRect(brush = bloomBrush, cornerRadius = corner, size = size)
                    drawRoundRect(brush = sheenBrush, cornerRadius = corner, size = size)

                    // Inner bevel hairline.
                    val inset = 2.dp.toPx()
                    drawRoundRect(
                        brush = rimBrush,
                        topLeft = Offset(inset, inset),
                        size = Size(w - inset * 2f, h - inset * 2f),
                        cornerRadius = CornerRadius(20.dp.toPx(), 20.dp.toPx()),
                        style = Stroke(width = rimWidth)
                    )

                    // Outer accent rim light.
                    drawRoundRect(
                        brush = accentRimBrush,
                        topLeft = Offset(accentWidth / 2f, accentWidth / 2f),
                        size = Size(w - accentWidth, h - accentWidth),
                        cornerRadius = corner,
                        style = Stroke(width = accentWidth)
                    )
                }
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        // Blue / violet translucent circular icon container.
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .size(32.dp)
                .shadow(
                    elevation = 6.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = accent.copy(alpha = 0.6f),
                    spotColor = accent.copy(alpha = 0.6f)
                )
                .clip(CircleShape)
                .background(Brush.verticalGradient(listOf(badgeTop, badgeBottom)))
                .drawWithCache {
                    val highlight = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.42f),
                            Color.Transparent
                        ),
                        center = Offset(size.width * 0.32f, size.height * 0.20f),
                        radius = size.width * 0.9f
                    )
                    onDrawBehind {
                        drawCircle(brush = highlight, radius = size.minDimension / 2f)
                    }
                }
                .border(1.dp, Color.White.copy(alpha = 0.40f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(17.dp)
            )
        }

        // Small circular translucent glass arrow button.
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .size(21.dp)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.16f),
                            Color.White.copy(alpha = 0.05f)
                        )
                    )
                )
                .border(1.dp, Color.White.copy(alpha = 0.26f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.ArrowForward,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.94f),
                modifier = Modifier.size(12.dp)
            )
        }

        // Title and description anchored at the bottom-left.
        Column(
            modifier = Modifier.align(Alignment.BottomStart)
        ) {
            Text(
                text = title,
                color = GlassTitleColor,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                lineHeight = 17.sp,
                maxLines = 1
            )
            Text(
                text = subtitle,
                color = GlassSubtitleColor,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
