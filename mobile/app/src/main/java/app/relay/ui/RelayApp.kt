package app.relay.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.relay.data.ChatPreview
import app.relay.data.ContactPreview
import app.relay.data.MessagePreview
import app.relay.data.formatNgPhone
import app.relay.data.sampleChats
import app.relay.data.sampleContacts
import app.relay.data.sampleThread
import app.relay.ui.chats.ChatsScreen
import app.relay.ui.chats.ChatsState
import app.relay.ui.common.MainTab
import app.relay.ui.common.RelayBottomBar
import app.relay.ui.contacts.ContactsScreen
import app.relay.ui.contacts.ContactsState
import app.relay.ui.conversation.ConversationScreen
import app.relay.ui.conversation.ConversationState
import app.relay.ui.onboarding.PhoneScreen
import app.relay.ui.onboarding.ProfileSetupScreen
import app.relay.ui.onboarding.SplashScreen
import app.relay.ui.onboarding.VerifyCodeScreen
import app.relay.ui.onboarding.WelcomeScreen
import app.relay.ui.settings.SettingsScreen

/** Onboarding: Splash, Welcome, Phone, Verify, then Profile (new accounts only). Then the main shell. */
private enum class Step { Splash, Welcome, Phone, Verify, Profile, Main }

@Composable
fun RelayApp() {
    var step by remember { mutableStateOf(Step.Splash) }
    var isNewAccount by remember { mutableStateOf(true) }
    var phone by remember { mutableStateOf("") }
    var userName by remember { mutableStateOf("Tunde Bakare") }

    when (step) {
        Step.Splash -> SplashScreen(onDone = { step = Step.Welcome })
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
            onContinue = { e164 ->
                phone = e164
                step = Step.Verify
            },
        )
        Step.Verify -> VerifyCodeScreen(
            phoneE164 = phone,
            onBack = { step = Step.Phone },
            // Server verification is not wired yet; any six digits move on.
            onVerified = { _ -> step = if (isNewAccount) Step.Profile else Step.Main },
        )
        Step.Profile -> ProfileSetupScreen(
            onBack = { step = Step.Verify },
            onContinue = { name ->
                userName = name
                step = Step.Main
            },
        )
        Step.Main -> MainShell(
            userName = userName,
            phone = phone,
            onLogout = { step = Step.Welcome },
        )
    }
}

/** Bottom tabs plus the conversation view. Sample data until the backend is wired. */
@Composable
private fun MainShell(userName: String, phone: String, onLogout: () -> Unit) {
    var tab by remember { mutableStateOf(MainTab.Chats) }
    var openChat by remember { mutableStateOf<ChatPreview?>(null) }
    var contactQuery by remember { mutableStateOf("") }
    val messages = remember { mutableStateListOf<MessagePreview>().apply { addAll(sampleThread) } }
    var nextId by remember { mutableLongStateOf(100L) }

    val chat = openChat
    if (chat != null) {
        ConversationScreen(
            contactName = chat.name,
            contactInitials = chat.initials,
            statusLine = "Online",
            state = ConversationState.Populated,
            messages = messages.toList(),
            typing = false,
            onBack = { openChat = null },
            onSend = { text ->
                messages.add(MessagePreview(id = nextId++, text = text, outgoing = true, time = "Now"))
            },
            onRetry = { /* Failed sends are not produced by sample data yet. */ },
        )
        return
    }

    val bottomBar: @Composable () -> Unit = { RelayBottomBar(selected = tab, onSelect = { tab = it }) }

    when (tab) {
        MainTab.Chats -> ChatsScreen(
            state = ChatsState.Populated,
            chats = sampleChats,
            onOpenChat = { openChat = it },
            onNewChat = { tab = MainTab.Contacts },
            onSearch = { /* Search is not built yet. */ },
            onFindContacts = { tab = MainTab.Contacts },
            bottomBar = bottomBar,
        )
        MainTab.Contacts -> ContactsScreen(
            state = ContactsState.Populated,
            contacts = sampleContacts,
            query = contactQuery,
            onQueryChange = { contactQuery = it },
            onOpenContact = { contact: ContactPreview ->
                openChat = ChatPreview(contact.name, contact.initials, "", "", 0)
            },
            onInviteBySms = { /* SMS invites are not built yet. */ },
            onInviteFriends = { /* Not built yet. */ },
            onAllowAccess = { /* Permission flow is not built yet. */ },
            bottomBar = bottomBar,
        )
        MainTab.Settings -> SettingsScreen(
            name = userName,
            initials = userName.split(" ").filter { it.isNotBlank() }.take(2).joinToString("") { it.first().toString() }.uppercase(),
            phone = if (phone.isBlank()) "+234 803 123 4567" else formatNgPhone(phone),
            onOpenRow = { /* Settings sub-screens are not built yet. */ },
            onLogout = onLogout,
            bottomBar = bottomBar,
        )
    }
}
