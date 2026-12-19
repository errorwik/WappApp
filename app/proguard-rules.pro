# Keep rules for Wapp release builds (Gson DTOs, Firebase, Room)
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# Preserve BackupManager JSON snapshot models from obfuscation
-keep class com.example.wapp.data.backup.BackupManager$* { *; }
-keep class com.example.wapp.data.local.RecentNumberEntry { *; }
-keep class com.example.wapp.data.local.entity.** { *; }
-keep class com.example.wapp.data.local.SyncState { *; }
-keep class com.example.wapp.TransactionRecord { *; }
-keep class com.example.wapp.CustomUssd { *; }
-keep class com.example.wapp.Step { *; }
-keep class com.example.wapp.StepType { *; }
-keep class com.example.wapp.TransactionStatus { *; }

# Keep Firestore, Google Drive DTOs & error payload models
-keep class com.example.wapp.data.remote.** { *; }

# Keep Room database implementations
-keep class * extends androidx.room.RoomDatabase { *; }

# Preserve enum values/valueOf
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Strip verbose and debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}
