package app.relay.ui

import app.relay.ui.theme.Background
import app.relay.ui.common.recede
import app.relay.data.UnreadMark
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.relay.ui.common.Motion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import app.relay.RelayApplication
import app.relay.call.CallPhase
import app.relay.ui.call.CallActivity
import app.relay.crypto.E2eeException
import app.relay.data.SecurityInfo
import app.relay.data.api.RealtimeEvent
import app.relay.data.api.OWNER_APP
import app.relay.ui.security.SecurityScreen
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import androidx.compose.runtime.mutableStateMapOf
import app.relay.data.ChatPreview
import app.relay.data.ContactList
import app.relay.data.ContactException
import app.relay.data.ContactPreview
import app.relay.data.MessagePreview
import app.relay.data.Presence
import app.relay.data.RelayRepository
import app.relay.data.generatePassword
import app.relay.data.LOCAL_NETWORK_PERMISSION
import app.relay.data.hasContactsPermission
import app.relay.data.needsLocalNetworkPermission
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
import app.relay.ui.onboarding.PhoneScreen
import app.relay.ui.onboarding.ProfileSetupScreen
import app.relay.ui.onboarding.SplashScreen
import app.relay.ui.onboarding.VerifyCodeScreen
import app.relay.ui.settings.SettingsScreen
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Onboarding: Splash, then Phone (the start screen). A new number goes on to Verify and Profile.
 * A number already set up on this phone goes straight to Main. Then the main shell.
 */
