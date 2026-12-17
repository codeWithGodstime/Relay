package app.relay.ui.contacts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.relay.data.normalizeNgPhone
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

/**
 * Form to add a contact by Nigerian number. [error] is the server's message after a failed
 * attempt. [onSubmit] receives the number in +234 form.
 */
@Composable
fun AddContactScreen(
    saving: Boolean,
    error: String?,
    onBack: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val normalized = normalizeNgPhone(input)
    // A local format error takes precedence; otherwise show what the server said.
    val localError = if (input.isNotBlank() && normalized == null) {
        "Enter a valid Nigerian number, e.g. 0803 123 4567"
    } else {
        null
    }
    val shownError = localError ?: error

    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                title = { Text("Add contact", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextPrimary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Enter the number they use on Relay.",
                color = TextMuted,
                fontSize = 16.sp,
                lineHeight = 24.sp,
            )
            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .height(52.dp)
                        .background(Surface, RoundedCornerShape(12.dp))
                        .border(1.dp, Border, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("+234", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }
                Spacer(Modifier.width(12.dp))
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("080 1234 5678", color = TextMuted) },
                    singleLine = true,
                    isError = shownError != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    shape = RoundedCornerShape(12.dp),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Surface,
                        unfocusedContainerColor = Surface,
                        errorContainerColor = Surface,
                        focusedIndicatorColor = Primary,
                        unfocusedIndicatorColor = Border,
                        errorIndicatorColor = Error,
                    ),
                    modifier = Modifier.weight(1f).height(52.dp),
                )
            }
            if (shownError != null) {
                Spacer(Modifier.height(8.dp))
                Text(shownError, color = Error, fontSize = 12.sp, lineHeight = 16.sp)
            }
            Spacer(Modifier.height(24.dp))
            RelayPrimaryButton(
                text = "Add contact",
                enabled = normalized != null && !saving,
                loading = saving,
                onClick = { normalized?.let(onSubmit) },
            )
        }
    }
}
