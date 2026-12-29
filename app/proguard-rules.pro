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

# sherpa-onnx JNI bindings (keep classes, constructors, fields, and native methods for JNI/reflection)
-dontwarn com.k2fsa.sherpa.onnx.**
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclassmembers class com.k2fsa.sherpa.onnx.** {
    public <init>(...);
    native <methods>;
    *;
}
-keepclasseswithmembernames class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# TinyASR JNI bridge (keep classes, constructors, native methods, and callback interface)
-keep class com.example.engine.voicejournal.tinyasr.TinyAsrNativeBridge { *; }
-keepclassmembers class com.example.engine.voicejournal.tinyasr.TinyAsrNativeBridge {
    public <init>(...);
    native <methods>;
    *;
}
-keepclasseswithmembernames class com.example.engine.voicejournal.tinyasr.TinyAsrNativeBridge {
    native <methods>;
}
-keep interface com.example.engine.voicejournal.tinyasr.TinyAsrProgressCallback { *; }
-keep class * implements com.example.engine.voicejournal.tinyasr.TinyAsrProgressCallback {
    public void onProgress(float, java.lang.String);
}

