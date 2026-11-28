package com.example.audio_app.ui.theme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val BeanLight = lightColorScheme(
    primary = Color(0xFF50745E), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2EDDF), onPrimaryContainer = Color(0xFF263C2D),
    secondary = Color(0xFF677A6C), secondaryContainer = Color(0xFFEBF0E7),
    tertiary = Color(0xFFB87D5B), tertiaryContainer = Color(0xFFF6EADD),
    background = Color(0xFFF6F8F3), onBackground = Color(0xFF24352C),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF24352C),
    surfaceContainer = Color(0xFFFFFFFF), onSurfaceVariant = Color(0xFF7A867D),
    outline = Color(0xFFA7B4A8), outlineVariant = Color(0xFFE2E8DE),
    error = Color(0xFFB65D4A),
)
private val BeanDark = darkColorScheme(
    primary = Color(0xFFAACDB1), primaryContainer = Color(0xFF304D39),
    onPrimary = Color(0xFF193323), onPrimaryContainer = Color(0xFFDDEBDA),
    background = Color(0xFF17201B), surface = Color(0xFF202C24),
    surfaceContainer = Color(0xFF202C24), onSurface = Color(0xFFE2E9DE),
    onSurfaceVariant = Color(0xFFA3B1A5), secondaryContainer = Color(0xFF35483B),
)
@Composable
fun AudioAPPTheme(darkTheme: Boolean = androidx.compose.foundation.isSystemInDarkTheme(), dynamicColor: Boolean = false, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) BeanDark else BeanLight, typography = Typography, content = content)
}
