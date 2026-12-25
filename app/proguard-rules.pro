# KothaPad ProGuard & R8 Configuration

-keepattributes SourceFile,LineNumberTable
-keepattributes *Annotation*

# Room Database entities and DAOs
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }

# Data models
-keep class com.example.data.model.** { *; }

# Coroutines & Flow
-dontwarn kotlinx.coroutines.**
-keep class kotlinx.coroutines.** { *; }

# sherpa-onnx JNI bindings (keep native methods and config fields for reflection/JNI)
-dontwarn com.k2fsa.sherpa.onnx.**
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Pluggable Qwen3-ASR native backend contract
-keep interface com.example.engine.voicejournal.qwen.Qwen3RuntimeBackend { *; }
-keep class com.example.engine.voicejournal.qwen.Qwen3InferenceConfig { *; }
-keep class * implements com.example.engine.voicejournal.qwen.Qwen3RuntimeBackend { *; }
