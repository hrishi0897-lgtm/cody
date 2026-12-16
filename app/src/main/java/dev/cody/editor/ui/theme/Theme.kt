package dev.cody.editor.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val CodyDarkColors = darkColorScheme(
    primary = Color(0xFF569CD6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF264F78),
    onPrimaryContainer = Color(0xFFD4D4D4),
    secondary = Color(0xFF4EC9B0),
    onSecondary = Color(0xFF101010),
    background = Color(0xFF1E1E1E),
    onBackground = Color(0xFFD4D4D4),
    surface = Color(0xFF1E1E1E),
    onSurface = Color(0xFFD4D4D4),
    surfaceVariant = Color(0xFF252526),
    onSurfaceVariant = Color(0xFFCCCCCC),
    outline = Color(0xFF3C3C3C),
)

@Composable
fun CodyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CodyDarkColors,
        content = content,
    )
}
