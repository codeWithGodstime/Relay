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

        // Backend environment. REQUIRED: the build fails unless one is chosen, with -PrelayEnv=<name>
        // or the RELAY_ENV environment variable. There is no default and no fallback.
        //   local   -> the Django dev server on this PC, reached from an emulator at 10.0.2.2:8000
        //   render  -> the hosted backend on Render
        //   droplet -> the backend on the DigitalOcean droplet (Nginx, HTTPS via Let's Encrypt)
        // Example: .\gradlew.bat assembleDebug -PrelayEnv=local
        val relayEnvName = (project.findProperty("relayEnv") as String?)?.takeIf { it.isNotBlank() }
            ?: System.getenv("RELAY_ENV")?.takeIf { it.isNotBlank() }
            ?: throw GradleException(
                "RELAY_ENV is not set. Build with -PrelayEnv=local or -PrelayEnv=render (or set the RELAY_ENV variable)."
            )
        val relayEnvs = mapOf(
            "local" to ("http://10.0.2.2:8000/api/" to "ws://10.0.2.2:8000/ws/chat/"),
            "render" to ("https://relay-api-t9z3.onrender.com/api/" to "wss://relay-api-t9z3.onrender.com/ws/chat/"),
            "droplet" to ("https://104-248-247-25.sslip.io/api/" to "wss://104-248-247-25.sslip.io/ws/chat/"),
        )
        val (apiBaseUrl, wsUrl) = relayEnvs[relayEnvName] ?: throw GradleException(
            "Unknown relayEnv '$relayEnvName'. Use one of: ${relayEnvs.keys.joinToString()}."
        )
        logger.lifecycle("Relay backend environment: $relayEnvName -> $apiBaseUrl")
        buildConfigField("String", "RELAY_ENV", "\"$relayEnvName\"")
        buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
        buildConfigField("String", "WS_URL", "\"$wsUrl\"")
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

    buildTypes {
        release {
            // Shrink and obfuscate the Kotlin and library code, and drop unused resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Release ships the two phone ABIs. x86 and x86_64 are emulator-only, and each adds ~75 MB
            // of libsignal. Debug builds keep all ABIs so the emulator still runs.
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    packaging {
        jniLibs {
            // libsignal ships a testing build of its native library. The app loads it only as a fallback
            // (Native.loadNativeCode tries signal_jni_testing first, then signal_jni), so it is never used.
            excludes += "**/libsignal_jni_testing.so"
        }
        resources {
            // The libsignal-client jar carries desktop (JVM) natives: .dylib, .dll and .so for Mac, Windows
            // and Linux. Android cannot load them, and they add about 100 MB to the APK.
            excludes += listOf("**/*.dylib", "**/*.dll", "**/*.so")
        }
    }
}

// libsignal's native libraries ship with full debug info (about 65 MB of each 74 MB library), and AGP does
// not strip them. After the native libs are merged (debug and release), strip them with the NDK's llvm-strip.
// --strip-unneeded keeps the dynamic symbols the JNI calls depend on.
tasks.matching { it.name == "mergeReleaseNativeLibs" || it.name == "mergeDebugNativeLibs" }.configureEach {
    doLast {
        val os = System.getProperty("os.name")
        val host = when {
            os.startsWith("Windows") -> "windows-x86_64"
            os.startsWith("Mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val exe = if (host.startsWith("windows")) ".exe" else ""
        // The SDK comes from ANDROID_HOME, or from sdk.dir in local.properties (Android Studio writes it).
        val sdk = System.getenv("ANDROID_HOME")?.let(::File)
            ?: System.getenv("ANDROID_SDK_ROOT")?.let(::File)
            ?: rootProject.file("local.properties").takeIf { it.exists() }?.readLines()
                ?.firstOrNull { it.startsWith("sdk.dir=") }
                ?.substringAfter("=")?.replace("\\:", ":")?.replace("\\\\", "\\")?.let(::File)
        val ndk = sdk?.resolve("ndk")?.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
        check(ndk != null) { "No Android NDK found under the SDK. Install it, or set ANDROID_HOME." }
        val strip = ndk.resolve("toolchains/llvm/prebuilt/$host/bin/llvm-strip$exe")
        check(strip.exists()) { "llvm-strip not found at $strip" }
        outputs.files.asFileTree.matching { include("**/libsignal_jni.so") }.forEach { lib ->
            val before = lib.length()
            val process = ProcessBuilder(strip.path, "--strip-unneeded", lib.path).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "llvm-strip failed on ${lib.name}: $log" }
            logger.lifecycle("Stripped ${lib.parentFile.name}/${lib.name}: ${before / 1_000_000} MB -> ${lib.length() / 1_000_000} MB")
        }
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
    // NotificationCompat's call style.
    implementation(libs.androidx.core.ktx)
    // Calls in Android's telecom system, for headset and car buttons and the audio routes.
    implementation(libs.androidx.core.telecom)
    // WebSocket client for real-time events. java.net.http is not available below API 33.
    implementation(libs.okhttp)
    // Voice calls. Its 64-bit native libraries are 16 KB aligned.
    implementation(libs.webrtc)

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
