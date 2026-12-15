package app.relay.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Tokens from design/relay-design-system.md, section 2.
val Primary = Color(0xFF0B7A4B)
val PrimaryPressed = Color(0xFF086139)
val PrimarySoft = Color(0xFFE7F4EE)
val Background = Color(0xFFFFFFFF)
val Surface = Color(0xFFF5F7F6)
val Border = Color(0xFFE4E7EC)
val TextPrimary = Color(0xFF101828)
val TextMuted = Color(0xFF667085)
val Error = Color(0xFFD92D20)
val Success = Color(0xFF12B76A)
val Warning = Color(0xFFF79009)

private val RelayColors = lightColorScheme(
    primary = Primary,
    onPrimary = Color.White,
    primaryContainer = PrimarySoft,
    background = Background,
    surface = Surface,
    outline = Border,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextMuted,
    error = Error,
)

@Composable
fun RelayTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = RelayColors, content = content)
}
