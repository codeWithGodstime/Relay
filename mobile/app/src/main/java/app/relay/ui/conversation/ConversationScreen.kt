package app.relay.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error as ErrorIcon
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.MessagePreview
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Success
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary
import app.relay.ui.theme.Warning

enum class ConversationState { Loading, Empty, Populated, Offline }

/** One conversation. Shows loading, empty, failed sends, typing, and offline. */
@Composable
fun ConversationScreen(
    contactName: String,
    contactInitials: String,
    statusLine: String,
    state: ConversationState,
    messages: List<MessagePreview>,
    typing: Boolean,
    keyChanged: Boolean,
    onBack: () -> Unit,
    onOpenSecurity: () -> Unit,
    onTyping: () -> Unit,
    onSend: (String) -> Unit,
    onRetry: (MessagePreview) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    // Tapping the name opens the security code for this contact.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(onClick = onOpenSecurity),
                    ) {
                        InitialsAvatar(initials = contactInitials, size = 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                contactName,
                                color = TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    keyChanged -> "Security code changed"
                                    else -> statusLine
                                },
                                color = if (keyChanged || state == ConversationState.Offline) Warning else Primary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
        bottomBar = {
            Composer(
                value = draft,
                onValueChange = {
                    draft = it
                    if (it.isNotBlank()) onTyping()
                },
                onSend = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        onSend(text)
                        draft = ""
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (state == ConversationState.Offline) {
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

            when (state) {
                ConversationState.Loading -> LoadingBubbles()
                ConversationState.Empty -> EmptyThread(contactInitials, contactName)
                ConversationState.Populated, ConversationState.Offline -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item(key = "today") { DateSeparator("Today") }
                        items(messages, key = { it.id }) { message ->
                            MessageBubble(message, onRetry = { onRetry(message) })
                        }
                        if (typing) {
                            item(key = "typing") { TypingBubble() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DateSeparator(label: String) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            label,
            color = TextMuted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier
                .background(Surface, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }
}

/** Max 75% width, 16dp radius with a 4dp tail corner. */
@Composable
private fun MessageBubble(message: MessagePreview, onRetry: () -> Unit) {
    val outgoing = message.outgoing
    val tail = if (outgoing) RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp)
    else RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (outgoing && message.failed) {
            IconButton(
                onClick = onRetry,
                modifier = Modifier.size(40.dp),
                colors = IconButtonDefaults.iconButtonColors(contentColor = Error),
            ) { Icon(Icons.Filled.Refresh, contentDescription = "Retry sending") }
        }
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .background(if (outgoing) Primary else Surface, tail)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
        ) {
            Text(
                message.text,
                color = if (outgoing) Background else TextPrimary,
                fontSize = 16.sp,
                lineHeight = 24.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message.time, color = if (outgoing) Background else TextMuted, fontSize = 12.sp, lineHeight = 16.sp)
                if (outgoing) {
                    Spacer(Modifier.width(4.dp))
                    when {
                        message.failed -> Icon(Icons.Filled.ErrorIcon, contentDescription = "Failed", tint = Error, modifier = Modifier.size(16.dp))
                        message.read -> Icon(Icons.Filled.DoneAll, contentDescription = "Read", tint = Success, modifier = Modifier.size(16.dp))
                        else -> Icon(Icons.Filled.DoneAll, contentDescription = "Sent", tint = Background, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TypingBubble() {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Row(
            modifier = Modifier
                .background(Surface, RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(3) {
                Box(Modifier.size(6.dp).background(TextMuted, CircleShape))
            }
        }
    }
}

@Composable
private fun LoadingBubbles() {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.width(200.dp).height(44.dp).background(Surface, RoundedCornerShape(16.dp)))
        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 120.dp)
                .height(56.dp)
                .background(Border, RoundedCornerShape(16.dp)),
        )
        Box(Modifier.width(150.dp).height(40.dp).background(Surface, RoundedCornerShape(16.dp)))
    }
}

@Composable
private fun EmptyThread(initials: String, name: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        InitialsAvatar(initials = initials, size = 56.dp)
        Spacer(Modifier.height(16.dp))
        Text("Say hello", color = TextPrimary, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            "Start a conversation with $name. Messages are fast and reliable.",
            color = TextMuted,
            fontSize = 16.sp,
            lineHeight = 24.sp,
        )
    }
}

@Composable
private fun Composer(value: String, onValueChange: (String) -> Unit, onSend: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Attachment icon is shown per the design. File uploads are out of scope, so it is disabled.
        IconButton(onClick = {}, enabled = false) {
            Icon(Icons.Filled.Add, contentDescription = "Attachments (not available)")
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            placeholder = { Text("Message", color = TextMuted) },
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        IconButton(
            onClick = onSend,
            modifier = Modifier
                .size(44.dp)
                .background(Primary, CircleShape),
            colors = IconButtonDefaults.iconButtonColors(contentColor = Background),
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
    }
}
