plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.relay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "app.relay"
        // libsignal-android needs core library desugaring on minSdk 26.
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        // Backend base URL. Defaults to the Render deployment of backend/ (HTTPS).
        // Override per build, e.g. -PrelayApiBaseUrl=https://<id>.ngrok-free.app/api/ to test against a local backend.
        val apiBaseUrl = (project.findProperty("relayApiBaseUrl") as String?)
            ?: "https://relay-api-t9z3.onrender.com/api/"
        buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        // libsignal-android needs core library desugaring on minSdk 26.
        isCoreLibraryDesugaringEnabled = true
    }
}

kotlin {
    compilerOptions {
        // Material 3 top app bar and related APIs are still marked experimental in this BOM.
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.activity.compose)
    // WebSocket client for real-time events. java.net.http is not available below API 33.
    implementation(libs.okhttp)

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // Signal Protocol for end-to-end encryption. 0.86.5 ships 16 KB-aligned native libs.
    implementation("org.signal:libsignal-android:0.86.5")

    // Pull in the 16 KB-aligned graphics-path release (transitive via Compose).
    constraints {
        implementation("androidx.graphics:graphics-path:1.1.0") {
            because("1.1.0 ships 16 KB-aligned native libraries")
        }
    }
}
