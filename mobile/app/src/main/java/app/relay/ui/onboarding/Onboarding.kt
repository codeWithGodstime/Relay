package app.relay.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import app.relay.data.initialsOf
import app.relay.data.normalizeNgPhone
import app.relay.ui.common.InitialsAvatar
import app.relay.ui.common.RelayPrimaryButton
import app.relay.ui.common.RelayTextLink
import app.relay.ui.theme.Background
import app.relay.ui.theme.Border
import app.relay.ui.theme.Error
import app.relay.ui.theme.Primary
import app.relay.ui.theme.Surface
import app.relay.ui.theme.TextMuted
import app.relay.ui.theme.TextPrimary

private val Margin = 16.dp

@Composable
fun SplashScreen(onDone: () -> Unit) {
    LaunchedEffect(Unit) {
        delay(1200)
        onDone()
    }
    Column(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).background(Background),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LogoMark()
        Spacer(Modifier.height(24.dp))
        CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Primary, strokeWidth = 2.dp)
    }
}

@Composable
fun WelcomeScreen(onCreateAccount: () -> Unit, onLogin: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .background(Background)
            .padding(horizontal = Margin, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 96.dp)) {
            LogoMark()
            Spacer(Modifier.height(24.dp))
            Text("Relay", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Stay close to the people who matter",
                color = TextMuted,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                textAlign = TextAlign.Center,
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            RelayPrimaryButton(text = "Create account", onClick = onCreateAccount)
            RelayTextLink(text = "I already have an account", onClick = onLogin)
        }
    }
}

/** Phone number entry. Nigeria only: fixed +234 prefix, no country picker. */
@Composable
fun PhoneScreen(onBack: () -> Unit, onContinue: (String) -> Unit, sending: Boolean = false) {
    var input by remember { mutableStateOf("") }
    val normalized = normalizeNgPhone(input)
    val showError = input.isNotBlank() && normalized == null

    ScreenFrame(onBack = onBack) {
        Text("What's your phone number?", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("We'll send a 6-digit code.", color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp)
        Spacer(Modifier.height(32.dp))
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
                isError = showError,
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
        if (showError) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Enter a valid Nigerian number, e.g. 0803 123 4567",
                color = Error,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }
        Spacer(Modifier.height(24.dp))
        RelayPrimaryButton(
            text = "Continue",
            enabled = normalized != null && !sending,
            loading = sending,
            onClick = { normalized?.let(onContinue) },
        )
    }
}

/**
 * Six OTP boxes, 48 x 56, 8dp gap. [wrong] turns all boxes red.
 * A complete code goes to [onVerified]; the caller checks it with the server and sets [wrong]
 * if it was rejected. [onResend] asks for a new code. The caller sends the first one.
 */
