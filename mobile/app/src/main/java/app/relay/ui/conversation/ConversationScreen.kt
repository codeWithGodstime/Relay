package app.relay.ui.conversation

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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Error as ErrorIcon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import kotlinx.coroutines.launch

enum class ConversationState { Loading, Empty, Populated, Offline }

/** A message newer than this, or one still sending, animates in. Older history appears without motion. */
private const val FRESH_MS = 10_000L

/** One row of the thread: a day label, a message bubble, or the typing indicator. */
private sealed interface ThreadRow {
    val key: String

    class Day(val label: String) : ThreadRow {
        override val key = "day-$label"
    }

    class Bubble(val message: MessagePreview, val first: Boolean, val last: Boolean) : ThreadRow {
        override val key = "msg-${message.id}"
    }

    data object Typing : ThreadRow {
        override val key = "typing"
    }
}

/**
 * One conversation. Loading, empty, populated and offline states; failed sends; typing; reactions.
 * A long press (or a double tap for the heart) opens the reactions. Tapping a reaction chip toggles it.
 * [reactable] is false in group chats, where messages are not end-to-end encrypted yet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(
    contactName: String,
    contactInitials: String,
    statusLine: String,
    state: ConversationState,
    messages: List<MessagePreview>,
    typing: Boolean,
    keyChanged: Boolean,
    reactable: Boolean,
    onBack: () -> Unit,
    onOpenSecurity: () -> Unit,
    onTyping: () -> Unit,
    onSend: (String, Long?) -> Unit,
    onRetry: (MessagePreview) -> Unit,
    onReact: (MessagePreview, String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var pickerFor by remember { mutableStateOf<MessagePreview?>(null) }
    // The message the reader chose to reply to, or null. Its id goes with the next send.
    var replyingTo by remember { mutableStateOf<MessagePreview?>(null) }
    val textById = remember(messages) { messages.associate { it.id to it.text } }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val rows = remember(messages, typing) { buildRows(messages, typing) }
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
    var placedInitially by remember { mutableStateOf(false) }

    // First load jumps to the newest message. After that, follow the thread only when the reader is
    // already near the bottom or has just sent something; otherwise leave their place alone.
    val lastMessage = messages.lastOrNull()
    LaunchedEffect(rows.size, lastMessage?.id) {
        if (rows.isEmpty()) return@LaunchedEffect
        if (!placedInitially) {
            listState.scrollToItem(rows.lastIndex)
            placedInitially = true
        } else if (lastMessage?.outgoing == true || listState.rowsFromBottom() <= NEAR_BOTTOM_ROWS) {
            listState.animateScrollToItem(rows.lastIndex)
        }
    }

    // Taps on the thread, or a drag of it, close the keyboard, so the reader can always get it out of the way.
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
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    // Tapping the name opens the security code for this contact.
                    val statusText = if (keyChanged) "Security code changed" else statusLine
                    val statusColor = if (keyChanged || state == ConversationState.Offline) Warning else Primary
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.pressable(onClick = onOpenSecurity),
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
                            // Status changes (typing, offline, online) cross-fade instead of snapping.
                            AnimatedContent(
                                targetState = statusText,
                                transitionSpec = { fadeIn(tween(Motion.FAST_MS)) togetherWith fadeOut(tween(Motion.FAST_MS)) },
                                label = "status",
                            ) { text ->
                                Text(text, color = statusColor, fontSize = 12.sp, lineHeight = 16.sp)
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
    ) { padding ->
        // The body sits between the top bar and the keyboard (Scaffold's padding includes the keyboard
        // inset), so while typing the newest messages and the composer stay on screen.
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            AnimatedVisibility(
                visible = state == ConversationState.Offline,
                enter = expandVertically(tween(Motion.BASE_MS)) + fadeIn(tween(Motion.BASE_MS)),
                exit = shrinkVertically(tween(Motion.BASE_MS)) + fadeOut(tween(Motion.FAST_MS)),
            ) {
                ConnectingBanner()
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // A tap on the thread closes the keyboard. A drag only scrolls, so the reader can scroll
                    // back through the thread while still typing.
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var moved = false
                            var released = false
                            while (!released) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.changes.any { it.positionChange().getDistance() > viewConfiguration.touchSlop }) {
                                    moved = true
                                }
                                released = event.changes.none { it.pressed }
                            }
                            if (!moved) hideKeyboard()
                        }
                    },
            ) {
                when (state) {
                    ConversationState.Loading -> LoadingBubbles()
                    ConversationState.Empty -> EmptyThread(contactInitials, contactName)
                    ConversationState.Populated, ConversationState.Offline -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            items(rows, key = { it.key }) { row ->
                                when (row) {
                                    is ThreadRow.Day -> DateSeparator(row.label, Modifier.animateItem())
                                    is ThreadRow.Bubble -> BubbleRow(
                                        message = row.message,
                                        first = row.first,
                                        last = row.last,
                                        reactable = reactable && row.message.id > 0 && !row.message.failed,
                                        canReply = reactable && row.message.id > 0 && !row.message.failed,
                                        quote = row.message.replyToId?.let { id -> textById[id] ?: "Earlier message" },
                                        onReply = { replyingTo = row.message },
                                        modifier = Modifier.animateItem(),
                                        onRetry = { onRetry(row.message) },
                                        onOpenReactions = { pickerFor = row.message },
                                        onQuickReact = { onReact(row.message, HEART) },
                                        onToggleReaction = { emoji -> onReact(row.message, emoji) },
                                    )
                                    ThreadRow.Typing -> TypingBubble(Modifier.animateItem())
                                }
                            }
                        }

                        // Appears when the reader has scrolled up. Jumps to the newest message.
                        JumpToLatestButton(
                            visible = !atBottom && rows.isNotEmpty(),
                            onClick = { scope.launch { listState.animateScrollToItem(rows.lastIndex) } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                        )
                    }
                }
            }

            replyingTo?.let { target ->
                ReplyBar(text = target.text, onCancel = { replyingTo = null })
            }

            Composer(
                value = draft,
                onValueChange = {
                    draft = it
                    if (it.isNotBlank()) onTyping()
                },
                onSend = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        onSend(text, replyingTo?.id)
                        draft = ""
                        replyingTo = null
                    }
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
private const val NEAR_BOTTOM_ROWS = 2

/** How many rows sit below the visible part of the list. 0 means the newest row is on screen. */
private fun LazyListState.rowsFromBottom(): Int {
    val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return 0
    return layoutInfo.totalItemsCount - 1 - lastVisible
}

