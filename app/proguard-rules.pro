# ==============================================================================
# YaMusic ProGuard / R8 Release Rules (R8 Full Mode, AGP 9.x)
# ==============================================================================

# General Attributes (deduplicated)
-keepattributes *Annotation*, Signature, Exceptions, InnerClasses, EnclosingMethod, SourceFile, LineNumberTable

# ------------------------------------------------------------------------------
# 1. Strip Verbose / Debug Logging in Release (keep Log.i/w/e telemetry)
# ------------------------------------------------------------------------------
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}

# ------------------------------------------------------------------------------
# 2. KotlinX Serialization
# ------------------------------------------------------------------------------
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keep,allowobfuscation,allowshrinking class * {
    Companion companion;
}
-keepclassmembers class * extends kotlinx.serialization.internal.GeneratedSerializer {
    <fields>;
    <methods>;
}
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers enum * {
    @kotlinx.serialization.SerialName <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep DTOs, Domain Models and Updater payloads
-keep class com.korenskoy.yandexmusic.data.dto.** { *; }
-keep class com.korenskoy.yandexmusic.data.updater.** { *; }
-keep class com.korenskoy.yandexmusic.domain.model.** { *; }

# Explicitly keep @Serializable models persisted outside data.dto / domain.model
-keep class com.korenskoy.yandexmusic.data.ai.AiMarks$Entry { *; }
-keep class com.korenskoy.yandexmusic.data.ai.AiMarks$Entry$** { *; }
-keep class com.korenskoy.yandexmusic.data.ai.AiMarks$Store { *; }
-keep class com.korenskoy.yandexmusic.data.ai.AiMarks$Store$** { *; }
-keep class com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot { *; }
-keep class com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot$** { *; }
-keep class com.korenskoy.yandexmusic.data.download.OfflineCollection { *; }
-keep class com.korenskoy.yandexmusic.data.download.OfflineCollection$** { *; }
-keep class com.korenskoy.yandexmusic.data.local.LocalFolderScan$Tags { *; }
-keep class com.korenskoy.yandexmusic.data.local.LocalFolderScan$Tags$** { *; }
-keep class com.korenskoy.yandexmusic.data.local.LocalFolderScan$TagCache { *; }
-keep class com.korenskoy.yandexmusic.data.local.LocalFolderScan$TagCache$** { *; }
-keep class com.korenskoy.yandexmusic.data.player.AppEqualizer$Preset { *; }
-keep class com.korenskoy.yandexmusic.data.player.AppEqualizer$Preset$** { *; }
-keep class com.korenskoy.yandexmusic.data.player.AppEqualizer$Saved { *; }
-keep class com.korenskoy.yandexmusic.data.player.AppEqualizer$Saved$** { *; }
-keep class com.korenskoy.yandexmusic.data.reserve.ReserveEntry { *; }
-keep class com.korenskoy.yandexmusic.data.reserve.ReserveEntry$** { *; }

# ------------------------------------------------------------------------------
# 3. Hilt, Retrofit, Coroutines (Media3, OkHttp, Coil 3, Room, WorkManager,
#    Glance, Palette, DataStore and Security Crypto ship consumer rules)
# ------------------------------------------------------------------------------
-keep class * extends dagger.hilt.internal.GeneratedComponent { *; }
-keep class * implements dagger.hilt.internal.GeneratedComponent { *; }
-keepclassmembers class * {
    @javax.inject.Inject <init>(...);
    @dagger.Provides <methods>;
}
-keepclasseswithmembers interface * {
    @retrofit2.http.* <methods>;
}
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler { *; }
-dontwarn javax.annotation.**
-dontwarn kotlin.Unit
