package app.relay.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.launch
import app.relay.ui.theme.Background
import app.relay.ui.theme.Surface

/**
 * The motion rules for the whole app, so every screen moves the same way.
 *  - Taps respond with a quick spring squeeze (see [pressable]).
 *  - Things that appear pop in with a slight bounce ([popIn], [Motion.pop]).
 *  - Screens slide or cross-fade with standard ease-out tweens (durations below).
 * Keep durations short. Anything over ~300 ms starts to feel slow in a chat app.
 */
object Motion {
    const val FAST_MS = 160
    const val BASE_MS = 240
    const val SLOW_MS = 320

    /** Squeeze on press and release. Quick, with a little overshoot. */
    fun <T> press(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)

    /** Pop-in for chips, badges, and icons. Bouncy enough to feel alive, settles fast. */
    fun <T> pop(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow)

    /** Standard ease for slides, fades, and colour changes. */
    fun <T> ease(durationMs: Int = BASE_MS) = tween<T>(durationMillis = durationMs, easing = FastOutSlowInEasing)
}

/**
 * A tappable area that squeezes slightly while pressed, then springs back. Use it on rows, chips, and
 * cards instead of a plain `clickable`, so every tap gets the same feedback.
 */
fun Modifier.pressable(enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = Motion.press(),
        label = "press-scale",
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = source,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = onClick,
        )
}

/** Looping 0 to 1 progress for skeleton shimmers. Read once per screen and pass it to [shimmer]. */
@Composable
fun shimmerProgress(): Float {
    val transition = rememberInfiniteTransition(label = "shimmer")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1100, easing = LinearEasing)),
        label = "shimmer-progress",
    ).value
}

/** A skeleton block: a surface colour with a light band sweeping across it. */
fun Modifier.shimmer(progress: Float, shape: Shape): Modifier = this.clip(shape).drawBehind {
    drawRect(Surface)
    val width = size.width
    val x = (progress * 2f - 1f) * width
    drawRect(
        brush = Brush.linearGradient(
            colors = listOf(Color.Transparent, Background.copy(alpha = 0.75f), Color.Transparent),
            start = Offset(x, 0f),
            end = Offset(x + width, 0f),
        ),
    )
}

/** Fades in and rises 24dp into place when a screen first appears. Used for whole onboarding screens. */
@Composable
fun Modifier.riseIn(): Modifier {
    val fade = remember { Animatable(0f) }
    val rise = remember { Animatable(24f) }
    LaunchedEffect(Unit) {
        launch { fade.animateTo(1f, Motion.ease(Motion.SLOW_MS)) }
        rise.animateTo(0f, Motion.ease(Motion.SLOW_MS))
    }
    return this.graphicsLayer {
        alpha = fade.value
        translationY = rise.value * density
    }
}

/** Fades and springs an element in when it first appears on screen. */
@Composable
fun Modifier.popIn(): Modifier {
    val scale = remember { Animatable(0.85f) }
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        launch { alpha.animateTo(1f, Motion.ease(Motion.BASE_MS)) }
        scale.animateTo(1f, Motion.pop())
    }
    return this.graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
        this.alpha = alpha.value
    }
}
