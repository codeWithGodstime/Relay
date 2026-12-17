package app.relay.ui

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.relay.ui.common.Motion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.relay.crypto.E2eeException
import app.relay.data.SecurityInfo
import app.relay.data.api.RealtimeEvent
import app.relay.ui.security.SecurityScreen
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import app.relay.data.ChatPreview
import app.relay.data.ContactException
import app.relay.data.ContactPreview
import app.relay.data.MessagePreview
import app.relay.data.RelayRepository
import app.relay.data.generatePassword
import app.relay.data.LOCAL_NETWORK_PERMISSION
import app.relay.data.hasContactsPermission
import app.relay.data.needsLocalNetworkPermission
import app.relay.data.readDeviceContacts
import app.relay.data.api.ApiConversation
import app.relay.data.api.ApiException
import app.relay.data.formatNgPhone
import app.relay.data.initialsOf
import app.relay.data.normalizeNgPhone
import app.relay.ui.chats.ChatsScreen
import app.relay.ui.chats.ChatsState
import app.relay.ui.common.MainTab
import app.relay.ui.common.RelayBottomBar
import app.relay.ui.contacts.AddContactScreen
import app.relay.ui.contacts.ContactsScreen
import app.relay.ui.contacts.ContactsState
import app.relay.ui.conversation.ConversationScreen
import app.relay.ui.conversation.ConversationState
import app.relay.ui.onboarding.PasswordLoginScreen
import app.relay.ui.onboarding.PhoneScreen
import app.relay.ui.onboarding.ProfileSetupScreen
import app.relay.ui.onboarding.SplashScreen
import app.relay.ui.onboarding.VerifyCodeScreen
import app.relay.ui.onboarding.WelcomeScreen
import app.relay.ui.settings.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Onboarding: Splash, Welcome, Phone, then either Verify and Profile (new accounts) or
 * Login (existing accounts). Then the main shell.
 */
private enum class Step { Splash, Welcome, Phone, Verify, Profile, Login, Main }

/** Runs a blocking backend call off the main thread and returns its outcome. */
private suspend fun <T> background(block: () -> T): Result<T> =
    withContext(Dispatchers.IO) { runCatching { block() } }

private fun Throwable.userMessage(): String = when {
    this is ContactException -> message ?: "Something went wrong. Try again."
    this is E2eeException -> message ?: "Couldn't encrypt this message."
    this is ApiException && code == 401 -> "Incorrect phone or password."
    this is ApiException -> message ?: "Something went wrong. Try again."
    else -> "Something went wrong. Try again."
}

