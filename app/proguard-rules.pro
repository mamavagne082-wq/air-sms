# AirHybrid R8 / ProGuard rules

# Preserve Kotlin metadata for coroutines and inline/suspend safety
-keepattributes Signature,InnerClasses,EnclosingMethod,AnnotationDefault
-keepattributes SourceFile,LineNumberTable

# Keep app data models and enums referenced by name or JSON serialization
-keep class com.airhybrid.app.core.RouteMode { *; }
-keep class com.airhybrid.app.core.PacketType { *; }
-keep class com.airhybrid.app.core.AppTheme { *; }
-keep class com.airhybrid.app.core.HybridPacket { *; }
-keep class com.airhybrid.app.core.Peer { *; }
-keep class com.airhybrid.app.core.ChatMessage { *; }
-keep class com.airhybrid.app.core.CallLogEntry { *; }
-keep class com.airhybrid.app.core.OtpResult { *; }
-keep class com.airhybrid.app.core.ReleaseInfo { *; }

# Keep Android entry points
-keep public class com.airhybrid.app.MainActivity { *; }
-keep public class com.airhybrid.app.CallActivity { *; }
-keep public class com.airhybrid.app.PhotoViewerActivity { *; }
-keep public class com.airhybrid.app.service.RelayService { *; }

# Coroutines
-dontwarn kotlinx.coroutines.debug.**
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Remove verbose debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}

# Google Nearby Connections, Auth & Play Services
-dontwarn com.google.android.gms.**
-keep class com.google.android.gms.nearby.** { *; }
-keep class com.google.android.gms.auth.** { *; }
-keep class com.airhybrid.app.core.NoteEntry { *; }
-keep class com.airhybrid.app.core.StoryEntry { *; }
-keep class com.airhybrid.app.core.DiscoverUser { *; }
-keep class com.airhybrid.app.core.OnlineTrack { *; }
-keep class com.airhybrid.app.core.MusicClipSelection { *; }

# ZXing QR core
-dontwarn com.google.zxing.**
