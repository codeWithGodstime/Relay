package app.relay.ui.common

import app.relay.ui.theme.TextPrimary
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.Surface
import app.relay.ui.theme.Error
import app.relay.ui.theme.Border
import app.relay.ui.theme.FieldShape
import app.relay.ui.theme.ButtonShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextField
import androidx.compose.material3.Icon
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.border
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.scaleOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.ui.theme.Background
import app.relay.ui.theme.Primary
import app.relay.ui.theme.PrimarySoft
import app.relay.ui.theme.PrimaryPressed
import app.relay.ui.theme.Success

/** Primary button: 52dp tall, full width, pill shaped, label 16/600. Squeezes softly on press, cross-fades to a spinner. */
@Composable
fun RelayPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    color: Color = Primary,
    pressedColor: Color = PrimaryPressed,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled && !loading) 0.97f else 1f,
        animationSpec = Motion.press(),
        label = "button-press",
    )
    val container by animateColorAsState(
        targetValue = when {
            !enabled && !loading -> color.copy(alpha = 0.4f)
            pressed -> pressedColor
            else -> color
        },
        animationSpec = tween(Motion.FAST_MS),
        label = "button-color",
    )
    Button(
        onClick = onClick,
        enabled = enabled && !loading,
        interactionSource = source,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        shape = ButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = Color.White,
            disabledContainerColor = container,
            disabledContentColor = Color.White,
        ),
    ) {
        AnimatedContent(
            targetState = loading,
            transitionSpec = { fadeIn(tween(Motion.FAST_MS)) togetherWith fadeOut(tween(Motion.FAST_MS)) },
            label = "button-content",
        ) { isLoading ->
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = Color.White,
                    strokeWidth = 2.dp,
                )
            } else {
                Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** Text link in primary colour, 14/500. */
@Composable
fun RelayTextLink(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .pressable(shape = ButtonShape, pressedScale = 0.94f, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Primary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/** A round icon button that squeezes on press, like every other control. */
@Composable
fun RelayIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    size: Dp = 48.dp,
    iconSize: Dp = 24.dp,
    enabled: Boolean = true,
    tint: Color = TextPrimary,
) {
    Box(
        modifier = Modifier
            .size(size)
            .pressable(enabled = enabled, shape = CircleShape, pressedScale = 0.86f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** The one-line text input: 52dp, soft fill, rounded, with an outline that eases in on focus or error. */
@Composable
fun RelayTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val outline by animateColorAsState(
        targetValue = when {
            isError -> Error
            focused -> Primary.copy(alpha = 0.6f)
            else -> Border
        },
        animationSpec = Motion.ease(),
        label = "field-outline",
    )
    TextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, color = TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = leadingIcon,
        singleLine = true,
        isError = isError,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        interactionSource = source,
        shape = FieldShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Surface,
            unfocusedContainerColor = Surface,
            errorContainerColor = Surface,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            errorIndicatorColor = Color.Transparent,
        ),
        modifier = modifier.height(52.dp).border(1.5.dp, outline, FieldShape),
    )
}

/** How many messages are unread. Pops in with the first one, rolls to each new count, and fades out once read. */
@Composable
fun UnreadBadge(count: Int, modifier: Modifier = Modifier) {
    // The last real count stays on the badge while it fades out, so it never flashes "0".
    var shown by remember { mutableIntStateOf(count) }
    if (count > 0) shown = count
    AnimatedVisibility(
        visible = count > 0,
        modifier = modifier,
        enter = scaleIn(Motion.pop(), initialScale = 0.4f) + fadeIn(Motion.ease()),
        exit = scaleOut(Motion.ease(), targetScale = 0.6f) + fadeOut(Motion.ease()),
    ) {
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                .background(Primary, CircleShape)
                .padding(horizontal = 6.dp)
                .clearAndSetSemantics { contentDescription = "$shown unread" },
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = shown,
                transitionSpec = {
                    (slideInVertically(Motion.ease()) { it / 2 } + fadeIn(Motion.ease())) togetherWith
                        (slideOutVertically(Motion.ease()) { -it / 2 } + fadeOut(Motion.ease(Motion.FAST_MS)))
                },
                label = "unread-count",
            ) { number ->
                Text(
                    if (number > 99) "99+" else number.toString(),
                    color = Color.White,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** Circular initials avatar on primary-soft, or on [container] where the row itself is that colour. [online] adds a green dot at the bottom right. */
@Composable
fun InitialsAvatar(initials: String, size: Dp, online: Boolean = false, container: Color = PrimarySoft) {
    Box {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(container),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                initials,
                color = Primary,
                fontSize = (size.value * 0.36f).sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (online) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(size * 0.28f)
                    .background(Background, CircleShape)
                    .padding(2.dp)
                    .background(Success, CircleShape)
                    .semantics { contentDescription = "Online" },
            )
        }
    }
}