/** Turns messages into rows: a day label where the day changes, and bubbles grouped by sender and day. */
private fun buildRows(messages: List<MessagePreview>, typing: Boolean): List<ThreadRow> {
    val rows = mutableListOf<ThreadRow>()
    messages.forEachIndexed { index, message ->
        val previous = messages.getOrNull(index - 1)
        val next = messages.getOrNull(index + 1)
        val day = dayOf(message.sentAt)
        val previousDay = previous?.let { dayOf(it.sentAt) }
        if (day != null && day != previousDay) rows += ThreadRow.Day(dayLabel(day))
        val groupedWithPrevious = previous != null && previous.outgoing == message.outgoing && day == previousDay
        val groupedWithNext = next != null && next.outgoing == message.outgoing && dayOf(next.sentAt) == day
        rows += ThreadRow.Bubble(message, first = !groupedWithPrevious, last = !groupedWithNext)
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
        SmallFloatingActionButton(onClick = onClick, containerColor = Background, contentColor = Primary) {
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
            .background(Warning.copy(alpha = 0.15f))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text("Can't reach Relay. Retrying…", color = Warning, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun DateSeparator(label: String, modifier: Modifier) {
    Box(modifier = modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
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

/**
 * Corner shape for a bubble. The tail (small corner at the bottom) appears only on the last bubble of a
 * group; the corners that touch the previous or next bubble of the same sender are tightened.
 */
private fun bubbleShape(outgoing: Boolean, first: Boolean, last: Boolean): RoundedCornerShape {
    val big = 18.dp
    val small = 6.dp
    val tail = 4.dp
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
 * One bubble with its reactions under it. Messages that arrived just now animate in; older ones do not.
 * Long press opens the reaction picker. A double tap adds a heart.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleRow(
    message: MessagePreview,
    first: Boolean,
    last: Boolean,
    reactable: Boolean,
    canReply: Boolean,
    quote: String?,
    modifier: Modifier,
    onReply: () -> Unit,
    onRetry: () -> Unit,
    onOpenReactions: () -> Unit,
    onQuickReact: () -> Unit,
    onToggleReaction: (String) -> Unit,
) {
    // Your own sends animate once, while pending. Their saved copy swaps in without animating again.
    val fresh = message.id < 0 || (!message.outgoing && message.sentAt > 0 && System.currentTimeMillis() - message.sentAt < FRESH_MS)
    val visibleState = remember(message.id) { MutableTransitionState(!fresh).apply { targetState = true } }
    val outgoing = message.outgoing
    val interaction = remember { MutableInteractionSource() }
    var menuOpen by remember(message.id) { mutableStateOf(false) }

    AnimatedVisibility(
        visibleState = visibleState,
        modifier = modifier,
        enter = fadeIn(tween(Motion.BASE_MS)) +
            slideInVertically(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it / 3 } +
            scaleIn(Motion.pop(), initialScale = 0.92f),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(top = if (first) 8.dp else 2.dp)) {
            val maxBubble = maxWidth * 0.78f
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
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
                            .widthIn(max = maxBubble)
                            .clip(bubbleShape(outgoing, first, last))
                            .background(if (outgoing) Primary else Surface)
                            .combinedClickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = {},
                                onLongClick = if (reactable) onOpenReactions else null,
                                onDoubleClick = if (reactable) onQuickReact else null,
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.End,
                    ) {
                        if (quote != null) {
                            // The message this one answers, quoted above the text.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (outgoing) Background.copy(alpha = 0.18f) else Background)
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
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
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                message.time,
                                color = if (outgoing) Background.copy(alpha = 0.8f) else TextMuted,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                            if (outgoing) {
                                Spacer(Modifier.width(4.dp))
                                when {
                                    message.failed -> Icon(
                                        Icons.Filled.ErrorIcon,
                                        contentDescription = "Failed",
                                        tint = Error,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    message.read -> Icon(
                                        Icons.Filled.DoneAll,
                                        contentDescription = "Read",
                                        tint = Success,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    else -> Icon(
                                        Icons.Filled.DoneAll,
                                        contentDescription = "Sent",
                                        tint = Background,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (canReply) {
                        // The options button sits at the end of the bubble. Reply is the only option for now.
                        Box {
                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                                Icon(
                                    Icons.Filled.MoreVert,
                                    contentDescription = "Message options",
                                    tint = TextPrimary,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text("Reply") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null) },
                                    onClick = {
                                        menuOpen = false
                                        onReply()
                                    },
                                )
                            }
                        }
                    }
                }
                if (message.reactions.isNotEmpty()) {
                    ReactionChips(
                        reactions = message.reactions,
                        enabled = reactable,
                        onToggle = onToggleReaction,
                    )
                }
            }
        }
    }
}

/** Shown above the composer while replying. The cross clears it, so the next message is a normal one. */
@Composable
private fun ReplyBar(text: String, onCancel: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Surface)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Replying", color = Primary, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text,
                color = TextMuted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) {
            Icon(Icons.Filled.Close, contentDescription = "Cancel reply", tint = TextMuted)
        }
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
        targetValue = if (chip.mine) Primary else Border,
        animationSpec = tween(Motion.FAST_MS),
        label = "chip-border",
    )
    AnimatedVisibility(
        visibleState = visibleState,
        enter = scaleIn(Motion.pop(), initialScale = 0.4f) + fadeIn(),
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(background)
                .border(1.dp, border, CircleShape)
                .pressable(enabled = enabled, onClick = onClick)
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
private fun TypingBubble(modifier: Modifier) {
    val transition = rememberInfiniteTransition(label = "typing")
    Row(modifier = modifier.fillMaxWidth().padding(top = 8.dp)) {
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
        Box(Modifier.width(200.dp).height(44.dp).shimmer(progress, RoundedCornerShape(18.dp)))
        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 120.dp)
                .height(56.dp)
                .shimmer(progress, RoundedCornerShape(18.dp)),
        )
        Box(Modifier.width(150.dp).height(40.dp).shimmer(progress, RoundedCornerShape(18.dp)))
    }
}

@Composable
private fun EmptyThread(initials: String, name: String) {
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
    }
}

@Composable
private fun Composer(value: String, onValueChange: (String) -> Unit, onSend: () -> Unit) {
    val canSend = value.isNotBlank()
    // The send button lights up as soon as there is something to send.
    val sendColor by animateColorAsState(
        targetValue = if (canSend) Primary else Surface,
        animationSpec = tween(Motion.FAST_MS),
        label = "send-color",
    )
    val iconColor by animateColorAsState(
        targetValue = if (canSend) Background else TextMuted,
        animationSpec = tween(Motion.FAST_MS),
        label = "send-icon",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            maxLines = 4,
            placeholder = { Text("Message", color = TextMuted) },
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Primary,
                unfocusedBorderColor = Border,
                focusedContainerColor = Background,
                unfocusedContainerColor = Background,
                cursorColor = Primary,
            ),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(sendColor)
                .pressable(enabled = canSend, onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Send,
                contentDescription = "Send",
                tint = iconColor,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}
