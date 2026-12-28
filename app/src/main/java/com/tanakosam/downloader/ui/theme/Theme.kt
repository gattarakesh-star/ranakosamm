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
    primary = Violet400,
    onPrimary = Violet950,

    primaryContainer = Violet900,
    onPrimaryContainer = Violet100,

    secondary = Color(0xFFC9BFF5),
    onSecondary = Color(0xFF2F2650),

    background = Color(0xFF000000),
    onBackground = Color(0xFFF5F6FA),

    surface = Color(0xFF111216),
    onSurface = Color(0xFFF5F6FA),

    surfaceVariant = Color(0xFF191A20),
    onSurfaceVariant = Color(0xFFA0A6B4),

    surfaceTint = Color(0xFF111216),

    error = Red500,
    onError = Color.White,

    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFEE2E2),

    outline = Color(0xFF4A4D5C),
    outlineVariant = Color(0xFF282A33),

    inverseSurface = Color(0xFFE2E8F0),
    inverseOnSurface = Slate900,
    inversePrimary = Violet700
)

private val LightColorScheme = lightColorScheme(
    primary = Violet700,
    onPrimary = Color.White,

    primaryContainer = Violet100,
    onPrimaryContainer = Violet950,

    secondary = Color(0xFF625B71),
    onSecondary = Color.White,

    background = Slate50,
    onBackground = LightTextPrimary,

    surface = Color.White,
    onSurface = LightTextPrimary,

    surfaceVariant = Slate100,
    onSurfaceVariant = LightTextSecondary,

    error = Red500,
    onError = Color.White,

    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B),

    outline = LightOutline,
    outlineVariant = Color(0xFFE2E8F0),

    inverseSurface = Slate800,
    inverseOnSurface = Color(0xFFE6EEF5),
    inversePrimary = Violet400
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

            if (darkTheme) {
                dynamicDarkColorScheme(context)
            } else {
                dynamicLightColorScheme(context)
            }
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
