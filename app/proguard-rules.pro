# Opensky Android v3.0.0-true-pipeline R8 / ProGuard Rules

# Preserve Android Services, Activities, and TileService entrypoints
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.service.quicksettings.TileService

# Preserve Opensky core protocol & data classes
-keep class app.opensky.core.** { *; }
-keep class app.opensky.android.overlay.** { *; }
-keep class app.opensky.android.voice.** { *; }

# Optional Sherpa-ONNX / Shizuku reflective integration hooks
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn rikka.shizuku.**
-keep class com.k2fsa.sherpa.onnx.** { *; }

# OkHttp / Okio / org.json
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations
