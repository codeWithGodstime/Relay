package app.relay.ui.conversation

import kotlinx.coroutines.Job
import app.relay.ui.theme.FieldShape
import app.relay.ui.common.RelayIconButton
import app.relay.data.UnreadMark
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.automirrored.outlined.PhoneMissed
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.filled.Error as ErrorIcon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.MISSED_CALL_TEXT
import app.relay.data.MessagePreview
import app.relay.data.ReactionChip
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.Motion
import app.relay.ui.common.pressable
import app.relay.ui.common.popIn
import app.relay.ui.common.shimmer
import app.relay.ui.common.shimmerProgress
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.PrimarySoft
import app.relay.ui.theme.Success
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary
import app.relay.ui.theme.Warning
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class ConversationState { Loading, Empty, Populated, Offline }

/**
 * One row of the thread: the encryption note, a day label, the "unread messages" line, a message bubble, a line about
 * a call, or the typing indicator.
 */
private sealed interface ThreadRow {
    val key: String

    data object Encrypted : ThreadRow {
        override val key = "encrypted"
    }

    class KeyChanged(messageKey: Long, val self: Boolean) : ThreadRow {
        override val key = "key-changed-$messageKey"
    }

    class Day(val label: String) : ThreadRow {
        override val key = "day-$label"
    }

    // The key is the message's own key, not its server id, so a message keeps its row when the server numbers it.
    class Bubble(val message: MessagePreview, val first: Boolean, val last: Boolean) : ThreadRow {
        override val key = "msg-${message.key}"
    }

    class Call(val message: MessagePreview) : ThreadRow {
        override val key = "call-${message.key}"
    }

    class Unread(val count: Int) : ThreadRow {
        override val key = "unread"
    }

    data object Typing : ThreadRow {
        override val key = "typing"
    }
}

/** What the thread showed at the last layout, so the next one can tell what is new. Not state: nothing redraws from it. */
private class Followed {
    var messageKey: Long? = null
    var rowKey: String? = null
    var unread: UnreadMark? = null

    /** The last scroll asked for. One asked for while the thread loads only runs once it shows, so a newer one cancels it. */
    var scroll: Job? = null
}

