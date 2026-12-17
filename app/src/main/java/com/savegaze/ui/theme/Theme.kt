package com.savegaze.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

@Immutable
data class SaveGazeSemanticColors(
    val cardSurface: Color,
    val cardBorder: Color,
    val subtleSurface: Color,
    val ctaContainer: Color,
    val ctaContent: Color,
    val positive: Color,
    val warning: Color,
    val destructive: Color
)

private val DarkSemanticColors = SaveGazeSemanticColors(
    cardSurface = Color(0xFF16191D),
    cardBorder = Color(0xFF23272F),
    subtleSurface = Color(0xFF1E2229),
    ctaContainer = Color(0xFFE8EAEE),
    ctaContent = Color(0xFF0E1012),
    positive = Color(0xFF4CAF82),
    warning = Color(0xFFD49B4B),
    destructive = Color(0xFFE05A5A)
)

private val LightSemanticColors = SaveGazeSemanticColors(
    cardSurface = Color(0xFFFFFFFF),
    cardBorder = Color(0xFFE3E6EC),
    subtleSurface = Color(0xFFEEF0F3),
    ctaContainer = Color(0xFF16191D),
    ctaContent = Color(0xFFFFFFFF),
    positive = Color(0xFF1B7A52),
    warning = Color(0xFF9A6314),
    destructive = Color(0xFFC23B3B)
)

private val LocalSaveGazeColors = staticCompositionLocalOf { DarkSemanticColors }

val MaterialTheme.saveGazeColors: SaveGazeSemanticColors
    @Composable
    get() = LocalSaveGazeColors.current

@Composable
fun ctaButtonColors(): ButtonColors {
    val ext = MaterialTheme.saveGazeColors
    return ButtonDefaults.buttonColors(
        containerColor = ext.ctaContainer,
        contentColor = ext.ctaContent,
        disabledContainerColor = ext.subtleSurface,
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF5C8EE6),
    onPrimary = Color(0xFF091426),
    primaryContainer = Color(0xFF1A2538),
    onPrimaryContainer = Color(0xFFC7DAFA),
    secondary = Color(0xFF8E96A2),
    onSecondary = Color(0xFF0E1012),
    secondaryContainer = Color(0xFF21252C),
    onSecondaryContainer = Color(0xFFD6DCE5),
    tertiary = Color(0xFFD49B4B),
    onTertiary = Color(0xFF1D1405),
    tertiaryContainer = Color(0xFF332512),
    onTertiaryContainer = Color(0xFFF2D2A2),
    error = Color(0xFFE05A5A),
    onError = Color(0xFF240909),
    errorContainer = Color(0xFF331819),
    onErrorContainer = Color(0xFFF7C6C6),
    background = Color(0xFF0E1012),
    onBackground = Color(0xFFECEDF0),
    surface = Color(0xFF0E1012),
    onSurface = Color(0xFFECEDF0),
    surfaceVariant = Color(0xFF16191D),
    onSurfaceVariant = Color(0xFF8E96A2),
    outline = Color(0xFF333942),
    outlineVariant = Color(0xFF22262E)
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF2558B0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE3ECFA),
    onPrimaryContainer = Color(0xFF102A5C),
    secondary = Color(0xFF525A65),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE9ECF0),
    onSecondaryContainer = Color(0xFF1E242B),
    tertiary = Color(0xFF9A6314),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF8EBD6),
    onTertiaryContainer = Color(0xFF4C2E04),
    error = Color(0xFFC23B3B),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE8E8),
    onErrorContainer = Color(0xFF691818),
    background = Color(0xFFF5F6F7),
    onBackground = Color(0xFF14171A),
    surface = Color(0xFFF5F6F7),
    onSurface = Color(0xFF14171A),
    surfaceVariant = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFF5D6570),
    outline = Color(0xFFC8CED7),
    outlineVariant = Color(0xFFE3E6EC)
)

private val SaveGazeTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 28.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 18.sp,
        lineHeight = 24.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 19.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

@Composable
fun SaveGazeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                window.statusBarColor = colorScheme.background.toArgb()
                window.navigationBarColor = semanticColors.cardSurface.toArgb()
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalSaveGazeColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SaveGazeTypography,
            content = content
        )
    }
}

@Composable
fun SettingsSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp)
    )
}

@Composable
fun SaveGazeCard(
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val ext = MaterialTheme.saveGazeColors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = ext.cardSurface,
        border = BorderStroke(1.dp, ext.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(padding),
            content = content
        )
    }
}

@Composable
fun StatusDot(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 8.dp
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
    )
}
