package app.relay.ui.settings

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.relay.ui.theme.CardShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.theme.Background
import app.relay.ui.theme.Error
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

/**
 * The system page that fixes what keeps calls from showing, or null when nothing does: notifications off, a calls
 * channel blocked, or full-screen calls not allowed.
 */
private fun callsFix(context: Context): Intent? {
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
    val manager = context.getSystemService(NotificationManager::class.java)
    // CallNotifications starts the id of every calls channel this way.
    val blocked = manager.notificationChannels.firstOrNull {
        it.id.startsWith("calls_") && it.importance == NotificationManager.IMPORTANCE_NONE
    }
    if (blocked != null) {
        return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, blocked.id)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !manager.canUseFullScreenIntent()) {
        return Intent(
            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
            Uri.fromParts("package", context.packageName, null),
        )
    }
    return null
}

/** Settings: profile card, four rows, a Calls row when calls cannot show properly, and a red Delete account row. */
@Composable
fun SettingsScreen(
    name: String,
    initials: String,
    phone: String,
    onOpenRow: (String) -> Unit,
    deleting: Boolean,
    onDeleteAccount: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    // Read again on every return to the screen, so the row goes once the user has fixed it.
    val context = LocalContext.current
    var callsFix by remember { mutableStateOf(callsFix(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) callsFix = callsFix(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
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
                    .background(Surface, CardShape)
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
                    .clip(CardShape)
                    .background(Surface),
            ) {
                SettingsRow(Icons.Filled.Person, "Account") { onOpenRow("Account") }
                SettingsRow(Icons.Filled.Notifications, "Notifications") { onOpenRow("Notifications") }
                callsFix?.let { page -> SettingsRow(Icons.Filled.Call, "Calls") { context.startActivity(page) } }
                SettingsRow(Icons.Filled.Lock, "Privacy") { onOpenRow("Privacy") }
                SettingsRow(Icons.AutoMirrored.Filled.Help, "Help") { onOpenRow("Help") }
            }

            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pressable(shape = CardShape, onClick = { if (!deleting) confirmDelete = true })
                    .background(Error.copy(alpha = 0.07f))
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Delete, contentDescription = null, tint = Error)
                Spacer(Modifier.width(16.dp))
                Text(if (deleting) "Deleting account…" else "Delete account", color = Error, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun SettingsRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressable(shape = CardShape, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = TextMuted)
        Spacer(Modifier.width(16.dp))
        Text(label, color = TextPrimary, fontSize = 16.sp, lineHeight = 24.sp, modifier = Modifier.weight(1f))
        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = TextMuted)
    }
}