/**
 * One conversation. Loading, empty, populated and offline states; failed sends; typing; reactions.
 * A long press (or a double tap for the heart) opens the reactions. Tapping a reaction chip toggles it.
 * [reactable] is false in group chats, where messages are not end-to-end encrypted yet. [onCall] is null there, since
 * only one-to-one chats have calls.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(
    contactName: String,
    contactInitials: String,
    statusLine: String,
    online: Boolean,
    state: ConversationState,
    messages: List<MessagePreview>,
    /** The messages missed before this chat was opened, or null. */
    unread: UnreadMark?,
    typing: Boolean,
    keyChanged: Boolean,
    reactable: Boolean,
    onBack: () -> Unit,
    onCall: (() -> Unit)?,
    onOpenSecurity: () -> Unit,
    onTyping: () -> Unit,
    onSend: (String, Long?) -> Unit,
    onRetry: (MessagePreview) -> Unit,
    onReact: (MessagePreview, String) -> Unit,
) {
    var pickerFor by remember { mutableStateOf<MessagePreview?>(null) }
    // The message the reader chose to reply to, or null. Its id goes with the next send.
    var replyingTo by remember { mutableStateOf<MessagePreview?>(null) }
    val textById = remember(messages) { messages.associate { it.id to it.text } }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // The list is reversed: index 0 is the newest row, at the bottom, and it stays anchored there as the
    // keyboard opens. Each day label sits above its first message, so it comes right after that message here.
    val rows = remember(messages, unread, typing, reactable) {
        buildRows(messages, unread, typing, encrypted = reactable).asReversed()
    }
    val scrolledUp by remember { derivedStateOf { listState.firstVisibleItemIndex > 1 } }

    // Runs before layout. Follows the thread when the reader just sent something, or is already at the bottom
    // and a new row arrived. Otherwise the reader's place is kept.
    // A chat with missed messages opens at the first of them, with the "unread" line near the top. When they all fit on
    // screen the list cannot scroll that far, and simply stays at the bottom.
    val followed = remember { Followed() }
    val unreadIndex = rows.indexOfFirst { it is ThreadRow.Unread }
    SideEffect {
        val newest = messages.lastOrNull()
        val newestRowKey = rows.firstOrNull()?.key
        val sentNewMessage = newest != null && newest.key != followed.messageKey && newest.outgoing
        val newRowAtBottom = newestRowKey != followed.rowKey && listState.firstVisibleItemIndex <= 2
        if (unreadIndex >= 0 && followed.unread != unread) {
            followed.unread = unread
            followed.scroll?.cancel()
            followed.scroll = scope.launch {
                val height = snapshotFlow { listState.layoutInfo.viewportSize.height }.first { it > 0 }
                listState.scrollToItem(unreadIndex, scrollOffset = -height * 3 / 4)
            }
        } else if (sentNewMessage || newRowAtBottom) {
            listState.requestScrollToItem(0)
            // Once more after layout: if the list was measured with the old rows first, it keeps its old place
            // and the new message would sit hidden below the bottom edge.
            followed.scroll?.cancel()
            followed.scroll = scope.launch { listState.scrollToItem(0) }
        }
        followed.messageKey = newest?.key
        followed.rowKey = newestRowKey
    }

    // A tap on the thread closes the keyboard, so the reader can always get it out of the way.
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    fun hideKeyboard() {
        keyboard?.hide()
        focusManager.clearFocus()
    }

    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    RelayIconButton(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", onClick = onBack)
                },
                title = {
                    // Tapping the name opens the security code for this contact.
                    val statusText = if (keyChanged) "Security code changed" else statusLine
                    val statusColor = when {
                        keyChanged || state == ConversationState.Offline -> Warning
                        typing || online -> Primary
                        else -> TextMuted
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.pressable(shape = CircleShape, onClick = onOpenSecurity).padding(end = 20.dp),
                    ) {
                        InitialsAvatar(initials = contactInitials, size = 40.dp, online = online)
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
                            // Status changes (typing, offline, online) cross-fade instead of snapping.
                            AnimatedContent(
                                targetState = statusText,
                                transitionSpec = { fadeIn(tween(Motion.FAST_MS)) togetherWith fadeOut(tween(Motion.FAST_MS)) },
                                label = "status",
                            ) { text ->
                                Text(
                                    text,
                                    color = statusColor,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (onCall != null) {
                        RelayIconButton(Icons.Outlined.Phone, contentDescription = "Call $contactName", onClick = onCall)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
    ) { padding ->
        // Material3's Scaffold padding covers the bars but not the keyboard. consumeWindowInsets tells imePadding
        // the bars are already counted, so it adds only the part of the keyboard that rises above them. The body
        // then ends at the keyboard, and the newest messages and the composer stay on screen while typing.
        Column(modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            AnimatedVisibility(
                visible = state == ConversationState.Offline,
                enter = expandVertically(Motion.ease()) + fadeIn(Motion.ease()),
                exit = shrinkVertically(Motion.ease()) + fadeOut(Motion.ease(Motion.FAST_MS)),
            ) {
                ConnectingBanner()
            }

            // Measured once for the whole list. Measuring in every row makes scrolling stutter.
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // A tap on the thread closes the keyboard. A drag only scrolls, so the reader can scroll
                    // back through the thread while still typing. Events are never consumed here. A press
                    // is a drag once it has moved past the touch slop from where it went down, however slowly.
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var moved = false
                            var released = false
                            while (!released) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change != null && (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                    moved = true
                                }
                                released = event.changes.none { it.pressed }
                            }
                            if (!moved) hideKeyboard()
                        }
                    },
            ) {
                val maxBubble = (maxWidth - 32.dp) * 0.78f
                when (state) {
                    ConversationState.Loading -> {
                        // Blank for the first moment: the thread usually loads before the skeleton would show.
                        var showSkeleton by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) {
                            delay(SKELETON_DELAY_MS)
                            showSkeleton = true
                        }
                        if (showSkeleton) LoadingBubbles()
                    }
                    ConversationState.Empty -> EmptyThread(contactInitials, contactName, encrypted = reactable, onOpenSecurity)
                    ConversationState.Populated, ConversationState.Offline -> {
                        // Rows are not animated (no animateItem). Its fades and slides restart each time the keyboard
                        // resizes the list or a message changes state, which left bubbles out of place or unseen.
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            reverseLayout = true,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            items(rows, key = { it.key }) { row ->
                                when (row) {
                                    ThreadRow.Encrypted -> ThreadNote(encryptedText(contactName), onOpenSecurity)
                                    is ThreadRow.KeyChanged -> ThreadNote(
                                        if (row.self) "Your security code changed, usually because of a new phone. $contactName was told."
                                        else "$contactName's security code changed, usually because of a new phone. Tap to check it.",
                                        onOpenSecurity,
                                    )
                                    is ThreadRow.Day -> DateSeparator(row.label)
                                    is ThreadRow.Unread -> UnreadSeparator(row.count)
                                    is ThreadRow.Call -> CallLine(row.message)
                                    is ThreadRow.Bubble -> {
                                        // Reactions and replies need a delivered message; until then the options button is faded.
                                        val canReply = reactable && row.message.id > 0 && !row.message.failed
                                        BubbleRow(
                                            message = row.message,
                                            first = row.first,
                                            last = row.last,
                                            maxBubble = maxBubble,
                                            reactable = reactable,
                                            canReply = canReply,
                                            quote = row.message.replyToId?.let { id -> textById[id] ?: "Earlier message" },
                                            onRetry = { onRetry(row.message) },
                                            onOpenReactions = { pickerFor = row.message },
                                            onQuickReact = { onReact(row.message, HEART) },
                                            onToggleReaction = { emoji -> onReact(row.message, emoji) },
                                        )
                                    }
                                    ThreadRow.Typing -> TypingBubble()
                                }
                            }
                        }

                        // Appears when the reader has scrolled up. Jumps to the newest message.
                        JumpToLatestButton(
                            visible = scrolledUp && rows.isNotEmpty(),
                            onClick = { scope.launch { listState.animateScrollToItem(0) } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                        )
                    }
                }
            }

            // The last target stays on the bar while it folds away.
            var shownReply by remember { mutableStateOf<MessagePreview?>(null) }
            if (replyingTo != null) shownReply = replyingTo
            AnimatedVisibility(
                visible = replyingTo != null,
                enter = expandVertically(Motion.ease()) + fadeIn(Motion.ease()),
                exit = shrinkVertically(Motion.ease()) + fadeOut(Motion.ease(Motion.FAST_MS)),
            ) {
                shownReply?.let { target ->
                    ReplyBar(
                        title = if (target.outgoing) "Replying to yourself" else "Replying to $contactName",
                        text = target.text,
                        onCancel = { replyingTo = null },
                    )
                }
            }

            Composer(
                onTyping = onTyping,
                onSend = { text ->
                    onSend(text, replyingTo?.id)
                    replyingTo = null
                },
            )
        }
    }

    pickerFor?.let { message ->
        ReactionPicker(
            current = message.myReaction,
            onPick = { emoji ->
                pickerFor = null
                onReact(message, emoji)
            },
            onDismiss = { pickerFor = null },
            onReply = if (reactable && message.id > 0 && !message.failed) {
                {
                    pickerFor = null
                    replyingTo = message
                }
            } else {
                null
            },
        )
    }
}

