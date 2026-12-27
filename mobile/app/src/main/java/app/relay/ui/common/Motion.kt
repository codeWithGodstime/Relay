package app.relay.ui.common

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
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
 *  - Taps respond with a gentle spring squeeze (see [pressable]).
 *  - Things that appear pop in with a slight bounce ([popIn], [Motion.pop]).
 *  - A pushed screen glides in from the right while the one below drifts left ([pushIn], [pushOut], [recede]).
 *  - Everything else fades or slides on the same soft curve ([ease]).
 * Movement should feel calm, not snappy. Keep it under ~450 ms so the app never feels slow.
 */
object Motion {
    const val FAST_MS = 200
    const val BASE_MS = 320
    const val SLOW_MS = 420

    /** Leaves gently and settles slowly, so nothing starts or stops abruptly. */
    val Soft = CubicBezierEasing(0.3f, 0f, 0.1f, 1f)

    /** Squeeze on press and release. Soft, with a hint of overshoot on the way back. */
    fun <T> press(): SpringSpec<T> = spring(dampingRatio = 0.6f, stiffness = 380f)

    /** Pop-in for chips, badges, and icons. Bouncy enough to feel alive, settles fast. */
    fun <T> pop(): SpringSpec<T> = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow)

    /** Standard ease for slides, fades, and colour changes. */
    fun <T> ease(durationMs: Int = BASE_MS) = tween<T>(durationMillis = durationMs, easing = Soft)

    /**
     * A pushed screen (a chat, add contact, the security code) arriving over the current one. It stays solid: fading
     * it as well would show both screens through each other.
     */
    fun pushIn(): EnterTransition = slideInHorizontally(ease(SLOW_MS)) { it }

    /** The same screen leaving on Back. */
    fun pushOut(): ExitTransition = slideOutHorizontally(ease(SLOW_MS)) { it }
}

/** Drifts the screen left and dims it a little while [covered] by a pushed screen, and brings it back after. */
@Composable
fun Modifier.recede(covered: Boolean): Modifier {
    val progress by animateFloatAsState(if (covered) 1f else 0f, Motion.ease(Motion.SLOW_MS), label = "recede")
    return this.graphicsLayer {
        translationX = -size.width * 0.2f * progress
        alpha = 1f - 0.4f * progress
    }
}

/**
 * A tappable area that squeezes slightly while pressed, then springs back. Use it on rows, chips, and
 * cards instead of a plain `clickable`, so every tap gets the same feedback. The touch ripple stays inside [shape].
 * Put the background and border after it, so they squeeze too.
 */
fun Modifier.pressable(
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    pressedScale: Float = 0.97f,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = Motion.press(),
        label = "press-scale",
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clip(shape)
        .clickable(
            interactionSource = source,
            indication = LocalIndication.current,
            enabled = enabled,
            role = Role.Button,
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
