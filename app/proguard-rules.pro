# AM Air sms R8 / ProGuard rules

# Preserve Kotlin metadata for coroutines and inline/suspend safety
-keepattributes Signature,InnerClasses,EnclosingMethod,AnnotationDefault
-keepattributes SourceFile,LineNumberTable

# Keep app data models and enums referenced by name or JSON serialization
-keep class com.airhybrid.app.core.RouteMode { *; }
-keep class com.airhybrid.app.core.PacketType { *; }
-keep class com.airhybrid.app.core.MessageStatus { *; }
-keep class com.airhybrid.app.core.AppTheme { *; }
-keep class com.airhybrid.app.core.HybridPacket { *; }
-keep class com.airhybrid.app.core.Peer { *; }
-keep class com.airhybrid.app.core.ChatMessage { *; }
-keep class com.airhybrid.app.core.CallLogEntry { *; }
-keep class com.airhybrid.app.core.FriendRequestEntry { *; }
-keep class com.airhybrid.app.core.RequestPrivacy { *; }
-keep class com.airhybrid.app.core.MessageRequestEntry { *; }
-keep class com.airhybrid.app.core.UserSocialProfile { *; }
-keep class com.airhybrid.app.core.CommunityMessage { *; }
-keep class com.airhybrid.app.core.CommunitySubRoom { *; }
-keep class com.airhybrid.app.core.CommunityHubType { *; }
-keep class com.airhybrid.app.core.ChannelCategory { *; }
-keep class com.airhybrid.app.core.ChannelKind { *; }
-keep class com.airhybrid.app.core.CommunityChannel { *; }
-keep class com.airhybrid.app.core.CommunityHubItem { *; }
-keep class com.airhybrid.app.core.ChannelPost { *; }
-keep class com.airhybrid.app.core.VoiceRoomParticipant { *; }
-keep class com.airhybrid.app.core.CommunityHubRepository** { *; }
-keep class com.airhybrid.app.core.CommunityVoiceEngine** { *; }
-keep class com.airhybrid.app.core.OtpResult { *; }
-keep class com.airhybrid.app.core.ReleaseInfo { *; }
-keep class com.airhybrid.app.core.NoteEntry { *; }
-keep class com.airhybrid.app.core.StoryEntry { *; }
-keep class com.airhybrid.app.core.DiscoverUser { *; }
-keep class com.airhybrid.app.core.VerifiedPlan { *; }
-keep class com.airhybrid.app.core.VerifiedGrant { *; }
-keep class com.airhybrid.app.core.StaffRole { *; }
-keep class com.airhybrid.app.core.EnforcementAction { *; }
-keep class com.airhybrid.app.core.AccountEnforcement { *; }
-keep class com.airhybrid.app.core.ModerationReport { *; }
-keep class com.airhybrid.app.core.OnlineTrack { *; }
-keep class com.airhybrid.app.core.MusicClipSelection { *; }
-keep class com.airhybrid.app.core.DriveOpResult** { *; }

# Keep Android entry points & managers
-keep public class com.airhybrid.app.MainActivity { *; }
-keep public class com.airhybrid.app.CallActivity { *; }
-keep public class com.airhybrid.app.PhotoViewerActivity { *; }
-keep public class com.airhybrid.app.StoryViewerActivity { *; }
-keep public class com.airhybrid.app.StoryComposerActivity { *; }
-keep public class com.airhybrid.app.NoteComposerActivity { *; }
-keep public class com.airhybrid.app.CommunityActivity { *; }
-keep public class com.airhybrid.app.AdminDashboardActivity { *; }
-keep public class com.airhybrid.app.ChatBackupActivity { *; }
-keep public class com.airhybrid.app.UserProfileActivity { *; }
-keep public class com.airhybrid.app.VoiceRoomActivity { *; }
-keep public class com.airhybrid.app.StrangerChatActivity { *; }
-keep public class com.airhybrid.app.service.RelayService { *; }
-keep public class com.airhybrid.app.service.BootReceiver { *; }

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

# Auth, Google Drive appDataFolder & Native Mesh Relay
-dontwarn com.google.android.gms.**
-dontwarn androidx.cardview.**
-keep class com.airhybrid.app.transports.MeshRelayManager** { *; }
-keep class com.google.android.gms.auth.** { *; }
-keep class com.google.android.gms.common.api.** { *; }

# ZXing QR core
-dontwarn com.google.zxing.**

-keep class com.airhybrid.app.ui.VerifiedBadgeHelper** { *; }
-keep class com.airhybrid.app.ui.InviteFriendSheetHelper** { *; }
-keep class com.airhybrid.app.core.CloudflareTurnProvider** { *; }
-keep class com.airhybrid.app.core.SecurityGuard** { *; }
-keep class com.airhybrid.app.core.FirebaseSyncManager** { *; }
-keep class com.airhybrid.app.core.StrangerMatchEngine** { *; }
-keep class com.airhybrid.app.service.AmAirFcmService { *; }
-keep class org.webrtc.** { *; }
-keepclassmembers class org.webrtc.** { *; }
-keep class org.json.** { *; }
-dontwarn org.webrtc.**
-dontwarn com.google.firebase.**
