package app.relay.ui.contacts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import app.relay.ui.common.pressable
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
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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

enum class ContactsState { Loading, Empty, NoPermission, Populated }

/**
 * Contacts (design screen 7). [onRelay] are device contacts that have a Relay account, and [invite] are
 * the rest. [state] is [ContactsState.Empty] when there are no contacts on Relay. [query] filters both
 * sections by name or number. [discovered] is false until the server has said who is on Relay: then [invite] is the
 * whole address book, shown without "Not on Relay" labels.
 */
@Composable
fun ContactsScreen(
    state: ContactsState,
    onRelay: List<ContactPreview>,
    invite: List<ContactPreview>,
    query: String,
    discovered: Boolean,
    onQueryChange: (String) -> Unit,
    onOpenContact: (ContactPreview) -> Unit,
    /** Starts or opens a chat with a typed number, passed in +234 (E.164) form. */
    onMessageNumber: (String) -> Unit,
    onAddContact: () -> Unit,
    onInviteBySms: () -> Unit,
    onAllowAccess: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val searching = query.isNotBlank()
    val matchesOn = onRelay.filter { matchesContact(it, query) }
    val matchesInvite = invite.filter { matchesContact(it, query) }
    val noResults = searching && matchesOn.isEmpty() && matchesInvite.isEmpty()
    // A typed valid number that is not already on Relay as a contact can start a chat directly.
    val typedNumber = normalizeNgPhone(query.trim())
    val showNumberRow = typedNumber != null && onRelay.none { normalizeNgPhone(it.phone) == typedNumber }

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
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (state != ContactsState.NoPermission) {
                item {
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
            }

            if (typedNumber != null && showNumberRow && (state == ContactsState.Populated || state == ContactsState.Empty)) {
                item {
                    NumberRow(number = typedNumber, onClick = { onMessageNumber(typedNumber) })
                    Spacer(Modifier.height(16.dp))
                }
            }

            when (state) {
                ContactsState.Loading -> item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = Primary, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                    }
                }
                ContactsState.NoPermission -> item {
                    EmptyState(
                        icon = Icons.Filled.Lock,
                        title = "Allow contacts access to find friends",
                        body = "Relay uses your address book to show which of your contacts are already here. Your contacts stay private.",
                        actionLabel = "Allow access",
                        onAction = onAllowAccess,
                    )
                }
                ContactsState.Empty, ContactsState.Populated -> {
                    if (noResults) {
                        item {
                            EmptyState(
                                icon = Icons.Filled.SearchOff,
                                title = "No matching contacts",
                                body = "Try checking the spelling or search using a different phone number.",
                            )
                        }
                    } else {
                        if (matchesOn.isNotEmpty()) {
                            item { SectionTitle("On Relay") }
                            items(matchesOn, key = { "on-${it.phone}" }) { contact ->
                                OnRelayRow(contact, onClick = { onOpenContact(contact) }, modifier = Modifier.animateItem())
                                HorizontalDivider(color = Border)
                            }
                        } else if (state == ContactsState.Empty && !searching) {
                            item {
                                EmptyState(
                                    icon = Icons.Filled.Contacts,
                                    title = "No contacts on Relay yet",
                                    body = "Invite your friends to Relay to start chatting.",
                                    actionLabel = "Invite friends",
                                    onAction = onInviteBySms,
                                )
                            }
                        }

                        if (matchesInvite.isNotEmpty() || !searching) {
                            item {
                                Spacer(Modifier.height(16.dp))
                                SectionTitle(if (discovered) "Invite to Relay" else "Your contacts")
                                if (!discovered) {
                                    Text(
                                        "We'll show who is on Relay once you're online.",
                                        color = TextMuted,
                                        fontSize = 14.sp,
                                        lineHeight = 20.sp,
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                InviteRow(onClick = onInviteBySms)
                                Spacer(Modifier.height(8.dp))
                            }
                            items(matchesInvite, key = { "invite-${it.phone}" }) { contact ->
                                InviteContactRow(contact, showBadge = discovered)
                                HorizontalDivider(color = Border)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Name or number match. Numbers match with or without the leading 0 (e.g. 0803 or +234 803). */
private fun matchesContact(contact: ContactPreview, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    if (contact.name.contains(q, ignoreCase = true)) return true
    val digits = q.filter { it.isDigit() }
    if (digits.isEmpty()) return false
    val phoneDigits = contact.phone.filter { it.isDigit() }
    val national = phoneDigits.removePrefix("234")
    return phoneDigits.contains(digits) || ("0$national").contains(digits)
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = TextPrimary, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun StatusBadge(label: String, onRelay: Boolean) {
    Box(
        modifier = Modifier
            .background(if (onRelay) PrimarySoft else Surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            label,
            color = if (onRelay) Primary else TextMuted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun OnRelayRow(contact: ContactPreview, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressable(onClick = onClick)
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
        StatusBadge(label = "On Relay", onRelay = true)
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Message ${contact.name}", tint = TextMuted)
    }
}

@Composable
private fun InviteContactRow(contact: ContactPreview, showBadge: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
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
        if (showBadge) StatusBadge(label = "Not on Relay", onRelay = false)
    }
}

@Composable
private fun NumberRow(number: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Border, RoundedCornerShape(16.dp))
            .background(Surface, RoundedCornerShape(16.dp))
            .pressable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(PrimarySoft, CircleShape),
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
            .pressable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(PrimarySoft, CircleShape),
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
