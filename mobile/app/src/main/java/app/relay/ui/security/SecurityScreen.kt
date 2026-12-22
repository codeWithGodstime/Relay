package app.relay.ui.security

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.SecurityInfo
import app.relay.ui.theme.Background
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary
import app.relay.ui.theme.Warning

/**
 * Safety number for one contact. The two people compare the 60-digit code in person (or on a call that
 * they trust). A match means no one is between them. Checking is optional: a contact's new key is normally used
 * at once, with a note in the chat. Only for a contact marked as verified must the user accept the new code first.
 */
@Composable
fun SecurityScreen(
    contactName: String,
    info: SecurityInfo?,
    onBack: () -> Unit,
    onVerifiedChange: (Boolean) -> Unit,
    onAcceptChange: () -> Unit,
) {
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
                    Text("Security code", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(horizontal = 24.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            if (info == null) {
                Text(
                    "Send $contactName a message first. A security code appears once your chat is set up.",
                    color = TextMuted,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
                return@Column
            }

            if (info.keyChanged) {
                KeyChangedBlock(contactName = contactName, changedCode = info.changedCode, onAccept = onAcceptChange)
                Spacer(Modifier.height(24.dp))
            }

            Text(
                if (info.keyChanged) "Your current code with $contactName" else "Your code with $contactName",
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Compare this code with $contactName, in person or on a call you trust. If the codes match, " +
                    "only you two can read your messages.",
                color = TextMuted,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
            Spacer(Modifier.height(16.dp))
            CodeBlock(info.code)
            Spacer(Modifier.height(16.dp))

            if (info.verified) {
                Text("Verified", color = Primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { onVerifiedChange(false) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Clear verified mark")
                }
            } else {
                Button(
                    onClick = { onVerifiedChange(true) },
                    enabled = info.code != null,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                ) {
                    Text("The codes match")
                }
            }
        }
    }
}

@Composable
private fun KeyChangedBlock(contactName: String, changedCode: String?, onAccept: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "$contactName's security code changed",
            color = Warning,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "This usually means $contactName reinstalled Relay or got a new phone. It can also mean someone is " +
                "intercepting your chat. You verified $contactName before, so compare the new code with them. " +
                "Until you accept it, you can read their messages but not send any.",
            color = TextMuted,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        Spacer(Modifier.height(16.dp))
        CodeBlock(changedCode)
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onAccept,
            enabled = changedCode != null,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = Warning),
        ) {
            Text("Accept the new code")
        }
    }
}

/** The 60-digit code in rows of 12 groups of five digits, as the other person sees it. */
@Composable
private fun CodeBlock(code: String?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Surface)
            .padding(16.dp),
    ) {
        if (code == null) {
            Text("No code yet.", color = TextMuted, fontSize = 14.sp)
            return@Column
        }
        val groups = code.replace(" ", "").chunked(5)
        groups.chunked(4).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                row.forEach { group ->
                    Text(
                        group,
                        color = TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 16.sp,
                        letterSpacing = 0.5.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}
