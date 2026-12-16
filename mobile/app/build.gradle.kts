plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.relay"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.relay"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        // Backend base URL. 10.0.2.2 is the Android emulator's alias for the host machine.
        // Release builds must point at the HTTPS production host.
        buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8000/api/\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // libsignal-android needs core library desugaring on minSdk 26.
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
        // Material 3 top app bar and related APIs are still marked experimental in this BOM.
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material.ExperimentalMaterialApi",
        )
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.3")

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
