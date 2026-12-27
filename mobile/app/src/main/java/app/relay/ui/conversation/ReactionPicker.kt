package app.relay.ui.conversation

import app.relay.ui.theme.CardShape
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import app.relay.ui.common.Motion
import app.relay.ui.common.pressable
import app.relay.ui.theme.Background
import app.relay.ui.theme.Primary
import app.relay.ui.theme.PrimarySoft
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextPrimary

/** The reactions on offer, in the order they appear. */
val ReactionOptions = listOf(
    "❤️", // red heart
    "👍", // thumbs up
    "😂", // face with tears of joy
    "😮", // face with open mouth
    "😢", // crying face
    "🙏", // folded hands
)

/**
 * Message actions sheet, opened by a long press or the options button: reply, then reactions. Tapping an emoji sets this phone's reaction; tapping
 * the one already set removes it. [current] is this phone's reaction now, if any.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReactionPicker(
    current: String?,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    onReply: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Background,
    ) {
        // Reply sits above the emoji row, so it is the first thing a long press offers.
        if (onReply != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pressable(shape = CardShape, onClick = onReply)
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(40.dp).clip(CircleShape).background(PrimarySoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.Reply,
                        contentDescription = null,
                        tint = Primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text("Reply", color = TextPrimary, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReactionOptions.forEachIndexed { index, emoji ->
                ReactionOption(
                    emoji = emoji,
                    selected = emoji == current,
                    index = index,
                    onClick = { onPick(emoji) },
                )
            }
        }
        // Keeps the emoji row clear of the gesture bar.
        Spacer(Modifier.height(24.dp))
    }
}

/** One emoji in the sheet. Pops in with a short stagger, then squeezes on tap like every other control. */
@Composable
private fun ReactionOption(emoji: String, selected: Boolean, index: Int, onClick: () -> Unit) {
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(index * STAGGER_MS)
        appear.animateTo(1f, Motion.pop())
    }
    val background by animateColorAsState(
        targetValue = if (selected) PrimarySoft else Surface,
        animationSpec = tween(Motion.FAST_MS),
        label = "reaction-background",
    )
    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = appear.value
                scaleY = appear.value
            }
            .size(56.dp)
            .pressable(shape = CircleShape, pressedScale = 0.86f, onClick = onClick)
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Text(emoji, fontSize = 26.sp)
    }
}

private const val STAGGER_MS = 45L
