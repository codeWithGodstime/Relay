package app.relay.ui.call

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.BluetoothAudio
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Headset
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.call.AudioRoute
import app.relay.call.CallNotifications
import app.relay.call.CallPhase
import app.relay.call.CallUi
import app.relay.data.formatNgPhone
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayIconButton
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.common.RelayTextLink
import app.relay.ui.theme.Background
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary
import kotlinx.coroutines.delay

/**
 * The current call: who it is with, where it stands, and its buttons. The buttons stay at the bottom, and what is above
 * them scrolls when there is not room for it, as with large text or in landscape.
 */
@Composable
fun CallScreen(
    call: CallUi,
    routes: List<AudioRoute>,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onHangUp: () -> Unit,
    onToggleMute: () -> Unit,
    onChooseRoute: (AudioRoute) -> Unit,
    onResume: () -> Unit,
    modifier: Modifier = Modifier,
    microphoneRefused: Boolean = false,
    onOpenSettings: () -> Unit = {},
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxSize()
            .background(Background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
        ) {
            // The initials are decoration beside the name: not read out, and not enlarged out of their circle.
            val density = LocalDensity.current
            Box(Modifier.clearAndSetSemantics {}) {
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
                    InitialsAvatar(initials = call.initials, size = 96.dp)
                }
            }
            Spacer(Modifier.height(16.dp))
            val number = formatNgPhone(call.phone)
            val name = call.name.ifBlank { number }
            Text(
                name,
                color = TextPrimary,
                fontSize = 28.sp,
                lineHeight = 34.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            if (!call.saved && name != number && name != call.phone) {
                Text(number, color = TextMuted, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(8.dp))

            // Set while the audio is up, when the time is shown in place of the status.
            val since = call.connectedAtMs?.takeIf { call.phase == CallPhase.Active && !call.held }
            val elapsed by produceState(0L, since) {
                while (since != null) {
                    val ms = SystemClock.elapsedRealtime() - since
                    value = ms / 1000
                    delay(1000 - ms % 1000)
                }
            }
            Text(
                if (since != null) DateUtils.formatElapsedTime(elapsed) else CallNotifications.status(call),
                color = TextMuted,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                textAlign = TextAlign.Center,
                // A change of status is read out, the ticking time is not.
                modifier = if (since != null) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )

            if (call.phase != CallPhase.Incoming) {
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Lock, null, tint = TextMuted, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Encrypted end to end", color = TextMuted, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }

            if (microphoneRefused) {
                Spacer(Modifier.height(24.dp))
                Text(
                    "Relay needs the microphone for calls. Allow it in settings.",
                    color = Error,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                RelayTextLink("Open settings", onClick = onOpenSettings)
            }
        }
        Spacer(Modifier.height(16.dp))

        if (call.held) {
            RelayPrimaryButton("Resume", onClick = onResume, modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }

        when (call.phase) {
            CallPhase.Incoming -> Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
            ) {
                RelayPrimaryButton(
                    "Decline",
                    onClick = onDecline,
                    modifier = Modifier.weight(1f),
                    color = Error,
                    pressedColor = lerp(Error, Color.Black, 0.12f),
                )
                RelayPrimaryButton("Answer", onClick = onAnswer, modifier = Modifier.weight(1f))
            }

            // Nothing left to press. Holds the buttons' room, so that the name does not jump.
            CallPhase.Ended -> Spacer(Modifier.height(64.dp))

            else -> Row(
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Mute is a switch to TalkBack, which the icon button inside cannot say.
                Box(
                    Modifier
                        .background(if (call.muted) Primary else Surface, CircleShape)
                        .clearAndSetSemantics {
                            contentDescription = "Mute"
                            role = Role.Switch
                            toggleableState = ToggleableState(call.muted)
                            onClick {
                                onToggleMute()
                                true
                            }
                        },
                ) {
                    RelayIconButton(
                        if (call.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                        contentDescription = "Mute",
                        onClick = onToggleMute,
                        size = 64.dp,
                        iconSize = 28.dp,
                        tint = if (call.muted) Color.White else TextPrimary,
                    )
                }

                Box(Modifier.background(Error, CircleShape)) {
                    RelayIconButton(
                        Icons.Outlined.CallEnd,
                        contentDescription = "End call",
                        onClick = onHangUp,
                        size = 64.dp,
                        iconSize = 28.dp,
                        tint = Color.White,
                    )
                }

                // With a headset there are more than two places for the audio, so the button opens a list of them.
                val headset = routes.any {
                    it.kind == AudioRoute.Kind.Bluetooth || it.kind == AudioRoute.Kind.Headset
                }
                val current = routes.firstOrNull { it.selected }
                val speakerOn = current?.kind == AudioRoute.Kind.Speaker
                // Where a press moves the audio without a list: off the speaker to the earpiece, or on to it.
                val other = if (speakerOn) {
                    routes.firstOrNull { it.kind == AudioRoute.Kind.Earpiece }
                        ?: routes.firstOrNull { it.kind != AudioRoute.Kind.Speaker }
                } else {
                    routes.firstOrNull { it.kind == AudioRoute.Kind.Speaker }
                }
                val enabled = headset || other != null
                val lit = speakerOn && !headset
                val label = if (headset) "Audio output" else "Speaker"
                val icon: ImageVector = when (current?.kind?.takeIf { headset }) {
                    AudioRoute.Kind.Bluetooth -> Icons.Outlined.BluetoothAudio
                    AudioRoute.Kind.Headset -> Icons.Outlined.Headset
                    AudioRoute.Kind.Earpiece -> Icons.Outlined.PhoneInTalk
                    else -> Icons.AutoMirrored.Outlined.VolumeUp
                }
                var listOpen by remember { mutableStateOf(false) }
                val press: () -> Unit = {
                    if (headset) listOpen = true else other?.let(onChooseRoute)
                }
                Box {
                    Box(
                        Modifier
                            .background(if (lit) Primary else Surface, CircleShape)
                            .clearAndSetSemantics {
                                contentDescription = label
                                if (headset) {
                                    role = Role.Button
                                    stateDescription = current?.name.orEmpty()
                                } else {
                                    role = Role.Switch
                                    toggleableState = ToggleableState(speakerOn)
                                }
                                if (!enabled) disabled()
                                onClick {
                                    press()
                                    true
                                }
                            },
                    ) {
                        RelayIconButton(
                            icon,
                            contentDescription = label,
                            onClick = press,
                            size = 64.dp,
                            iconSize = 28.dp,
                            enabled = enabled,
                            tint = when {
                                lit -> Color.White
                                enabled -> TextPrimary
                                else -> TextMuted.copy(alpha = 0.4f)
                            },
                        )
                    }
                    DropdownMenu(expanded = listOpen && headset, onDismissRequest = { listOpen = false }) {
                        routes.forEach { route ->
                            DropdownMenuItem(
                                text = { Text(route.name, color = TextPrimary, fontSize = 16.sp) },
                                leadingIcon = {
                                    Icon(
                                        when (route.kind) {
                                            AudioRoute.Kind.Bluetooth -> Icons.Outlined.BluetoothAudio
                                            AudioRoute.Kind.Headset -> Icons.Outlined.Headset
                                            AudioRoute.Kind.Earpiece -> Icons.Outlined.PhoneInTalk
                                            else -> Icons.AutoMirrored.Outlined.VolumeUp
                                        },
                                        contentDescription = null,
                                        tint = TextMuted,
                                    )
                                },
                                trailingIcon = if (route.selected) {
                                    { Icon(Icons.Outlined.Check, contentDescription = null, tint = Primary) }
                                } else {
                                    null
                                },
                                onClick = {
                                    listOpen = false
                                    onChooseRoute(route)
                                },
                                modifier = Modifier.semantics { selected = route.selected },
                            )
                        }
                    }
                }
            }
        }
    }
}