private const val HEART = "❤️"
private const val SKELETON_DELAY_MS = 200L

/**
 * Turns messages into rows, oldest first: a day label where the day changes, a line above the first [unread] message,
 * and bubbles grouped by sender and day. A note or a call line breaks a group.
 */
private fun buildRows(
    messages: List<MessagePreview>,
    unread: UnreadMark?,
    typing: Boolean,
    encrypted: Boolean,
): List<ThreadRow> {
    val rows = mutableListOf<ThreadRow>()
    if (encrypted) rows += ThreadRow.Encrypted
    messages.forEachIndexed { index, message ->
        val previous = messages.getOrNull(index - 1)
        val next = messages.getOrNull(index + 1)
        val day = dayOf(message.sentAt)
        val previousDay = previous?.let { dayOf(it.sentAt) }
        if (day != null && day != previousDay) rows += ThreadRow.Day(dayLabel(day))
        if (unread != null && message.id == unread.firstId) rows += ThreadRow.Unread(unread.count)
        val groupedWithPrevious = previous != null && previous.outgoing == message.outgoing &&
            !previous.keyChangeNote && !previous.callNote && day == previousDay && message.id != unread?.firstId
        val groupedWithNext = next != null && next.outgoing == message.outgoing &&
            !next.keyChangeNote && !next.callNote && dayOf(next.sentAt) == day && next.id != unread?.firstId
        rows += when {
            message.keyChangeNote -> ThreadRow.KeyChanged(message.key, message.keyChangeSelf)
            message.callNote -> ThreadRow.Call(message)
            else -> ThreadRow.Bubble(message, first = !groupedWithPrevious, last = !groupedWithNext)
        }
    }
    if (typing) rows += ThreadRow.Typing
    return rows
}

