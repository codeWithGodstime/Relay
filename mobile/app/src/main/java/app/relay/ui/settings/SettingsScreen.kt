package app.relay.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import app.relay.ui.common.pressable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

/** Settings: profile card, four rows, a red Delete account row, and a red Log out row. */
@Composable
fun SettingsScreen(
    name: String,
    initials: String,
    phone: String,
    onOpenRow: (String) -> Unit,
    onLogout: () -> Unit,
    deleting: Boolean,
    onDeleteAccount: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { if (!deleting) confirmDelete = false },
            title = { Text("Delete account?") },
            text = {
                Text(
                    "This deletes your account, your messages, your encryption keys and your contacts from Relay. " +
                        "It cannot be undone. Your chats with others stay on their phones without your messages.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        confirmDelete = false
                        onDeleteAccount()
                    },
                ) { Text("Delete", color = Error) }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
    Scaffold(
        containerColor = Background,
        bottomBar = bottomBar,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Settings", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Border, RoundedCornerShape(16.dp))
                    .background(Surface, RoundedCornerShape(16.dp))
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                InitialsAvatar(initials = initials, size = 56.dp)
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(name, color = TextPrimary, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(phone, color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Border, RoundedCornerShape(16.dp))
                    .background(Background, RoundedCornerShape(16.dp)),
            ) {
                SettingsRow(Icons.Filled.Person, "Account") { onOpenRow("Account") }
                SettingsRow(Icons.Filled.Notifications, "Notifications") { onOpenRow("Notifications") }
                SettingsRow(Icons.Filled.Lock, "Privacy") { onOpenRow("Privacy") }
                SettingsRow(Icons.AutoMirrored.Filled.Help, "Help") { onOpenRow("Help") }
            }

            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Border, RoundedCornerShape(16.dp))
                    .pressable(onClick = { if (!deleting) confirmDelete = true })
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Delete, contentDescription = null, tint = Error)
                Spacer(Modifier.width(16.dp))
                Text(if (deleting) "Deleting account…" else "Delete account", color = Error, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Border, RoundedCornerShape(16.dp))
                    .pressable(onClick = onLogout)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, tint = Error)
                Spacer(Modifier.width(16.dp))
                Text("Log out", color = Error, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun SettingsRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = TextMuted)
        Spacer(Modifier.width(16.dp))
        Text(label, color = TextPrimary, fontSize = 16.sp, lineHeight = 24.sp, modifier = Modifier.weight(1f))
        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = TextMuted)
    }
}
