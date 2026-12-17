package app.relay.ui.conversation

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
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
 * Bottom sheet opened by a long press on a message. Tapping an emoji sets this phone's reaction; tapping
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
            Text(
                "Reply",
                color = Primary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .fillMaxWidth()
                    .pressable(onClick = onReply)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            )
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
            .clip(CircleShape)
            .background(background)
            .pressable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(emoji, fontSize = 26.sp)
    }
}

private const val STAGGER_MS = 45L
