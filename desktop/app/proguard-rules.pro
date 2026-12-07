# Release shrinking rules for LimingjieAssistant Windows desktop.
# Obfuscation is disabled in Gradle so crash traces, telemetry class names, and
# Kotlinx Serialization / Compose / JNA names stay 100% identical.

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault,SourceFile,LineNumberTable

-keep class com.landosol.toolbox.desktop.app.MainKt {
    public static void main(java.lang.String[]);
}

# Keep native entry points everywhere.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep enum values()/valueOf() for Kotlinx Serialization and switches.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Room database & KSP generated implementations (loaded reflectively via Class.forName).
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.landosol.toolbox.data.local.**_Impl { *; }

# Bundled SQLite JNI bridge.
-keep class androidx.sqlite.driver.bundled.** { *; }

# ONNX Runtime JNI bridge.
-keep class ai.onnxruntime.** { *; }

# JNA core runtime and only reachable Library/Structure/Callback bindings
# (allowshrinking lets ProGuard strip unreachable jna-platform classes while keeping
# all members/fields of every reachable Win32/Nemu Library or Structure).
-keep class com.sun.jna.* { *; }
-keep class com.sun.jna.ptr.** { *; }
-keep class com.sun.jna.win32.** { *; }
-keep,allowshrinking class * implements com.sun.jna.Library { *; }
-keep,allowshrinking class * implements com.sun.jna.Callback { *; }
-keep,allowshrinking class * extends com.sun.jna.Structure { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
}
-keep,allowshrinking class * extends com.sun.jna.PointerType { *; }
-keep,allowshrinking class * extends com.sun.jna.IntegerType { *; }
-keep,allowshrinking class * extends com.sun.jna.Union { *; }
-keep class com.landosol.toolbox.desktop.device.NemuIpcLibrary { *; }
-keep class com.landosol.toolbox.desktop.platform.DwmApi { *; }
-keep class com.landosol.toolbox.desktop.platform.WorkerProcessContainment** { *; }

# Coroutines Swing MainDispatcherFactory loaded via ServiceLoader.
-keep class kotlinx.coroutines.swing.SwingDispatcherFactory { *; }

# Suppress optional platform/module references not present in minimal Windows x64 runtime.
-dontwarn android.**
-dontwarn dalvik.**
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn java.lang.instrument.**
-dontwarn java.lang.management.**
-dontwarn java.net.http.**
-dontwarn java.sql.**
-dontwarn javax.naming.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn org.codehaus.mojo.**
-dontwarn org.jetbrains.annotations.**
-dontwarn com.google.errorprone.**
-dontwarn com.sun.jna.**
-dontwarn sun.misc.**
-dontwarn sun.awt.**
-dontwarn com.apple.**
-dontwarn okhttp3.internal.platform.**
-dontwarn okio.**
-dontwarn androidx.room.**
-dontwarn androidx.compose.**
-dontwarn ai.onnxruntime.**
-dontwarn com.android.apksig.**
-dontnote **
