package app.relay.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.relay.ui.onboarding.PhoneScreen
import app.relay.ui.onboarding.ProfileSetupScreen
import app.relay.ui.onboarding.SplashScreen
import app.relay.ui.onboarding.VerifyCodeScreen
import app.relay.ui.onboarding.WelcomeScreen

/** Onboarding flow: Splash, Welcome, Phone, Verify, then Profile (new accounts only). */
private enum class Step { Splash, Welcome, Phone, Verify, Profile, Chats }

@Composable
fun RelayApp() {
    var step by remember { mutableStateOf(Step.Splash) }
    var isNewAccount by remember { mutableStateOf(true) }
    var phone by remember { mutableStateOf("") }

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
            onVerified = { _ -> step = if (isNewAccount) Step.Profile else Step.Chats },
        )
        Step.Profile -> ProfileSetupScreen(
            onBack = { step = Step.Verify },
            onContinue = { _ -> step = Step.Chats },
        )
        Step.Chats -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            // Placeholder until the Chats screen (step 6) is built.
            Text("Chats")
        }
    }
}
