# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# WorkManager instantiates workers by class name.
-keep class * extends androidx.work.ListenableWorker { *; }

# Keep line numbers so release crash reports are readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# El APK de release solo debe emitir errores y avisos: quita Log.d/Log.i.
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** i(...);
}

# JNA accede por reflexión nativa al campo `peer` de Pointer y a los métodos
# registrados de la librería; R8 no puede renombrarlos ni quitarlos.
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** {
    native <methods>;
}
-dontwarn com.sun.jna.**

# Las bindings UniFFI generadas registran sus métodos externos por nombre.
-keep class com.hitomatito.redmagicooler.thermalcore.** { *; }
