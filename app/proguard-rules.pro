# Keep SQLCipher native bridge
-keep class net.zetetic.database.** { *; }

# libsignal's JNI looks classes and methods up by name. The AAR ships no consumer rules.
-keep class org.signal.libsignal.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# iMessage JNI. The .so exports Java_com_sidephone_aviary_imessage_ImessageNative_*.
-keep class com.sidephone.aviary.imessage.ImessageNative { *; }
-keep class com.sidephone.aviary.imessage.RelayVersions { *; }
-keep class com.sidephone.aviary.imessage.RelayVersions$Companion { *; }

# OkHttp / Okio. Reflective platform selection and bridge interceptors.
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# kotlinx.coroutines looks up MainDispatcherFactory and exception handlers by service name.
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

# JSON models. Room stores enum names, and Instagram login models are plain Kotlin types
# read back from org.json. Obfuscating either breaks an adb install -r over existing data.
-keep class org.json.** { *; }
-keep class com.sidephone.aviary.data.** { *; }
-keep class com.sidephone.aviary.transport.instagram.InstagramLogin { *; }
-keep class com.sidephone.aviary.transport.instagram.InstagramLogin$* { *; }
-keep class com.sidephone.aviary.transport.instagram.InstagramAccount { *; }
-keep class com.sidephone.aviary.transport.instagram.InstagramDevice { *; }
-keep class com.sidephone.aviary.transport.signal.SignalAccount { *; }
-keep class com.sidephone.aviary.transport.signal.IdentityKeys { *; }
-keep class com.sidephone.aviary.transport.signal.UploadKey { *; }
-keep class com.sidephone.aviary.transport.signal.SignalKeys { *; }
-keep class com.sidephone.aviary.transport.signal.SignalKeys$* { *; }

# Room loads <Database>_Impl and entity constructors by reflection.
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }
-keep class com.sidephone.aviary.data.AviaryDatabase_Impl { *; }

# WorkManager stores the worker class name.
-keep class com.sidephone.aviary.transport.WatchdogWorker { *; }

# Tink (EncryptedSharedPreferences) and BouncyCastle (Instagram password seal).
-keep class com.google.crypto.tink.** { *; }
-keep class androidx.security.crypto.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn com.google.crypto.tink.**

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

# Strip verbose and debug logs in release builds; keep i/w/e.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
