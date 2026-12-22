# R8 rules for the release build. Most of what's below is a safety net on top of each
# library's own bundled consumer rules — belt and suspenders, since this app's own code
# (plain Kotlin classes, manual org.json field access, no reflection/serialization
# frameworks) doesn't need any keep rules of its own.

# Camera-based QR scanning (zxing-android-embedded + core zxing) talks to the camera via
# reflection on some OEM camera APIs — keep it whole rather than risk a silent scan failure.
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }

# Biometric prompt dispatches to OS-version-specific implementations by reflection internally.
-keep class androidx.biometric.** { *; }

# org.json is part of the Android platform API, not shrunk, but keep it explicit in case a
# future dependency bundles its own copy.
-keep class org.json.** { *; }

# Parcelable CREATOR fields are looked up by name via reflection by the platform.
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# Keep line numbers in stack traces for any crash reports a user shares.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