@Composable
fun VerifyCodeScreen(
    phoneE164: String,
    onBack: () -> Unit,
    onVerified: (String) -> Unit,
    wrong: Boolean = false,
    verifying: Boolean = false,
    onResend: () -> Unit = {},
) {
    var code by remember { mutableStateOf("") }
    var secondsLeft by remember { mutableIntStateOf(30) }

    LaunchedEffect(secondsLeft) {
        if (secondsLeft > 0) {
            delay(1000)
            secondsLeft -= 1
        }
    }
    LaunchedEffect(code) {
        if (code.length == 6) onVerified(code)
    }

    val masked = phoneE164.let { p -> if (p.length == 14) "${p.substring(0, 7)} *** ${p.substring(10)}" else p }

    ScreenFrame(onBack = onBack) {
        Text("Enter the code", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("Sent to $masked", color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp)
        Spacer(Modifier.height(32.dp))

        BasicTextField(
            value = code,
            onValueChange = { new -> if (new.length <= 6 && new.all { it.isDigit() }) code = new },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            decorationBox = { inner ->
                Box {
                    // The real input is invisible but still focusable; the boxes draw the digits.
                    Box(Modifier.matchParentSize().alpha(0f)) { inner() }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(6) { i ->
                        val filled = i < code.length
                        val borderColor = when {
                            wrong -> Error
                            filled -> Primary
                            else -> Border
                        }
                        Box(
                            modifier = Modifier
                                .size(width = 48.dp, height = 56.dp)
                                .border(2.dp, borderColor, RoundedCornerShape(12.dp))
                                .background(Background, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                code.getOrNull(i)?.toString() ?: "",
                                color = TextPrimary,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    }
                }
            },
        )

        Spacer(Modifier.height(12.dp))
        when {
            verifying -> Text("Verifying...", color = Primary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            wrong -> Text("That code is incorrect", color = Error, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (secondsLeft > 0) {
                Text(
                    "Resend code in 0:${secondsLeft.toString().padStart(2, '0')}",
                    color = TextMuted,
                    fontSize = 14.sp,
                )
            } else {
                RelayTextLink(
                    text = "Resend code",
                    onClick = {
                        code = ""
                        secondsLeft = 30
                        onResend()
                    },
                )
            }
        }
    }
}

/**
 * Profile setup. Name is required; the avatar shows initials only (no upload).
 * The password is what the backend uses for Basic auth, so it must be at least 8 characters.
 */
@Composable
fun ProfileSetupScreen(
    onBack: () -> Unit,
    onContinue: (name: String, password: String) -> Unit,
    saving: Boolean = false,
    error: String? = null,
) {
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var nameRequired by remember { mutableStateOf(false) }
    var passwordShort by remember { mutableStateOf(false) }
    val initials = initialsOf(name)

    ScreenFrame(onBack = onBack) {
        Text("Set up your profile", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Add your name so friends recognize you.",
            color = TextMuted,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        Spacer(Modifier.height(32.dp))
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            InitialsAvatar(initials = initials, size = 96.dp)
        }
        Spacer(Modifier.height(32.dp))
        Text("Your name", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        TextField(
            value = name,
            onValueChange = {
                name = it
                nameRequired = false
            },
            placeholder = { Text("Enter your full name", color = TextMuted) },
            singleLine = true,
            isError = nameRequired,
            shape = RoundedCornerShape(12.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Surface,
                unfocusedContainerColor = Surface,
                errorContainerColor = Surface,
                focusedIndicatorColor = Primary,
                unfocusedIndicatorColor = Border,
                errorIndicatorColor = Error,
            ),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        )
        if (nameRequired) {
            Spacer(Modifier.height(8.dp))
            Text("Please enter your name", color = Error, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.height(24.dp))
        Text("Password", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        TextField(
            value = password,
            onValueChange = {
                password = it
                passwordShort = false
            },
            placeholder = { Text("At least 8 characters", color = TextMuted) },
            singleLine = true,
            isError = passwordShort,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            shape = RoundedCornerShape(12.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Surface,
                unfocusedContainerColor = Surface,
                errorContainerColor = Surface,
                focusedIndicatorColor = Primary,
                unfocusedIndicatorColor = Border,
                errorIndicatorColor = Error,
            ),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        )
        if (passwordShort) {
            Spacer(Modifier.height(8.dp))
            Text("Use at least 8 characters", color = Error, fontSize = 12.sp, lineHeight = 16.sp)
        }
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Text(error, color = Error, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.height(24.dp))
        RelayPrimaryButton(
            text = "Continue",
            loading = saving,
            onClick = {
                when {
                    name.isBlank() -> nameRequired = true
                    password.length < 8 -> passwordShort = true
                    else -> onContinue(name.trim(), password)
                }
            },
        )
    }
}

/** Login for existing accounts: the password for the number entered on the Phone screen. */
@Composable
fun PasswordLoginScreen(
    phoneE164: String,
    onBack: () -> Unit,
    onSignIn: (password: String) -> Unit,
    signingIn: Boolean = false,
    error: String? = null,
) {
    var password by remember { mutableStateOf("") }
    val masked = phoneE164.let { p -> if (p.length == 14) "${p.substring(0, 7)} *** ${p.substring(10)}" else p }

    ScreenFrame(onBack = onBack) {
        Text("Enter your password", color = TextPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("For $masked", color = TextMuted, fontSize = 16.sp, lineHeight = 24.sp)
        Spacer(Modifier.height(32.dp))
        TextField(
            value = password,
            onValueChange = { password = it },
            placeholder = { Text("Password", color = TextMuted) },
            singleLine = true,
            isError = error != null,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            shape = RoundedCornerShape(12.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Surface,
                unfocusedContainerColor = Surface,
                errorContainerColor = Surface,
                focusedIndicatorColor = Primary,
                unfocusedIndicatorColor = Border,
                errorIndicatorColor = Error,
            ),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        )
        if (error != null) {
            Spacer(Modifier.height(12.dp))
            Text(error, color = Error, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(24.dp))
        RelayPrimaryButton(
            text = "Log in",
            enabled = password.isNotEmpty(),
            loading = signingIn,
            onClick = { onSignIn(password) },
        )
    }
}

@Composable
private fun LogoMark() {
    // Placeholder for the Relay logo. The Stitch logo PNG is not extracted yet.
    Box(
        modifier = Modifier.size(72.dp).background(Primary, RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text("R", color = Background, fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ScreenFrame(onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    // safeDrawing keeps the frame clear of the status bar, navigation bar, and the keyboard.
    Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).background(Background)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = Margin),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RelayTextLink(text = "Back", onClick = onBack)
            Spacer(Modifier.weight(1f))
            Text("Relay", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.width(48.dp))
        }
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = Margin), content = content)
    }
}