private enum class Step { Splash, Phone, Verify, Profile, Main }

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
    val repo = (context.applicationContext as RelayApplication).repository
    val scope = rememberCoroutineScope()

    // A signed-in user goes straight to the chats, which show from the phone at once.
    var step by remember { mutableStateOf(if (repo.isSignedIn) Step.Main else Step.Splash) }
    var phone by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Set by the server when the code is checked, and used by register.
    var verificationToken by remember { mutableStateOf("") }
    var codeWrong by remember { mutableStateOf(false) }
    // True only after a new account is created, so the main shell asks for contacts access once.
    var freshAccount by remember { mutableStateOf(false) }

    // The encryption keys are made while the user types their number, so sign-up does not wait for them.
    LaunchedEffect(step) {
        if (step == Step.Phone) background { repo.prepareKeys() }
    }

    // The phone's Back button does the same as "Back" on each step. Without this it would close the app.
    BackHandler(enabled = step == Step.Verify || step == Step.Profile) {
        step = when (step) {
            Step.Profile -> Step.Verify
            else -> Step.Phone
        }
    }

    // Steps slide forward and back, so onboarding feels like one flow rather than a set of pages.
    AnimatedContent(
        targetState = step,
        transitionSpec = {
            val forward = targetState.ordinal > initialState.ordinal
            val direction = if (forward) 1 else -1
            (
                slideInHorizontally(Motion.ease(Motion.SLOW_MS)) { it / 5 * direction } +
                    fadeIn(Motion.ease(Motion.SLOW_MS))
                ) togetherWith (
                slideOutHorizontally(Motion.ease(Motion.SLOW_MS)) { -it / 5 * direction } +
                    fadeOut(Motion.ease())
                )
        },
        label = "onboarding",
    ) { current ->
    when (current) {
        Step.Splash -> SplashScreen(onDone = {
            step = if (repo.isSignedIn) Step.Main else Step.Phone
        })
        Step.Phone -> PhoneScreen(
            sending = busy,
            onContinue = { e164 ->
                phone = e164
                error = null
                if (repo.isSignedInAs(e164)) {
                    step = Step.Main
                } else {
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
        Step.Main -> MainShell(
            repo = repo,
            freshAccount = freshAccount,
            onAccountDeleted = {
                phone = ""
                step = Step.Phone
            },
        )
    }
    }
}

/** Bottom tabs plus the conversation view. Everything is loaded from the backend. */
@Composable
private fun MainShell(repo: RelayRepository, freshAccount: Boolean, onAccountDeleted: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val callManager = (context.applicationContext as RelayApplication).callManager

    var tab by remember { mutableStateOf(MainTab.Chats) }
    var deleting by remember { mutableStateOf(false) }
    var openChat by remember { mutableStateOf<ChatPreview?>(null) }
    // The last chat that was opened. It stays set while the conversation slides away, so it does not vanish mid-exit.
    var displayedChat by remember { mutableStateOf<ChatPreview?>(null) }
    val presence by repo.presence.collectAsState()
    var contactQuery by remember { mutableStateOf("") }

    var conversations by remember { mutableStateOf<List<ApiConversation>>(emptyList()) }
    var chats by remember { mutableStateOf<List<ChatPreview>>(emptyList()) }
    var chatsState by remember { mutableStateOf(ChatsState.Loading) }
    var reloadKey by remember { mutableIntStateOf(0) }

    // The address book and who in it is on Relay, both read from this phone. Null until first read.
    var contactList by remember { mutableStateOf<ContactList?>(null) }
    var contactsState by remember { mutableStateOf(ContactsState.Loading) }
    // True once the server has answered a contact sync since the shell opened.
    var contactsSynced by remember { mutableStateOf(false) }
    var contactsKey by remember { mutableIntStateOf(0) }
    var addingContact by remember { mutableStateOf(false) }
    var addSaving by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<String?>(null) }

    // True while a permission prompt of this shell is up, so that the notification question waits its turn.
    var askingContacts by remember { mutableStateOf(false) }
    var askingLocalNetwork by remember { mutableStateOf(false) }

    // Any answer to the permission prompt bumps the key: a grant syncs, a denial shows the no-permission state.
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingContacts = false
        contactsKey++
    }

    // A new account is asked for contacts access straight away.
    LaunchedEffect(Unit) {
        if (freshAccount && !hasContactsPermission(context)) {
            askingContacts = true
            permissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    // Without local network access the app cannot reach the backend, so the chats stay offline. Ask once
    // the shell opens; a grant reloads the chats at once (the chats also retry on their own).
    val localNetworkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingLocalNetwork = false
        reloadKey++
    }
    LaunchedEffect(Unit) {
        if (needsLocalNetworkPermission(context)) {
            askingLocalNetwork = true
            localNetworkLauncher.launch(LOCAL_NETWORK_PERMISSION)
        }
    }

    // Notifications are asked for once, ever, after the other prompts and with the reason first. Android 12 and older
    // allow them without asking. This has to stay below the effects above, which say that they are asking.
    val uiPrefs = remember { context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE) }
    var explainNotifications by remember { mutableStateOf(false) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val screenLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(askingContacts, askingLocalNetwork) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || askingContacts || askingLocalNetwork) {
            return@LaunchedEffect
        }
        // Not resumed while a permission dialog is still over the screen.
        screenLifecycle.withResumed {
            explainNotifications = !uiPrefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false) &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        }
    }
    if (explainNotifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        fun answered() {
            explainNotifications = false
            uiPrefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
        }
        AlertDialog(
            onDismissRequest = ::answered,
            text = { Text("So you know when someone calls or you miss a call.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        answered()
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                ) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = ::answered) { Text("Not now") } },
        )
    }

    // Real-time: the socket is open while signed in and drives every update here. Nothing polls.
    // Each window holds it under its own name. An old window can be destroyed after its replacement has connected,
    // and must give up only its own hold.
    val socketOwner = remember { "$OWNER_APP-${UUID.randomUUID()}" }
    DisposableEffect(Unit) {
        repo.realtime.connect(socketOwner)
        onDispose { repo.realtime.disconnect(socketOwner) }
    }

    // Chat previews come from the phone's store, newest chat first.
    suspend fun refreshPreviews() {
        runCatching { repo.loadChats(conversations) }.onSuccess { if (it.isNotEmpty()) chats = it }
    }

    // A sleeping phone or a network change can kill the socket without telling the app. Check it as soon as the
    // app is back in front, and as soon as any network appears, instead of waiting for a timer.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                repo.realtime.setForeground(true)
                repo.realtime.reconnectNow()
                // The user may have saved or renamed a contact while the app was in the background.
                scope.launch { if (background { repo.refreshSavedNames() }.getOrDefault(false)) refreshPreviews() }
            }
            if (event == Lifecycle.Event.ON_STOP) repo.realtime.setForeground(false)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(Unit) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = repo.realtime.reconnectNow()
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
        onDispose { runCatching { connectivity.unregisterNetworkCallback(callback) } }
    }

    // Moves a chat to the top with its newest stored message and its unread count. A chat that is not in the list yet
    // loads the list once.
    suspend fun bringUp(id: Long) {
        val chat = chats.firstOrNull { it.conversationId == id }
        if (chat == null) {
            reloadKey++
            return
        }
        val latest = runCatching { repo.latestPreview(id) }.getOrNull() ?: return
        val unread = runCatching { repo.unreadCount(id) }.getOrDefault(chat.unread)
        chats = listOf(chat.copy(preview = latest.text, time = latest.time, unread = unread)) +
            chats.filterNot { it.conversationId == id }
    }

    LaunchedEffect(Unit) { repo.threadChanges.collect { id -> bringUp(id) } }
    LaunchedEffect(Unit) {
        repo.realtime.events.collect { event ->
            when (event) {
                // The socket has already stored the message (see RelayRepository.storeDelivery).
                is RealtimeEvent.Message -> bringUp(event.conversationId)
                is RealtimeEvent.Conversation -> reloadKey++
                // The socket is back after a drop: the chats list may have failed to load, so try once more.
                is RealtimeEvent.Connected -> {
                    repo.kickOutbox() // messages that were waiting for the connection go out now
                    // Contact discovery waits for the connection too, then runs in the background.
                    if (!contactsSynced && hasContactsPermission(context)) contactsKey++
                    if (chatsState == ChatsState.Offline) reloadKey++ else refreshPreviews()
                }
                is RealtimeEvent.KeysLow -> background { repo.maintainKeys() }
                else -> Unit
            }
        }
    }

    // Messages left in the outbox (typed offline, or when the app was closed) go out as the shell opens.
    LaunchedEffect(Unit) { repo.kickOutbox() }

    // Keeps this phone's encryption keys on the server. They go first, because nobody can message this account
    // until they are there: retried with a growing wait until it works. Then the phone model is recorded (a failure
    // there is retried next launch). Pre-keys are topped up again when the server reports they are running low.
    // Last, an empty push token says that this app can take calls; without it callers are told it is too old. It is
    // retried on its own, so a failure does not upload the keys again.
    LaunchedEffect(Unit) {
        var wait = KEY_RETRY_FIRST_MS
        while (background { repo.maintainKeys() }.isFailure) {
            delay(wait)
            wait = minOf(wait * 2, KEY_RETRY_MAX_MS)
        }
        background { repo.registerDevice() }
        wait = KEY_RETRY_FIRST_MS
        while (background { repo.uploadPushToken("") }.isFailure) {
            delay(wait)
            wait = minOf(wait * 2, KEY_RETRY_MAX_MS)
        }
    }

    // Loads conversations and previews for the chats tab. A failure shows the offline banner and retries;
    // it never signs the user out, so the account on this device stays signed in.
    LaunchedEffect(reloadKey) {
        if (conversations.isEmpty()) {
            // Show the chats this phone already knows at once. The server's list replaces them when it arrives.
            val saved = background { repo.savedConversations() }.getOrNull().orEmpty()
            if (saved.isNotEmpty()) {
                conversations = saved
                runCatching { repo.loadChats(saved) }.onSuccess {
                    chats = it
                    chatsState = ChatsState.Populated
                }
            }
        }
        background { repo.loadConversations() }
            .onSuccess { loaded ->
                conversations = loaded
                val previews = runCatching { repo.loadChats(loaded) }
                previews.onSuccess { chats = it; chatsState = if (it.isEmpty()) ChatsState.Empty else ChatsState.Populated }
                    .onFailure { chatsState = ChatsState.Offline }
            }
            .onFailure { chatsState = ChatsState.Offline }
    }

    // Shows the contacts from this phone at once, then asks the server in the background who is on Relay. A failed
    // sync changes nothing on screen; it runs again on the next connect. Runs when the Contacts tab opens, on the
    // first connect, and after the permission answer. Key 0 is the first composition.
    LaunchedEffect(contactsKey) {
        if (contactsKey == 0) return@LaunchedEffect
        if (!hasContactsPermission(context)) {
            contactsState = ContactsState.NoPermission
            return@LaunchedEffect
        }
        suspend fun showContacts() {
            background { repo.loadContacts() }.onSuccess {
                contactList = it
                contactsState = if (it.discovered && it.onRelay.isEmpty()) ContactsState.Empty else ContactsState.Populated
            }
        }
        showContacts()
        refreshPreviews() // the chats show the saved names too, once contacts access is given
        contactsSynced = background { repo.syncContacts() }.isSuccess
        if (contactsSynced) showContacts()
    }

    fun selectTab(next: MainTab) {
        // Refresh the list each time the Contacts tab opens from another tab.
        if (next == MainTab.Contacts && tab != MainTab.Contacts) contactsKey++
        tab = next
    }

    val focusManager = LocalFocusManager.current
    fun openConversation(chat: ChatPreview) {
        focusManager.clearFocus() // otherwise the keyboard keeps typing into the search field behind the chat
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

    // The phone's Back button closes the screen on top, then returns to Chats, and only then leaves the app.
    // The last enabled handler wins.
    BackHandler(enabled = tab != MainTab.Chats) { tab = MainTab.Chats }
    BackHandler(enabled = addingContact) {
        addingContact = false
        addError = null
    }
    BackHandler(enabled = openChat != null) { openChat = null }

    // The overlays (a conversation, and adding a contact) glide in over the tabs, which drift back behind them. The tabs
    // cross-fade with a small slide towards the one chosen. The bar stays put, so its marker moves smoothly.
    Box(modifier = Modifier.fillMaxSize().background(Background)) {
        Column(modifier = Modifier.fillMaxSize().recede(covered = openChat != null || addingContact)) {
        AnimatedContent(
            targetState = tab,
            // The bar below already covers the system navigation area, so the screens leave no room for it.
            modifier = Modifier.weight(1f).consumeWindowInsets(WindowInsets.navigationBars),
            transitionSpec = {
                val direction = if (targetState.ordinal > initialState.ordinal) 1 else -1
                (slideInHorizontally(Motion.ease()) { it / 12 * direction } + fadeIn(Motion.ease())) togetherWith
                    (slideOutHorizontally(Motion.ease()) { -it / 12 * direction } + fadeOut(Motion.ease(Motion.FAST_MS)))
            },
            label = "tabs",
        ) { current ->
            when (current) {
                MainTab.Chats -> ChatsScreen(
                    state = chatsState,
                    chats = chats,
                    online = presence.filterValues { it.online }.keys,
                    onOpenChat = { openConversation(it) },
                    onNewChat = { selectTab(MainTab.Contacts) },
                    onSearch = { /* Search is not built yet. */ },
                    onFindContacts = { selectTab(MainTab.Contacts) },
                )
                MainTab.Contacts -> ContactsScreen(
                    state = contactsState,
                    onRelay = contactList?.onRelay.orEmpty(),
                    invite = contactList?.invite.orEmpty(),
                    discovered = contactList?.discovered == true,
                    query = contactQuery,
                    onQueryChange = { contactQuery = it },
                    onOpenContact = { contact: ContactPreview ->
                        openByNumber(normalizeNgPhone(contact.phone) ?: contact.phone)
                    },
                    onMessageNumber = { e164 -> openByNumber(e164) },
                    onAddContact = {
                        addError = null
                        addingContact = true
                    },
                    onInviteBySms = { /* SMS invites are not built yet. */ },
                    onAllowAccess = { permissionLauncher.launch(Manifest.permission.READ_CONTACTS) },
                )
                MainTab.Settings -> SettingsScreen(
                    name = repo.myName,
                    initials = initialsOf(repo.myName),
                    phone = formatNgPhone(repo.myPhone),
                    onOpenRow = { /* Settings sub-screens are not built yet. */ },
                    deleting = deleting,
                    onDeleteAccount = {
                        deleting = true
                        callManager.hangUp() // a call would go on without its account
                        scope.launch {
                            background { repo.deleteAccount() }
                                .onSuccess { onAccountDeleted() }
                                .onFailure {
                                    deleting = false
                                    Toast.makeText(context, it.userMessage(), Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                )
            }
        }

        RelayBottomBar(selected = tab, unread = chats.sumOf { it.unread }, onSelect = { selectTab(it) })
        }

        AnimatedVisibility(
            visible = openChat != null,
            enter = Motion.pushIn(),
            exit = Motion.pushOut(),
        ) {
            displayedChat?.let { opened ->
                // The name follows the address book, also when it changes while the chat is open.
                val latest = chats.firstOrNull { it.conversationId == opened.conversationId }
                val chat = latest?.let { opened.copy(name = it.name, initials = it.initials, unsaved = it.unsaved) } ?: opened
                // A new key per chat: a different chat opened quickly never shows the previous thread.
                key(chat.conversationId) {
                ConversationHost(
                    repo = repo,
                    chat = chat,
                    presence = presence[chat.phone],
                    onBack = { openChat = null },
                    onRead = {
                        chats = chats.map { if (it.conversationId == chat.conversationId) it.copy(unread = 0) else it }
                    },
                    onSent = { text ->
                        // Show our own latest text in the chats list at once. Nothing is fetched.
                        val now = repo.previewTime(System.currentTimeMillis())
                        // That chat moves to the top, as it does when a message arrives. A brand-new chat is added by
                        // the threadChanges collector above once the message is stored.
                        val sent = chats.firstOrNull { it.conversationId == chat.conversationId }
                        if (sent != null) {
                            chats = listOf(sent.copy(preview = text, time = now)) +
                                chats.filterNot { it.conversationId == chat.conversationId }
                        }
                    },
                )
                }
            }
        }

        AnimatedVisibility(
            visible = addingContact,
            enter = Motion.pushIn(),
            exit = Motion.pushOut(),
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
                                val list = contactList ?: ContactList(emptyList(), emptyList(), discovered = false)
                                contactList = list.copy(
                                    onRelay = (list.onRelay.filterNot { it.phone == saved.phone } + saved)
                                        .sortedBy { it.name.lowercase() },
                                    invite = list.invite.filterNot { it.phone == saved.phone },
                                )
                                contactsState = ContactsState.Populated
                                // Sync, so the copy kept on this phone has the new contact as well.
                                contactsSynced = false
                                scope.launch {
                                    contactsSynced = background { repo.syncContacts() }.isSuccess
                                }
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
 * One open conversation: reads the thread from the phone's store and re-reads it on every change. A sent message
 * shows at once and is delivered by the repository's outbox. A failed send stays in the list so the user can retry.
 */
@Composable
private fun ConversationHost(
    repo: RelayRepository,
    chat: ChatPreview,
    /** Null when unknown: a group, a chat with no messages yet, or this phone is offline. */
    presence: Presence?,
    onBack: () -> Unit,
    /** Everything in this chat has now been seen. */
    onRead: () -> Unit,
    onSent: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val callManager = (context.applicationContext as RelayApplication).callManager
    var state by remember { mutableStateOf(ConversationState.Loading) }
    var items by remember { mutableStateOf<List<MessagePreview>>(emptyList()) }
    // The messages missed before the chat came on screen, marked in the thread until the user replies.
    var unread by remember { mutableStateOf<UnreadMark?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focusManager = LocalFocusManager.current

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

    // The thread is read from this phone's store. The socket stores every change first, then the screen re-reads.
    // One read at a time: a slow older read must not land after a newer one and hide a message.
    val refreshLock = remember { Mutex() }
    suspend fun refresh() {
        // Messages that arrive while the app is in the background stay unread until the user is back.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            runCatching { repo.markRead(chat.conversationId) }.onSuccess { mark ->
                if (state == ConversationState.Loading && mark != null) unread = mark
                onRead()
            }
        }
        refreshLock.withLock {
            runCatching { repo.loadMessages(chat.conversationId) }
                .onSuccess { loaded ->
                    // A message just typed is on screen before it is stored. Keep it until the stored row shows up.
                    val storedKeys = loaded.map { it.key }.toSet()
                    val justTyped = items.filter { it.id < 0 && it.key !in storedKeys }
                    items = loaded + justTyped
                    state = if (items.isEmpty()) ConversationState.Empty else ConversationState.Populated
                }
                .onFailure { state = ConversationState.Offline }
        }
        reloadSecurity()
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

    // Runs as the chat opens, and again each time the app comes back to the front with it open.
    LaunchedEffect(chat.conversationId) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runCatching { repo.markRead(chat.conversationId) }.getOrNull()?.let { unread = it }
            onRead()
            refresh()
        }
    }

    // Builds the Signal session while the chat opens, so the first message does not wait for the key bundle.
    LaunchedEffect(chat.conversationId) {
        if (chat.phone.isNotEmpty()) background { repo.prepareSession(chat.phone) }
    }

    // The outbox changed a message of this chat (stored, sent, waiting, failed): read the thread again.
    LaunchedEffect(chat.conversationId) {
        repo.threadChanges.collect { id -> if (id == chat.conversationId) refresh() }
    }

    // Live events for this chat. The socket has stored each one before it gets here, so the screen just re-reads.
    LaunchedEffect(chat.conversationId) {
        repo.realtime.events.collect { event ->
            when (event) {
                is RealtimeEvent.Message -> if (event.conversationId == chat.conversationId) refresh()
                is RealtimeEvent.Reaction -> if (event.conversationId == chat.conversationId) refresh()
                is RealtimeEvent.Typing -> if (event.conversationId == chat.conversationId) {
                    if (event.active) typingUntil[event.name] = System.currentTimeMillis() + TYPING_TTL_MS
                    else typingUntil.remove(event.name)
                }
                is RealtimeEvent.Conversation, is RealtimeEvent.Connected, is RealtimeEvent.KeysLow,
                is RealtimeEvent.Resend, is RealtimeEvent.IdentityChanged, is RealtimeEvent.Presence,
                is RealtimeEvent.Disconnected -> Unit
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

    /** A call that has ended stays for a moment, and does not count. */
    fun inCall(): Boolean = callManager.call.value.let { it != null && it.phase != CallPhase.Ended }

    fun openCall() = context.startActivity(Intent(context, CallActivity::class.java))

    // The microphone must be allowed before this is run.
    fun dial() {
        callManager.dial(chat.conversationId, chat.phone, chat.name)
        scope.launch {
            // The call screen closes itself when there is no call, so it opens once the call is there.
            val started = withTimeoutOrNull(CALL_START_LIMIT_MS) {
                callManager.call.first { it != null && it.phase != CallPhase.Ended }
            }
            if (started != null) openCall()
        }
    }

    var microphoneRefused by remember { mutableStateOf(false) }
    // After a second refusal Android answers "no" without a dialog, so the same words and link cover that too.
    val microphoneLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) dial() else microphoneRefused = true
    }
    if (microphoneRefused) {
        AlertDialog(
            onDismissRequest = { microphoneRefused = false },
            text = { Text("Relay needs the microphone to make a call. You can allow it in the app's settings.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        microphoneRefused = false
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                        )
                    },
                ) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { microphoneRefused = false }) { Text("Not now") } },
        )
    }

    fun call() {
        // Back to the call that is going on, with whoever it is.
        if (inCall()) return openCall()
        focusManager.clearFocus() // closes the keyboard, which would stay up over the call screen
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            dial()
        } else {
            microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val number = if (chat.phone.isEmpty()) "Group" else formatNgPhone(chat.phone)
    val seen = when {
        presence == null -> null
        presence.online -> "Online"
        else -> presence.lastSeenMs?.let { repo.lastSeenLabel(it) }
    }
    Box(modifier = Modifier.fillMaxSize().background(Background)) {
    Box(modifier = Modifier.recede(covered = showSecurity)) {
    ConversationScreen(
        contactName = chat.name,
        contactInitials = chat.initials,
        statusLine = when {
            typingNames.isNotEmpty() -> "typing…"
            seen == null -> number
            // Anyone can pick any name, so the number of someone who is not saved stays in view.
            chat.unsaved -> "$number · $seen"
            else -> seen
        },
        online = presence?.online == true,
        state = state,
        messages = items,
        unread = unread,
        typing = typingNames.isNotEmpty(),
        keyChanged = security?.keyChanged == true,
        // Reactions need a one-to-one chat: the emoji is encrypted for the other person.
        reactable = chat.phone.isNotEmpty(),
        onReact = { message, emoji -> react(message, emoji) },
        onBack = onBack,
        onCall = if (chat.phone.isEmpty()) null else ::call,
        onOpenSecurity = {
            if (chat.phone.isNotEmpty()) {
                focusManager.clearFocus() // closes the keyboard, which would cover the security code
                showSecurity = true
            }
        },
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
            // The finished bubble shows now. The repository stores it and delivers it in the background.
            val localId = repo.newLocalId()
            val now = System.currentTimeMillis()
            items = items + MessagePreview(
                id = localId,
                text = text,
                outgoing = true,
                time = repo.previewTime(now),
                sentAt = now,
                replyToId = replyTo,
                localId = localId,
            )
            if (state == ConversationState.Empty) state = ConversationState.Populated
            unread = null
            onSent(text)
            lastTypingSentAt = 0L
            if (!repo.realtime.sendTyping(chat.conversationId, false)) {
                scope.launch { background { repo.stopTyping(chat.conversationId) } }
            }
            repo.queueMessage(localId, chat.conversationId, chat.phone, text, replyTo)
        },
        onRetry = { message ->
            items = items.map { m -> if (m.key == message.key) m.copy(failed = false, waiting = false) else m }
            repo.retryMessage(message.localId ?: message.id)
        },
    )
    }

    // The security code glides in over the chat, which keeps its place and its draft behind it.
    BackHandler(enabled = showSecurity) { showSecurity = false }
    AnimatedVisibility(visible = showSecurity, enter = Motion.pushIn(), exit = Motion.pushOut()) {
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
                    refresh()
                }
            },
        )
    }
    }
}

private const val KEY_RETRY_FIRST_MS = 2_000L
private const val KEY_RETRY_MAX_MS = 30_000L
private const val TYPING_TTL_MS = 6_000L
private const val TYPING_SEND_INTERVAL_MS = 3_000L
private const val CALL_START_LIMIT_MS = 2_000L
/** What the screens remember on this phone. Apart from the session, which goes with the account. */
private const val UI_PREFS = "relay_ui"
private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
