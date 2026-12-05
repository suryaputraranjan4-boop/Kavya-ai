# Networking & crypto compatibility warnings
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn okhttp3.**
-dontwarn retrofit2.**

# Kotlinx Serialization (scoped to @Serializable types and generated serializers only)
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keep @kotlinx.serialization.Serializable class com.example.** {
    *;
}
-keepclassmembers @kotlinx.serialization.Serializable class com.example.** {
    *** Companion;
}
-keepclasseswithmembers @kotlinx.serialization.Serializable class com.example.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# JNI native bridge methods and DTOs returned from native code
-keep class com.example.ai.offline.LlamaCppEngine { *; }
-keep class com.example.ai.offline.LlamaCppEngine$* { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# WebView JavascriptInterface bridges
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keep class com.example.vision.VisionJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Room Database entities, DAOs, and generated implementations
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-dontwarn androidx.room.paging.**

# On-device ML runtimes (keep JNI/public entry points without retaining dead internal classes)
-keep class ai.onnxruntime.OrtEnvironment { *; }
-keep class ai.onnxruntime.OrtSession { *; }
-keep class ai.onnxruntime.OrtSession$* { *; }
-keep class ai.onnxruntime.OnnxTensor { *; }
-keep class ai.onnxruntime.OnnxValue { *; }
-keep class ai.onnxruntime.TensorInfo { *; }
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.mediapipe.tasks.** { *; }
-keep class com.google.mlkit.vision.text.** { *; }

# Preserve source file & line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
