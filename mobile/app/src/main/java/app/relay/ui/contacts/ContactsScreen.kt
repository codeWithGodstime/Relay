package app.relay.ui.contacts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.ContactPreview
import app.relay.data.formatNgPhone
import app.relay.data.normalizeNgPhone
import app.relay.ui.common.EmptyState
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Primary
import app.relay.ui.theme.PrimarySoft
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

enum class ContactsState { Loading, Empty, NoPermission, Populated, Failed }

/** Contacts: search, "On Relay" list from the server, and the SMS invite row. */
@Composable
fun ContactsScreen(
    state: ContactsState,
    contacts: List<ContactPreview>,
    query: String,
    /** Shown under the title when [state] is [ContactsState.Failed]. */
    errorMessage: String,
    onQueryChange: (String) -> Unit,
    onOpenContact: (ContactPreview) -> Unit,
    /** Starts or opens a chat with a typed number, passed in +234 (E.164) form. */
    onMessageNumber: (String) -> Unit,
    onAddContact: () -> Unit,
    onRetry: () -> Unit,
    onInviteBySms: () -> Unit,
    onAllowAccess: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val matches = contacts.filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true) || it.phone.contains(query)
    }
    // A typed valid number that is not already a contact can start a chat directly.
    val typedNumber = normalizeNgPhone(query.trim())
    val showNumberRow = typedNumber != null && contacts.none { normalizeNgPhone(it.phone) == typedNumber }

    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                title = { Text("Contacts", color = TextPrimary, fontSize = 28.sp, fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = onAddContact) { Icon(Icons.Filled.PersonAdd, contentDescription = "Add contact") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
        bottomBar = bottomBar,
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (state != ContactsState.NoPermission) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    placeholder = { Text("Search contacts by name or number", color = TextMuted) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = TextMuted) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                )
                Spacer(Modifier.height(16.dp))
            }

            if (showNumberRow &&
                (state == ContactsState.Populated || state == ContactsState.Empty)
            ) {
                NumberRow(number = typedNumber, onClick = { onMessageNumber(typedNumber) })
                Spacer(Modifier.height(16.dp))
            }

            when (state) {
                ContactsState.Loading -> Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = Primary, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                }
                ContactsState.Empty -> EmptyState(
                    icon = Icons.Filled.Contacts,
                    title = "No contacts on Relay yet",
                    body = "Add a friend by their phone number to start a conversation.",
                    actionLabel = "Add contact",
                    onAction = onAddContact,
                )
                ContactsState.Failed -> EmptyState(
                    icon = Icons.Filled.Error,
                    title = "Couldn't load contacts",
                    body = errorMessage.ifBlank { "Something went wrong. Try again." },
                    actionLabel = "Try again",
                    onAction = onRetry,
                )
                ContactsState.NoPermission -> EmptyState(
                    icon = Icons.Filled.Lock,
                    title = "Allow contacts access to find friends",
                    body = "Relay uses your address book to show which of your contacts are already here. Your contacts stay private.",
                    actionLabel = "Allow access",
                    onAction = onAllowAccess,
                )
                ContactsState.Populated -> {
                    if (matches.isEmpty()) {
                        EmptyState(
                            icon = Icons.Filled.SearchOff,
                            title = "No matching contacts",
                            body = "Try checking the spelling or search using a different phone number.",
                        )
                    } else {
                        Text("On Relay", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        LazyColumn {
                            items(matches, key = { it.phone }) { contact ->
                                ContactRow(contact, onClick = { onOpenContact(contact) })
                                HorizontalDivider(color = Border)
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        Text("Invite to Relay", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        InviteRow(onClick = onInviteBySms)
                    }
                }
            }
        }
    }
}

@Composable
private fun ContactRow(contact: ContactPreview, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        InitialsAvatar(initials = contact.initials, size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                contact.name,
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(contact.phone, color = TextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Message ${contact.name}", tint = TextMuted)
    }
}

@Composable
private fun NumberRow(number: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Border, RoundedCornerShape(16.dp))
            .background(Surface, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(PrimarySoft, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null, tint = Primary)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(formatNgPhone(number), color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text("Start a chat with this number", color = TextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

@Composable
private fun InviteRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Border, RoundedCornerShape(16.dp))
            .background(Surface, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(PrimarySoft, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Sms, contentDescription = null, tint = Primary)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text("Invite via SMS", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text("Share Relay with friends not yet on the app", color = TextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}
