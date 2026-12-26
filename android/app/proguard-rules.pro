# Keep JNI bridge & native callbacks
-keep class com.sergplayer.lite.CoreBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Media3 / NextLib FFmpeg decoder JNI
-keep class io.github.anilbeesetti.nextlib.** { *; }
-keep class androidx.media3.decoder.** { *; }
-keep class androidx.media3.extractor.** { *; }
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn okio.**
