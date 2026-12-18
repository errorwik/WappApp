# Keep rules for Wapp release builds (Gson DTOs, Firebase, Room)
-keepattributes Signature
-keepattributes *Annotation*

# Preserve BackupManager JSON snapshot models from obfuscation
-keep class com.example.wapp.data.backup.BackupManager$* { *; }
-keep class com.example.wapp.TransactionRecord { *; }
-keep class com.example.wapp.CustomUssd { *; }
-keep class com.example.wapp.Step { *; }
-keep class com.example.wapp.StepType { *; }
-keep class com.example.wapp.TransactionStatus { *; }

# Keep Firestore serialized entities & error payload models
-keep class com.example.wapp.data.remote.** { *; }
