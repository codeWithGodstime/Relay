package app.relay.ui.chats

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.ChatPreview
import app.relay.ui.common.EmptyState
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary
import app.relay.ui.theme.Warning

enum class ChatsState { Loading, Empty, Populated, Offline }

/** Conversation list. Bottom tabs are passed in so the shell owns navigation. */
@Composable
fun ChatsScreen(
    state: ChatsState,
    chats: List<ChatPreview>,
    onOpenChat: (ChatPreview) -> Unit,
    onNewChat: () -> Unit,
    onSearch: () -> Unit,
    onFindContacts: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                title = { Text("Chats", color = TextPrimary, fontSize = 28.sp, fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = onSearch) { Icon(Icons.Filled.Search, contentDescription = "Search chats") }
                    IconButton(onClick = onNewChat) { Icon(Icons.Filled.Edit, contentDescription = "New chat") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
        bottomBar = bottomBar,
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (state == ChatsState.Offline) {
                ConnectingBanner()
            }
            when (state) {
                ChatsState.Loading -> SkeletonRows()
                ChatsState.Empty -> EmptyState(
                    icon = Icons.AutoMirrored.Filled.Chat,
                    title = "No chats yet",
                    body = "Start a conversation with someone in your contacts.",
                    actionLabel = "Find contacts",
                    onAction = onFindContacts,
                )
                ChatsState.Populated, ChatsState.Offline -> LazyColumn {
                    items(chats, key = { it.name }) { chat ->
                        ChatRow(chat, onClick = { onOpenChat(chat) })
                        HorizontalDivider(color = Border)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectingBanner() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(Warning.copy(alpha = 0.15f))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text("Connecting…", color = Warning, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/** 72dp row: avatar, name, preview, time, unread badge. */
@Composable
private fun ChatRow(chat: ChatPreview, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        InitialsAvatar(initials = chat.initials, size = 56.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                chat.name,
                color = TextPrimary,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                chat.preview,
                color = TextMuted,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(chat.time, color = TextMuted, fontSize = 12.sp, lineHeight = 16.sp)
            if (chat.unread > 0) {
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .size(width = 22.dp, height = 22.dp)
                        .background(Primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(chat.unread.toString(), color = Background, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun SkeletonRows() {
    val pulse by rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1200, easing = LinearEasing), RepeatMode.Reverse),
        label = "shimmer-alpha",
    )
    Column {
        repeat(6) {
            Row(
                modifier = Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 16.dp).alpha(pulse),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(56.dp).background(Surface, CircleShape))
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.width(160.dp).height(14.dp).background(Surface, RoundedCornerShape(4.dp)))
                    Box(Modifier.width(220.dp).height(12.dp).background(Surface, RoundedCornerShape(4.dp)))
                }
            }
        }
    }
}
