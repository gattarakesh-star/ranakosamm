package com.tanakosam.downloader.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val DarkColorScheme = darkColorScheme(
    primary = Teal500,
    onPrimary = Color(0xFF003731),
    primaryContainer = Teal900,
    onPrimaryContainer = Teal100,
    secondary = Color(0xFFB1CCC8),
    background = Slate900,
    onBackground = Color(0xFFE6EEF5),
    surface = Slate800,
    onSurface = Color(0xFFE6EEF5),
    surfaceVariant = Color(0xFF334155),
    onSurfaceVariant = Color(0xFFCBD5E1),
    error = Red500
)

private val LightColorScheme = lightColorScheme(
    primary = Teal700,
    onPrimary = Color.White,
    primaryContainer = Teal100,
    onPrimaryContainer = Teal900,
    secondary = Color(0xFF4A6360),
    background = Slate50,
    onBackground = Color(0xFF191C1C),
    surface = Color.White,
    onSurface = Color(0xFF191C1C),
    surfaceVariant = Slate100,
    onSurfaceVariant = Color(0xFF475569),
    error = Red500
)

@Composable
fun TanaKosamTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