private fun dayOf(sentAt: Long): LocalDate? =
    if (sentAt <= 0) null else Instant.ofEpochMilli(sentAt).atZone(ZoneId.systemDefault()).toLocalDate()

private fun dayLabel(day: LocalDate): String {
    val today = LocalDate.now()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> day.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
    }
}

@Composable
private fun JumpToLatestButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = scaleIn(Motion.pop()) + fadeIn(),
        exit = scaleOut() + fadeOut(),
    ) {
        SmallFloatingActionButton(
            onClick = onClick,
            shape = CircleShape,
            containerColor = Background,
            contentColor = Primary,
        ) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Jump to latest")
        }
    }
}

@Composable
private fun ConnectingBanner() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(Warning.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text("Can't reach Relay. Retrying…", color = Warning, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun DateSeparator(label: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Text(
            label,
            color = TextMuted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .background(Surface, CircleShape)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

/** The line above the first message that arrived while the chat was closed. */
@Composable
private fun UnreadSeparator(count: Int) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(Border))
        Text(
            if (count == 1) "1 unread message" else "$count unread messages",
            color = Primary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .padding(horizontal = 8.dp)
                .background(PrimarySoft, CircleShape)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
        Box(Modifier.weight(1f).height(1.dp).background(Border))
    }
}

/** A voice call in the thread. It is not a message: it has no gestures, so it cannot be replied or reacted to. */
@Composable
private fun CallLine(message: MessagePreview) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                // Read out as one item.
                .semantics(mergeDescendants = true) {}
                .background(Surface, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (message.text == MISSED_CALL_TEXT) Icons.AutoMirrored.Outlined.PhoneMissed else Icons.Outlined.Phone,
                // "No answer" and "Declined" do not say on their own that they are about a call.
                contentDescription = if ("call" in message.text) null else "Voice call",
                tint = TextMuted,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(message.text, color = TextMuted, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(8.dp))
            Text(message.time, color = TextMuted, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}

private fun encryptedText(contactName: String) =
    "Messages are end-to-end encrypted. Only you and $contactName can read them. Tap to check the security code."

/** A note about encryption in the thread. A tap opens the security code, which is how the two people can check it. */
@Composable
private fun ThreadNote(text: String, onClick: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .pressable(shape = FieldShape, onClick = onClick)
                .background(PrimarySoft)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = Primary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text,
                color = TextPrimary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

/**
 * Corner shape for a bubble. The tail (small corner at the bottom) appears only on the last bubble of a
 * group; the corners that touch the previous or next bubble of the same sender are tightened.
 */
private fun bubbleShape(outgoing: Boolean, first: Boolean, last: Boolean): RoundedCornerShape {
    val big = 22.dp
    val small = 10.dp
    val tail = 8.dp
    return if (outgoing) {
        RoundedCornerShape(
            topStart = big,
            topEnd = if (first) big else small,
            bottomEnd = if (last) tail else small,
            bottomStart = big,
        )
    } else {
        RoundedCornerShape(
            topStart = if (first) big else small,
            topEnd = big,
            bottomEnd = big,
            bottomStart = if (last) tail else small,
        )
    }
}

/**
 * One bubble with its reactions under it. It hugs its text, up to [maxBubble]. Nothing in the row changes size
 * when a message goes from pending to sent: the options button is laid out in every state, and every status icon
 * is the same size. The buttons sit on the inner side of the bubble and an outgoing bubble is measured last, so it
 * can never cover them. Long press opens the reaction picker. A double tap adds a heart.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleRow(
    message: MessagePreview,
    first: Boolean,
    last: Boolean,
    maxBubble: Dp,
    reactable: Boolean,
    canReply: Boolean,
    quote: String?,
    onRetry: () -> Unit,
    onOpenReactions: () -> Unit,
    onQuickReact: () -> Unit,
    onToggleReaction: (String) -> Unit,
) {
    val outgoing = message.outgoing
    val interaction = remember { MutableInteractionSource() }

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = if (first) 8.dp else 2.dp),
        horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
        ) {
            if (outgoing && message.failed) {
                RelayIconButton(Icons.Filled.Refresh, contentDescription = "Retry sending", onClick = onRetry, size = 40.dp, tint = Error)
            } else if (outgoing && reactable) {
                MessageOptionsButton(enabled = canReply, onClick = onOpenReactions)
            }
            Column(
                modifier = Modifier
                    .widthIn(max = maxBubble)
                    .width(IntrinsicSize.Max)
                    .clip(bubbleShape(outgoing, first, last))
                    .background(if (outgoing) Primary else Surface)
                    .combinedClickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = {},
                        onLongClick = if (canReply) onOpenReactions else null,
                        onDoubleClick = if (canReply) onQuickReact else null,
                    )
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                if (quote != null) {
                    // The message this one answers, quoted above the text.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (outgoing) Background.copy(alpha = 0.18f) else Background)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            quote,
                            color = if (outgoing) Background.copy(alpha = 0.9f) else TextMuted,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    message.text,
                    color = if (outgoing) Background else TextPrimary,
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                )
                Row(modifier = Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        message.time,
                        color = if (outgoing) Background.copy(alpha = 0.8f) else TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    if (outgoing) {
                        Spacer(Modifier.width(4.dp))
                        // The space is always taken. It stays blank until the server has the message, so a tick
                        // only ever means "sent". The clock appears only when there is no connection.
                        when {
                            message.failed -> Icon(
                                Icons.Filled.ErrorIcon,
                                contentDescription = "Failed",
                                tint = Background,
                                modifier = Modifier.size(16.dp),
                            )
                            message.waiting -> Icon(
                                Icons.Outlined.Schedule,
                                contentDescription = "Waiting for connection",
                                tint = Background,
                                modifier = Modifier.size(16.dp),
                            )
                            message.read -> Icon(
                                Icons.Filled.DoneAll,
                                contentDescription = "Read",
                                tint = Success,
                                modifier = Modifier.size(16.dp),
                            )
                            message.id < 0 -> Spacer(Modifier.size(16.dp))
                            else -> SentTick()
                        }
                    }
                }
            }
            if (!outgoing && reactable) MessageOptionsButton(enabled = canReply, onClick = onOpenReactions)
        }
        if (message.reactions.isNotEmpty()) {
            ReactionChips(
                reactions = message.reactions,
                enabled = canReply,
                onToggle = onToggleReaction,
            )
        }
    }
}

/** Opens the message actions sheet (reply and reactions). Faded until the message can be replied to. */
@Composable
private fun MessageOptionsButton(enabled: Boolean, onClick: () -> Unit) {
    RelayIconButton(
        Icons.Filled.MoreVert,
        contentDescription = "Message options",
        onClick = onClick,
        size = 32.dp,
        iconSize = 18.dp,
        enabled = enabled,
        tint = TextMuted.copy(alpha = if (enabled) 0.7f else 0.3f),
    )
}

/** One thin tick: the server has the message. Drawn here because the Material tick is too heavy at this size. */
@Composable
private fun SentTick() {
    Canvas(modifier = Modifier.size(16.dp).semantics { contentDescription = "Sent" }) {
        val corner = Offset(size.width * 0.40f, size.height * 0.72f)
        val stroke = 1.25.dp.toPx()
        val color = Background.copy(alpha = 0.8f)
        drawLine(color, Offset(size.width * 0.18f, size.height * 0.50f), corner, stroke, StrokeCap.Round)
        drawLine(color, corner, Offset(size.width * 0.84f, size.height * 0.28f), stroke, StrokeCap.Round)
    }
}

/** Shown above the composer while replying. The cross clears it, so the next message is a normal one. */
@Composable
private fun ReplyBar(title: String, text: String, onCancel: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .clip(FieldShape)
            .background(Surface)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.Reply,
            contentDescription = null,
            tint = Primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                color = Primary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text,
                color = TextMuted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        RelayIconButton(Icons.Filled.Close, contentDescription = "Cancel reply", onClick = onCancel, size = 40.dp, tint = TextMuted)
    }
}

/** The reaction chips under a bubble. Each new emoji pops in. Tapping one toggles this phone's reaction. */
@Composable
private fun ReactionChips(reactions: List<ReactionChip>, enabled: Boolean, onToggle: (String) -> Unit) {
    Row(
        modifier = Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        reactions.forEach { chip ->
            key(chip.emoji) {
                ReactionChipView(chip = chip, enabled = enabled, onClick = { onToggle(chip.emoji) })
            }
        }
    }
}

@Composable
private fun ReactionChipView(chip: ReactionChip, enabled: Boolean, onClick: () -> Unit) {
    val visibleState = remember { MutableTransitionState(false).apply { targetState = true } }
    val background by animateColorAsState(
        targetValue = if (chip.mine) PrimarySoft else Background,
        animationSpec = tween(Motion.FAST_MS),
        label = "chip-background",
    )
    val border by animateColorAsState(
        targetValue = if (chip.mine) Primary.copy(alpha = 0.4f) else Border,
        animationSpec = tween(Motion.FAST_MS),
        label = "chip-border",
    )
    AnimatedVisibility(
        visibleState = visibleState,
        enter = scaleIn(Motion.pop(), initialScale = 0.4f) + fadeIn(),
    ) {
        Row(
            modifier = Modifier
                .pressable(enabled = enabled, shape = CircleShape, pressedScale = 0.9f, onClick = onClick)
                .background(background)
                .border(1.dp, border, CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(chip.emoji, fontSize = 14.sp, lineHeight = 18.sp)
            if (chip.count > 1) {
                Spacer(Modifier.width(4.dp))
                Text(
                    chip.count.toString(),
                    color = if (chip.mine) Primary else TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/** Three dots that rise in turn, the way messaging apps show someone is typing. */
@Composable
private fun TypingBubble() {
    val transition = rememberInfiniteTransition(label = "typing")
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            modifier = Modifier
                .clip(bubbleShape(outgoing = false, first = true, last = true))
                .background(Surface)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(3) { index ->
                val lift by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 0f,
                    animationSpec = infiniteRepeatable(
                        animation = keyframes {
                            durationMillis = 1200
                            0f at 0
                            -4f at 300 using FastOutSlowInEasing
                            0f at 600
                        },
                        repeatMode = RepeatMode.Restart,
                        initialStartOffset = StartOffset(index * 160),
                    ),
                    label = "dot-$index",
                )
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .graphicsLayer { translationY = lift * density }
                        .background(TextMuted, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun LoadingBubbles() {
    val progress = shimmerProgress()
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.width(200.dp).height(44.dp).shimmer(progress, RoundedCornerShape(22.dp)))
        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 120.dp)
                .height(56.dp)
                .shimmer(progress, RoundedCornerShape(22.dp)),
        )
        Box(Modifier.width(150.dp).height(40.dp).shimmer(progress, RoundedCornerShape(22.dp)))
    }
}

@Composable
private fun EmptyThread(initials: String, name: String, encrypted: Boolean, onOpenSecurity: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(modifier = Modifier.popIn()) { InitialsAvatar(initials = initials, size = 56.dp) }
        Spacer(Modifier.height(16.dp))
        Text("Say hello", color = TextPrimary, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            "Start a conversation with $name. Messages are fast and reliable.",
            color = TextMuted,
            fontSize = 16.sp,
            lineHeight = 24.sp,
            textAlign = TextAlign.Center,
        )
        if (encrypted) {
            Spacer(Modifier.height(8.dp))
            ThreadNote(encryptedText(name), onOpenSecurity)
        }
    }
}

/**
 * Longest message the composer accepts, in UTF-8 bytes. The server accepts one ciphertext of up to 4096
 * characters (backend/chat/serializers.py). Encryption adds base64 (4/3) and the envelope, so 2048 bytes of text
 * stays under that with room for the extra keys in a session's first message.
 */
private const val MAX_MESSAGE_BYTES = 2048

/** One full-width pill. The send button sits inside it and appears only when there is something to send. */
@Composable
private fun Composer(onTyping: () -> Unit, onSend: (String) -> Unit) {
    // The draft lives here, so a keystroke redraws only the composer and not the whole thread.
    var value by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    fun submit() {
        val text = value.trim()
        if (text.isEmpty()) return
        onSend(text)
        value = ""
        // Sending keeps the keyboard open and the cursor in the field, ready for the next message.
        focus.requestFocus()
    }
    val bytesUsed = value.toByteArray(Charsets.UTF_8).size
    val canSend = value.isNotBlank()
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = if (focused) Primary.copy(alpha = 0.5f) else Border,
        animationSpec = tween(Motion.FAST_MS),
        label = "composer-border",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Surface)
                .border(1.dp, borderColor, RoundedCornerShape(24.dp)),
            verticalAlignment = Alignment.Bottom,
        ) {
            BasicTextField(
                value = value,
                onValueChange = {
                    // At the limit the field refuses further input, but the send button stays.
                    if (it.toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES) {
                        value = it
                        if (it.isNotBlank()) onTyping()
                    }
                },
                maxLines = 5,
                textStyle = TextStyle(color = TextPrimary, fontSize = 16.sp, lineHeight = 24.sp),
                cursorBrush = SolidColor(Primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused },
                decorationBox = { field ->
                    Box(modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp)) {
                        if (value.isEmpty()) Text("Message", color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp)
                        field()
                    }
                },
            )
            // The button's space is kept while it is hidden, so the text never re-wraps when it appears.
            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                // Named in full: inside a Row the plain name picks the RowScope version, which also changes width.
                androidx.compose.animation.AnimatedVisibility(
                    visible = canSend,
                    enter = scaleIn(Motion.pop(), initialScale = 0.6f) + fadeIn(tween(Motion.FAST_MS)),
                    exit = scaleOut(tween(Motion.FAST_MS), targetScale = 0.6f) + fadeOut(tween(Motion.FAST_MS)),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .pressable(enabled = canSend, shape = CircleShape, pressedScale = 0.86f, onClick = { submit() })
                            .background(Primary),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send",
                            tint = Background,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        // Always visible, small and quiet.
        Text(
            text = "$bytesUsed/$MAX_MESSAGE_BYTES",
            color = TextMuted,
            fontSize = 10.sp,
            modifier = Modifier
                .align(Alignment.End)
                .padding(top = 2.dp),
        )
    }
}
