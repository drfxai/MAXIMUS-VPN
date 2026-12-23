# R8 rules for the release build (minify + resource shrinking, app/build.gradle.kts).
# Libraries ship their own rules for Compose, AndroidX (Room, WorkManager, Lifecycle, Startup), OkHttp, Retrofit,
# Moshi, Coil, CameraX and coroutines; this file only covers what R8 cannot see: names reached by reflection,
# JNI or class-name strings. scripts/check-r8-keeps.py checks the release APKs for every class kept here.

# Diagnostic reports keep usable stack traces; the R8 mapping of each release is kept with its CI run.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# --- gomobile bindings (app/libs/libXray.aar) -------------------------------------------------------------------
# The Go runtime calls back into Java through JNI by class and method name (go.Seq, go.Universe and the proxy
# classes), and the app reaches libXray only through reflection (XrayEngine.callLibXray, RealDelayProbe and the
# java.lang.reflect.Proxy for libXray.DialerController). Nothing here may be renamed or removed.
-keep class go.** { *; }
-keep interface go.** { *; }
-keep class libXray.** { *; }
-keep interface libXray.** { *; }

# --- JNI ------------------------------------------------------------------------------------------------------
# Native methods are bound by name: Java_com_example_vpn_engine_AmneziaNativeEngine_startNative and friends
# (scripts/amneziawg/android.c). Keep the class and native method names everywhere.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.example.vpn.engine.AmneziaNativeEngine {
    native <methods>;
}

# --- Tor (tor-android + jtorctl) ------------------------------------------------------------------------------
# TorService runs in the ":tor" process and drives tor through JNI (org.torproject.jni); jtorctl is its control port.
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }

# --- JSch (Maximus Manager / Panels SSH) ---------------------------------------------------------------------
# JSch instantiates ciphers, key exchanges, MACs, signatures and compression by class name from its config table
# (JSch.getConfig("aes128-ctr") -> "com.jcraft.jsch.jce.AES128CTR"), including the com.jcraft.jsch.bc.* classes
# backed by BouncyCastle. Keep all of it; R8 keeps the BouncyCastle code those classes reference.
-keep class com.jcraft.jsch.** { *; }
# Optional integrations JSch references but never loads on Android (Windows agents, JNA, Unix sockets, GSSAPI, loggers).
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
# ML-KEM key exchange classes JSch 2.28.9 references and bcprov 1.81 does not have yet; JSch drops that KEX when
# its classes are missing (same behaviour as before minification).
-dontwarn org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
-dontwarn org.bouncycastle.crypto.kems.MLKEMExtractor
-dontwarn org.bouncycastle.crypto.params.MLKEM*
# BouncyCastle's LDAP certificate store (javax.naming) is not on Android and is never used here.
-dontwarn javax.naming.**

# --- SnakeYAML (Mihomo / Clash import) -----------------------------------------------------------------------
# Small and partly reflective; its optional java.beans support does not exist on Android.
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn java.beans.**

# --- App classes reached by name -----------------------------------------------------------------------------
# WorkManager stores worker class names in its database: a renamed worker would orphan work scheduled by the
# previous version, so worker names stay stable across releases.
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
# androidx.startup initializers are listed by name in the merged manifest.
-keep class * implements androidx.startup.Initializer {
    public <init>();
}
# ViewModels created by the default factory (viewModel() without a factory).
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>();
}
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
# Exception names appear in logs, diagnostic reports and some on-screen errors (e.javaClass.simpleName).
-keepnames class com.example.** extends java.lang.Throwable
