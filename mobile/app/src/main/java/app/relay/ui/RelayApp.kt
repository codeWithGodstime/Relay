package app.relay.ui

import android.widget.Toast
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

    when (step) {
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
                    result.onSuccess { step = Step.Main }
                        .onFailure { error = it.userMessage() }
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
            onLogout = {
                repo.signOut()
                phone = ""
                step = Step.Welcome
            },
        )
    }
}

/** Bottom tabs plus the conversation view. Everything is loaded from the backend. */
@Composable
private fun MainShell(repo: RelayRepository, onLogout: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var tab by remember { mutableStateOf(MainTab.Chats) }
    var openChat by remember { mutableStateOf<ChatPreview?>(null) }
    var contactQuery by remember { mutableStateOf("") }

    var conversations by remember { mutableStateOf<List<ApiConversation>>(emptyList()) }
    var chats by remember { mutableStateOf<List<ChatPreview>>(emptyList()) }
    var chatsState by remember { mutableStateOf(ChatsState.Loading) }
    var reloadKey by remember { mutableIntStateOf(0) }

    var contacts by remember { mutableStateOf<List<ContactPreview>>(emptyList()) }
    var contactsState by remember { mutableStateOf(ContactsState.Loading) }
    var contactsError by remember { mutableStateOf("") }
    var contactsKey by remember { mutableIntStateOf(0) }
    var addingContact by remember { mutableStateOf(false) }
    var addSaving by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<String?>(null) }

    // Real-time: the socket is open while signed in. A new message or conversation reloads the chat list.
    DisposableEffect(Unit) {
        repo.realtime.connect()
        onDispose { repo.realtime.disconnect() }
    }
    LaunchedEffect(Unit) {
        repo.realtime.events.collect { event ->
            if (event is RealtimeEvent.Message || event is RealtimeEvent.Conversation) reloadKey++
        }
    }

    // Keeps this phone's encryption keys on the server: uploads the identity once, and tops up
    // one-time pre-keys whenever the server reports they are running low.
    LaunchedEffect(Unit) {
        while (isActive) {
            background { repo.maintainKeys() }
            delay(KEY_CHECK_INTERVAL_MS)
        }
    }

    // Loads conversations and previews for the chats tab.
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

    // Loads the saved contact list from the server. Runs at sign-in, on retry, and when the tab opens.
    LaunchedEffect(contactsKey) {
        contactsState = ContactsState.Loading
        background { repo.loadContacts() }
            .onSuccess {
                contacts = it
                contactsState = if (it.isEmpty()) ContactsState.Empty else ContactsState.Populated
            }
            .onFailure {
                contactsError = it.userMessage()
                contactsState = ContactsState.Failed
            }
    }

    fun selectTab(next: MainTab) {
        // Refresh the list each time the Contacts tab opens from another tab.
        if (next == MainTab.Contacts && tab != MainTab.Contacts) contactsKey++
        tab = next
    }

    val chat = openChat
    if (chat != null) {
        ConversationHost(
            repo = repo,
            chat = chat,
            onBack = {
                openChat = null
                reloadKey++
            },
        )
        return
    }

    if (addingContact) {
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
        return
    }

    val bottomBar: @Composable () -> Unit = { RelayBottomBar(selected = tab, onSelect = { selectTab(it) }) }

    fun openByNumber(e164: String) {
        scope.launch {
            background { repo.openDirect(e164, conversations) }
                .onSuccess { openChat = it }
                .onFailure { Toast.makeText(context, it.userMessage(), Toast.LENGTH_SHORT).show() }
        }
    }

    when (tab) {
        MainTab.Chats -> ChatsScreen(
            state = chatsState,
            chats = chats,
            onOpenChat = { openChat = it },
            onNewChat = { selectTab(MainTab.Contacts) },
            onSearch = { /* Search is not built yet. */ },
            onFindContacts = { selectTab(MainTab.Contacts) },
            bottomBar = bottomBar,
        )
        MainTab.Contacts -> ContactsScreen(
            state = contactsState,
            contacts = contacts,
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
            onAllowAccess = { /* Device contact access is not built yet. */ },
            bottomBar = bottomBar,
        )
        MainTab.Settings -> SettingsScreen(
            name = repo.myName,
            initials = initialsOf(repo.myName),
            phone = formatNgPhone(repo.myPhone),
            onOpenRow = { /* Settings sub-screens are not built yet. */ },
            onLogout = onLogout,
            bottomBar = bottomBar,
        )
    }
}

/**
 * One open conversation: loads messages, polls for new ones while open, and sends.
 * A failed send stays in the list with `failed = true` so the user can retry.
 */
@Composable
private fun ConversationHost(repo: RelayRepository, chat: ChatPreview, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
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

    suspend fun refresh() {
        background { repo.loadMessages(chat.conversationId) }
            .onSuccess { server ->
                // Keep unsent or failed local messages at the end.
                val local = items.filter { it.id < 0 }
                items = server + local
                state = if (items.isEmpty()) ConversationState.Empty else ConversationState.Populated
            }
            .onFailure {
                state = ConversationState.Offline
            }
        reloadSecurity()
    }

    fun attempt(localId: Long, text: String) {
        scope.launch {
            background { repo.send(chat.conversationId, chat.phone, text) }
                .onSuccess {
                    items = items.filterNot { m -> m.id == localId }
                    refresh()
                }
                .onFailure {
                    items = items.map { m -> if (m.id == localId) m.copy(failed = true) else m }
                }
        }
    }

    LaunchedEffect(chat.conversationId) {
        while (isActive) {
            refresh()
            delay(POLL_INTERVAL_MS)
        }
    }

    // Live events for this chat: new messages reload it, and typing events update the indicator.
    LaunchedEffect(chat.conversationId) {
        repo.realtime.events.collect { event ->
            when (event) {
                is RealtimeEvent.Message -> if (event.conversationId == chat.conversationId) refresh()
                is RealtimeEvent.Typing -> if (event.conversationId == chat.conversationId) {
                    if (event.active) typingUntil[event.name] = System.currentTimeMillis() + TYPING_TTL_MS
                    else typingUntil.remove(event.name)
                }
                is RealtimeEvent.Conversation -> Unit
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
        onSend = { text ->
            val localId = nextLocalId--
            items = items + MessagePreview(id = localId, text = text, outgoing = true, time = "Sending")
            if (state == ConversationState.Empty) state = ConversationState.Populated
            lastTypingSentAt = 0L
            if (!repo.realtime.sendTyping(chat.conversationId, false)) {
                scope.launch { background { repo.stopTyping(chat.conversationId) } }
            }
            attempt(localId, text)
        },
        onRetry = { message ->
            items = items.map { m -> if (m.id == message.id) m.copy(failed = false) else m }
            attempt(message.id, message.text)
        },
    )
}

// Fallback only. Real-time events refresh the chat at once; this catches anything missed while offline.
private const val POLL_INTERVAL_MS = 10_000L
private const val KEY_CHECK_INTERVAL_MS = 60_000L
private const val TYPING_TTL_MS = 6_000L
private const val TYPING_SEND_INTERVAL_MS = 3_000L