@Composable
fun RelayApp() {
    val context = LocalContext.current
    val repo = remember { RelayRepository(context) }
    val scope = rememberCoroutineScope()

    var step by remember { mutableStateOf(Step.Splash) }
    var isNewAccount by remember { mutableStateOf(true) }
    var phone by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Set by the server when the code is checked, and used by register.
    var verificationToken by remember { mutableStateOf("") }
    var codeWrong by remember { mutableStateOf(false) }
    // True only after a new account is created, so the main shell asks for contacts access once.
    var freshAccount by remember { mutableStateOf(false) }

    // Steps slide forward and back, so onboarding feels like one flow rather than a set of pages.
    AnimatedContent(
        targetState = step,
        transitionSpec = {
            val forward = targetState.ordinal > initialState.ordinal
            val direction = if (forward) 1 else -1
            (
                slideInHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it / 6 * direction } +
                    fadeIn(tween(Motion.BASE_MS))
                ) togetherWith (
                slideOutHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { -it / 6 * direction } +
                    fadeOut(tween(Motion.FAST_MS))
                )
        },
        label = "onboarding",
    ) { current ->
    when (current) {
        Step.Splash -> SplashScreen(onDone = {
            step = if (repo.isSignedIn) Step.Main else Step.Welcome
        })
        Step.Welcome -> WelcomeScreen(
            onCreateAccount = {
                isNewAccount = true
                step = Step.Phone
            },
            onLogin = {
                isNewAccount = false
                step = Step.Phone
            },
        )
        Step.Phone -> PhoneScreen(
            onBack = { step = Step.Welcome },
            sending = busy,
            onContinue = { e164 ->
                phone = e164
                error = null
                if (isNewAccount) {
                    // Text the code first. The server refuses numbers that already have an account.
                    busy = true
                    scope.launch {
                        val result = background { repo.requestCode(e164) }
                        busy = false
                        result.onSuccess {
                            codeWrong = false
                            step = Step.Verify
                        }.onFailure {
                            Toast.makeText(context, it.userMessage(), Toast.LENGTH_LONG).show()
                        }
                    }
                } else {
                    step = Step.Login
                }
            },
        )
        Step.Verify -> VerifyCodeScreen(
            phoneE164 = phone,
            onBack = { step = Step.Phone },
            verifying = busy,
            wrong = codeWrong,
            onVerified = { code ->
                busy = true
                codeWrong = false
                scope.launch {
                    val result = background { repo.verifyCode(phone, code) }
                    busy = false
                    result.onSuccess { token ->
                        verificationToken = token
                        step = Step.Profile
                    }.onFailure {
                        if (it is ApiException && it.code == 400) {
                            codeWrong = true
                        } else {
                            Toast.makeText(context, it.userMessage(), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onResend = {
                codeWrong = false
                scope.launch {
                    background { repo.requestCode(phone) }
                        .onFailure { Toast.makeText(context, it.userMessage(), Toast.LENGTH_SHORT).show() }
                }
            },
        )
        Step.Profile -> ProfileSetupScreen(
            onBack = { step = Step.Verify },
            saving = busy,
            error = error,
            onContinue = { name ->
                busy = true
                error = null
                scope.launch {
                    // The password is generated here and never shown to the user.
                    val password = generatePassword()
                    val result = background { repo.register(phone, name, password, verificationToken) }
                    busy = false
                    result.onSuccess {
                        freshAccount = true
                        step = Step.Main
                    }.onFailure { error = it.userMessage() }
                }
            },
        )
        Step.Login -> PasswordLoginScreen(
            phoneE164 = phone,
            onBack = { step = Step.Phone },
            signingIn = busy,
            error = error,
            onSignIn = { password ->
                busy = true
                error = null
                scope.launch {
                    val result = background { repo.signIn(phone, password) }
                    busy = false
                    result.onSuccess { step = Step.Main }
                        .onFailure { error = it.userMessage() }
                }
            },
        )
        Step.Main -> MainShell(
            repo = repo,
            freshAccount = freshAccount,
            onLogout = {
                repo.signOut()
                phone = ""
                step = Step.Welcome
            },
        )
    }
    }
}

/** Bottom tabs plus the conversation view. Everything is loaded from the backend. */
@Composable
private fun MainShell(repo: RelayRepository, freshAccount: Boolean, onLogout: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var tab by remember { mutableStateOf(MainTab.Chats) }
    var deleting by remember { mutableStateOf(false) }
    var openChat by remember { mutableStateOf<ChatPreview?>(null) }
    // The last chat that was opened. It stays set while the conversation slides away, so it does not vanish mid-exit.
    var displayedChat by remember { mutableStateOf<ChatPreview?>(null) }
    var contactQuery by remember { mutableStateOf("") }

    var conversations by remember { mutableStateOf<List<ApiConversation>>(emptyList()) }
    var chats by remember { mutableStateOf<List<ChatPreview>>(emptyList()) }
    var chatsState by remember { mutableStateOf(ChatsState.Loading) }
    var reloadKey by remember { mutableIntStateOf(0) }

    // Saved contacts from the server, plus the device sync results (on Relay and invite).
    var contacts by remember { mutableStateOf<List<ContactPreview>>(emptyList()) }
    var syncedOnRelay by remember { mutableStateOf<List<ContactPreview>>(emptyList()) }
    var syncedInvite by remember { mutableStateOf<List<ContactPreview>>(emptyList()) }
    var contactsState by remember { mutableStateOf(ContactsState.Loading) }
    var contactsError by remember { mutableStateOf("") }
    var contactsKey by remember { mutableIntStateOf(0) }
    var addingContact by remember { mutableStateOf(false) }
    var addSaving by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<String?>(null) }

    // Any answer to the permission prompt bumps the key: a grant syncs, a denial shows the no-permission state.
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        contactsKey++
    }

    // A new account is asked for contacts access straight away.
    LaunchedEffect(Unit) {
        if (freshAccount && !hasContactsPermission(context)) {
            permissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    // Without local network access the app cannot reach the backend, so the chats stay offline. Ask once
    // the shell opens; a grant reloads the chats at once (the chats also retry on their own).
    val localNetworkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        reloadKey++
    }
    LaunchedEffect(Unit) {
        if (needsLocalNetworkPermission(context)) localNetworkLauncher.launch(LOCAL_NETWORK_PERMISSION)
    }

    // Real-time: the socket is open while signed in and drives every update here. Nothing polls.
    DisposableEffect(Unit) {
        repo.realtime.connect()
        onDispose { repo.realtime.disconnect() }
    }
    LaunchedEffect(Unit) {
        repo.realtime.events.collect { event ->
            when (event) {
                is RealtimeEvent.Message -> {
                    val chat = chats.firstOrNull { it.conversationId == event.conversationId }
                    if (chat == null) {
                        reloadKey++ // a thread this list does not have yet: load the list once
                    } else {
                        // Our own sends already show their text (see onSent). Others are decrypted here, once.
                        val text = if (event.senderId == repo.myUserId) null
                        else background { repo.receive(event, chat.phone) }.getOrNull()?.text
                        val updated = chat.copy(preview = text ?: chat.preview, time = repo.previewTime(event.createdAt))
                        chats = listOf(updated) + chats.filterNot { it.conversationId == chat.conversationId }
                    }
                }
                is RealtimeEvent.Conversation -> reloadKey++
                // The socket is back after a drop: the chats list may have failed to load, so try once more.
                is RealtimeEvent.Connected -> if (chatsState == ChatsState.Offline) reloadKey++
                is RealtimeEvent.KeysLow -> background { repo.maintainKeys() }
                else -> Unit
            }
        }
    }

    // Keeps this phone's encryption keys on the server. Checked when the app opens, and again whenever the
    // server reports that the one-time pre-keys are running low (see the collector above).
    LaunchedEffect(Unit) {
        background { repo.registerDevice() } // records this phone model on the account; a failure is retried next launch
        background { repo.maintainKeys() }
    }

    // Loads conversations and previews for the chats tab. A failure shows the offline banner and retries;
    // it never signs the user out, so the account on this device stays signed in.
    LaunchedEffect(reloadKey) {
        background { repo.loadConversations() }
            .onSuccess { loaded ->
                conversations = loaded
                val previews = background { repo.loadChats(loaded) }
                previews.onSuccess { chats = it; chatsState = if (it.isEmpty()) ChatsState.Empty else ChatsState.Populated }
                    .onFailure { chatsState = ChatsState.Offline }
            }
            .onFailure { chatsState = ChatsState.Offline }
    }

    // Syncs the device address book with Relay and loads the saved contacts. Runs when the Contacts
    // tab opens, on retry, and after the permission answer. Key 0 is the first composition, which
    // skips it so that sign-in does not read the address book.
    LaunchedEffect(contactsKey) {
        if (contactsKey == 0) return@LaunchedEffect
        if (!hasContactsPermission(context)) {
            contactsState = ContactsState.NoPermission
            return@LaunchedEffect
        }
        contactsState = ContactsState.Loading
        background {
            val sync = repo.syncDeviceContacts(readDeviceContacts(context))
            sync to repo.loadContacts()
        }.onSuccess { (sync, saved) ->
            syncedOnRelay = sync.onRelay
            syncedInvite = sync.invite
            contacts = saved
            contactsState = if (mergeOnRelay(sync.onRelay, saved).isEmpty()) ContactsState.Empty else ContactsState.Populated
        }.onFailure {
            contactsError = it.userMessage()
            contactsState = ContactsState.Failed
        }
    }

    fun selectTab(next: MainTab) {
        // Refresh the list each time the Contacts tab opens from another tab.
        if (next == MainTab.Contacts && tab != MainTab.Contacts) contactsKey++
        tab = next
    }

    val bottomBar: @Composable () -> Unit = { RelayBottomBar(selected = tab, onSelect = { selectTab(it) }) }

    fun openConversation(chat: ChatPreview) {
        displayedChat = chat
        openChat = chat
    }

    fun openByNumber(e164: String) {
        scope.launch {
            background { repo.openDirect(e164, conversations) }
                .onSuccess { openConversation(it) }
                .onFailure { Toast.makeText(context, it.userMessage(), Toast.LENGTH_SHORT).show() }
        }
    }

    // The overlays (a conversation, and adding a contact) slide in over the tabs. The tabs cross-fade.
    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = tab,
            transitionSpec = { fadeIn(tween(Motion.FAST_MS)) togetherWith fadeOut(tween(Motion.FAST_MS)) },
            label = "tabs",
        ) { current ->
            when (current) {
                MainTab.Chats -> ChatsScreen(
                    state = chatsState,
                    chats = chats,
                    onOpenChat = { openConversation(it) },
                    onNewChat = { selectTab(MainTab.Contacts) },
                    onSearch = { /* Search is not built yet. */ },
                    onFindContacts = { selectTab(MainTab.Contacts) },
                    bottomBar = bottomBar,
                )
                MainTab.Contacts -> ContactsScreen(
                    state = contactsState,
                    onRelay = mergeOnRelay(syncedOnRelay, contacts),
                    invite = syncedInvite,
                    query = contactQuery,
                    errorMessage = contactsError,
                    onQueryChange = { contactQuery = it },
                    onOpenContact = { contact: ContactPreview ->
                        openByNumber(normalizeNgPhone(contact.phone) ?: contact.phone)
                    },
                    onMessageNumber = { e164 -> openByNumber(e164) },
                    onAddContact = {
                        addError = null
                        addingContact = true
                    },
                    onRetry = { contactsKey++ },
                    onInviteBySms = { /* SMS invites are not built yet. */ },
                    onAllowAccess = { permissionLauncher.launch(Manifest.permission.READ_CONTACTS) },
                    bottomBar = bottomBar,
                )
                MainTab.Settings -> SettingsScreen(
                    name = repo.myName,
                    initials = initialsOf(repo.myName),
                    phone = formatNgPhone(repo.myPhone),
                    onOpenRow = { /* Settings sub-screens are not built yet. */ },
                    onLogout = onLogout,
                    deleting = deleting,
                    onDeleteAccount = {
                        deleting = true
                        scope.launch {
                            background { repo.deleteAccount() }
                                .onSuccess { onLogout() }
                                .onFailure {
                                    deleting = false
                                    Toast.makeText(context, it.userMessage(), Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    bottomBar = bottomBar,
                )
            }
        }

        AnimatedVisibility(
            visible = openChat != null,
            enter = slideInHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(Motion.FAST_MS)),
            exit = slideOutHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(Motion.BASE_MS)),
        ) {
            displayedChat?.let { chat ->
                ConversationHost(
                    repo = repo,
                    chat = chat,
                    onBack = { openChat = null },
                    onSent = { text ->
                        // Show our own latest text in the chats list at once. Nothing is fetched.
                        val now = repo.previewTime(java.time.Instant.now().toString())
                        chats = chats.map { if (it.conversationId == chat.conversationId) it.copy(preview = text, time = now) else it }
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = addingContact,
            enter = slideInHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(Motion.FAST_MS)),
            exit = slideOutHorizontally(tween(Motion.BASE_MS, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(Motion.BASE_MS)),
        ) {
            AddContactScreen(
                saving = addSaving,
                error = addError,
                onBack = {
                    addingContact = false
                    addError = null
                },
                onSubmit = { e164 ->
                    addSaving = true
                    addError = null
                    scope.launch {
                        background { repo.addContact(e164) }
                            .onSuccess { saved ->
                                addSaving = false
                                addingContact = false
                                // Show the new contact straight away, without waiting for a reload.
                                contacts = contacts.filterNot { it.phone == saved.phone } + saved
                                contactsState = ContactsState.Populated
                            }
                            .onFailure {
                                addSaving = false
                                addError = it.userMessage()
                            }
                    }
                },
            )
        }
    }
}

/**
 * One open conversation: loads messages, polls for new ones while open, and sends.
 * A failed send stays in the list with `failed = true` so the user can retry.
 */
@Composable
private fun ConversationHost(repo: RelayRepository, chat: ChatPreview, onBack: () -> Unit, onSent: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var state by remember { mutableStateOf(ConversationState.Loading) }
    var items by remember { mutableStateOf<List<MessagePreview>>(emptyList()) }
    // Local ids are negative so they never clash with server ids.
    var nextLocalId by remember { mutableLongStateOf(-1L) }

    // Who is typing, from real-time events. A name is dropped TYPING_TTL_MS after its last "typing" event.
    val typingUntil = remember { mutableStateMapOf<String, Long>() }
    val typingNames = typingUntil.keys.toList()
    // When we last told the server this user is typing. The server forgets after a few seconds.
    var lastTypingSentAt by remember { mutableLongStateOf(0L) }

    var security by remember { mutableStateOf<SecurityInfo?>(null) }
    var showSecurity by remember { mutableStateOf(false) }
    // Safety number and key state for this contact. Groups have none.
    suspend fun reloadSecurity() {
        if (chat.phone.isEmpty()) return
        security = background { repo.securityInfo(chat.phone) }.getOrNull()
    }

    // The whole thread is loaded once, when the chat opens. After that the socket delivers every change.
    suspend fun refresh() {
        background { repo.loadMessages(chat.conversationId, chat.phone) }
            .onSuccess { server ->
                // Keep unsent or failed local messages at the end.
                val local = items.filter { it.id < 0 }
                items = server + local
                state = if (items.isEmpty()) ConversationState.Empty else ConversationState.Populated
            }
            .onFailure { state = ConversationState.Offline }
        reloadSecurity()
    }

    /**
     * A message from the other person arrived over the socket. Decrypts just that one and appends it. Only if
     * it cannot be read here does the screen fetch the whole thread.
     */
    suspend fun receive(event: RealtimeEvent.Message) {
        val message = background { repo.receive(event, chat.phone) }.getOrNull()
        if (message == null) {
            refresh()
            return
        }
        if (items.none { it.id == message.id }) items = items + message
        state = ConversationState.Populated
    }

    // Sets this phone's reaction on a message. Tapping the emoji already set removes it. The change shows at
    // once; the server's answer (or a refresh after a failure) confirms it.
    fun react(message: MessagePreview, emoji: String) {
        if (chat.phone.isEmpty() || message.id <= 0) return
        val removing = message.myReaction == emoji
        items = items.map { if (it.id == message.id) it.withMyReaction(if (removing) null else emoji) else it }
        scope.launch {
            val result = background {
                if (removing) repo.unreact(chat.conversationId, message.id)
                else repo.react(chat.conversationId, chat.phone, message.id, emoji)
            }
            // Success needs nothing more: the change is already on screen, and the socket confirms it to the others.
            result.onFailure {
                Toast.makeText(context, it.userMessage(), Toast.LENGTH_SHORT).show()
                refresh() // undo the optimistic change from the server's copy
            }
        }
    }

    fun attempt(localId: Long, text: String, replyTo: Long?) {
        scope.launch {
            background { repo.send(chat.conversationId, chat.phone, text, replyTo) }
                .onSuccess { saved ->
                    // Swap the pending bubble for the saved one in place. No re-fetch, so no duplicate and no second animation.
                    items = items.map { m -> if (m.id == localId) saved else m }
                    onSent(saved.text)
                }
                .onFailure {
                    items = items.map { m -> if (m.id == localId) m.copy(failed = true) else m }
                }
        }
    }

    LaunchedEffect(chat.conversationId) { refresh() }

    // Live events for this chat: new messages are added, reactions and typing update in place.
    LaunchedEffect(chat.conversationId) {
        repo.realtime.events.collect { event ->
            when (event) {
                is RealtimeEvent.Message -> if (event.conversationId == chat.conversationId) {
                    // This phone's own sends are already on screen from the server's answer, so skip the echo.
                    if (event.senderId != repo.myUserId) receive(event)
                }
                is RealtimeEvent.Reaction -> if (event.conversationId == chat.conversationId && event.userId != repo.myUserId) {
                    // This phone's own reactions are already on screen. Only the other person's change is applied.
                    val emoji = if (event.removed) null
                    else background { repo.receiveReaction(event, chat.phone) }.getOrNull()
                    if (event.removed || emoji != null) {
                        items = items.map { if (it.id == event.messageId) it.withReactionFrom(event.userId, emoji) else it }
                    }
                }
                is RealtimeEvent.Typing -> if (event.conversationId == chat.conversationId) {
                    if (event.active) typingUntil[event.name] = System.currentTimeMillis() + TYPING_TTL_MS
                    else typingUntil.remove(event.name)
                }
                is RealtimeEvent.Conversation, is RealtimeEvent.Connected, is RealtimeEvent.KeysLow -> Unit
            }
        }
    }

    // Drops typing names whose time is up, in case the "stopped" event was lost.
    LaunchedEffect(chat.conversationId) {
        while (isActive) {
            val now = System.currentTimeMillis()
            typingUntil.keys.filter { (typingUntil[it] ?: 0L) < now }.forEach { typingUntil.remove(it) }
            delay(500)
        }
    }

    if (showSecurity && chat.phone.isNotEmpty()) {
        SecurityScreen(
            contactName = chat.name,
            info = security,
            onBack = { showSecurity = false },
            onVerifiedChange = { verified ->
                scope.launch {
                    background { repo.setVerified(chat.phone, verified) }
                    reloadSecurity()
                }
            },
            onAcceptChange = {
                scope.launch {
                    background { repo.acceptKeyChange(chat.phone) }
                    reloadSecurity()
                    refresh() // messages held back for the new code can be read now
                }
            },
        )
        return
    }

    ConversationScreen(
        contactName = chat.name,
        contactInitials = chat.initials,
        statusLine = when {
            typingNames.isNotEmpty() -> "typing…"
            chat.phone.isNotEmpty() -> formatNgPhone(chat.phone)
            else -> "Group"
        },
        state = state,
        messages = items,
        typing = typingNames.isNotEmpty(),
        keyChanged = security?.keyChanged == true,
        // Reactions need a one-to-one chat: the emoji is encrypted for the other person.
        reactable = chat.phone.isNotEmpty(),
        onReact = { message, emoji -> react(message, emoji) },
        onBack = onBack,
        onOpenSecurity = { if (chat.phone.isNotEmpty()) showSecurity = true },
        onTyping = {
            val now = System.currentTimeMillis()
            if (now - lastTypingSentAt >= TYPING_SEND_INTERVAL_MS) {
                lastTypingSentAt = now
                // Over the socket when it is open. Otherwise fall back to the REST call.
                if (!repo.realtime.sendTyping(chat.conversationId, true)) {
                    scope.launch { background { repo.startTyping(chat.conversationId) } }
                }
            }
        },
        onSend = { text, replyTo ->
            val localId = nextLocalId--
            items = items + MessagePreview(
                id = localId,
                text = text,
                outgoing = true,
                time = "Sending",
                sentAt = System.currentTimeMillis(),
                replyToId = replyTo,
            )
            if (state == ConversationState.Empty) state = ConversationState.Populated
            lastTypingSentAt = 0L
            if (!repo.realtime.sendTyping(chat.conversationId, false)) {
                scope.launch { background { repo.stopTyping(chat.conversationId) } }
            }
            attempt(localId, text, replyTo)
        },
        onRetry = { message ->
            items = items.map { m -> if (m.id == message.id) m.copy(failed = false) else m }
            attempt(message.id, message.text, message.replyToId)
        },
    )
}

private const val TYPING_TTL_MS = 6_000L
private const val TYPING_SEND_INTERVAL_MS = 3_000L

/** Contacts on Relay: the synced matches plus saved contacts not already in them, by name. */
private fun mergeOnRelay(synced: List<ContactPreview>, saved: List<ContactPreview>): List<ContactPreview> {
    fun digits(phone: String) = phone.filter { it.isDigit() }
    val extra = saved.filter { s -> synced.none { digits(it.phone) == digits(s.phone) } }
    return (synced + extra).sortedBy { it.name.lowercase() }
}
