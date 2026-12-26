package app.relay.ui.common

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.getValue
import androidx.compose.material3.BadgedBox
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import app.relay.ui.theme.Background
import app.relay.ui.theme.Primary
import app.relay.ui.theme.PrimarySoft
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

enum class MainTab(val label: String, val icon: ImageVector) {
    Chats("Chats", Icons.AutoMirrored.Filled.Chat),
    Contacts("Contacts", Icons.Filled.Contacts),
    Settings("Settings", Icons.Filled.Settings),
}

/** Bottom tabs. Shown on Chats, Contacts, and Settings only. [unread] is the number of unread messages in all chats. */
@Composable
fun RelayBottomBar(selected: MainTab, unread: Int, onSelect: (MainTab) -> Unit) {
    NavigationBar(containerColor = Background) {
        MainTab.entries.forEach { tab ->
            val scale by animateFloatAsState(if (tab == selected) 1.08f else 1f, Motion.pop(), label = "tab-icon")
            NavigationBarItem(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                icon = {
                    BadgedBox(badge = { if (tab == MainTab.Chats) UnreadBadge(unread) }) {
                        Icon(
                            tab.icon,
                            contentDescription = null, // the label already says it
                            modifier = Modifier.graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            },
                        )
                    }
                },
                label = { Text(tab.label, fontSize = 14.sp, fontWeight = FontWeight.Medium) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = Primary,
                    selectedTextColor = Primary,
                    indicatorColor = PrimarySoft,
                    unselectedIconColor = TextMuted,
                    unselectedTextColor = TextMuted,
                ),
            )
        }
    }
}

/** Centred icon in a primary-soft circle, title, one body line, optional action. */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box64(icon)
        Spacer(Modifier.height(16.dp))
        Text(title, color = TextPrimary, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(body, color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp, textAlign = TextAlign.Center)
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(24.dp))
            RelayPrimaryButton(text = actionLabel, onClick = onAction)
        }
    }
}

@Composable
private fun Box64(icon: ImageVector) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier.popIn().size(64.dp).background(PrimarySoft, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Primary, modifier = Modifier.size(32.dp))
    }
}
