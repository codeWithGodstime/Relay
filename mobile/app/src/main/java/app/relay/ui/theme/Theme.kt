package app.relay.ui.theme

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Tokens from design/relay-design-system.md, section 2.
val Primary = Color(0xFF327A5A)
val PrimaryPressed = Color(0xFF2A684C)
val PrimarySoft = Color(0xFFEAF3EE)
val Background = Color(0xFFFCFDFC)
val Surface = Color(0xFFF2F6F4)
val Border = Color(0xFFE6ECE9)
val TextPrimary = Color(0xFF26322C)
val TextMuted = Color(0xFF616E67)
val Error = Color(0xFFBE4B42)
val Success = Color(0xFF5DB592)
val Warning = Color(0xFF8F5C10)

/** Corners, from the same section. Buttons are full pills; everything else is well rounded. */
val ButtonShape = CircleShape
val FieldShape = RoundedCornerShape(18.dp)
val CardShape = RoundedCornerShape(24.dp)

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
