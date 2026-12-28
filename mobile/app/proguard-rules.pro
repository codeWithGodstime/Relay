# libsignal calls into its native library over JNI. The native side looks up
# classes and methods by their exact names, so R8 must not rename or remove them.
-keep class org.signal.libsignal.** { *; }
-keep class org.signal.libsignal.internal.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# The rustls platform verifier is also reached from native code.
-keep class org.rustls.** { *; }

# WebRTC, for calls, is used from both sides of JNI.
-keep class org.webrtc.** { *; }

# Warnings only: libraries reference optional classes that Android does not ship.
-dontwarn org.signal.libsignal.**
-dontwarn org.rustls.**
