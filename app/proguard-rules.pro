# Keep generic signatures, annotations, and inner classes for Gson & Compose reflection
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# ---------------------------------------------------------------------------
# Gson Serialization Models (AppSettings, History, Stats, Backup, Registry, Updater)
# ---------------------------------------------------------------------------
-keep class com.typefree.ime.data.** { *; }
-keep class com.typefree.core.offline.** { *; }
-keep class com.typefree.ime.localai.PersistedRegistryFile { *; }
-keep class com.typefree.ime.localai.PersistedRegistryFile$** { *; }
-keep class com.typefree.ime.network.GitHubReleaseDto { *; }
-keep class com.typefree.ime.network.GitHubAssetDto { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# ---------------------------------------------------------------------------
# Native JNI Bridges (Rime, Sherpa-ONNX offline ASR, llama.cpp offline SLM)
# ---------------------------------------------------------------------------
-keep class com.typefree.rime.RimeBridge { *; }
-keep class com.typefree.rime.NeuralRerankerBridge { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.typefree.pro.localai.** { *; }

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ---------------------------------------------------------------------------
# AIDL, Parcelables, Services & WorkManager
# ---------------------------------------------------------------------------
-keep class com.typefree.ime.localai.ILocalAiService { *; }
-keep class com.typefree.ime.localai.ILocalAiService$** { *; }
-keep class com.typefree.ime.localai.IAsrCallback { *; }
-keep class com.typefree.ime.localai.IAsrCallback$** { *; }
-keep class com.typefree.ime.localai.ITokenCallback { *; }
-keep class com.typefree.ime.localai.ITokenCallback$** { *; }
-keep class com.typefree.ime.localai.AsrParams { *; }
-keep class com.typefree.ime.localai.GenRequest { *; }
-keep class com.typefree.ime.localai.RuntimeMetrics { *; }
-keep class com.typefree.ime.localai.ModelDownloadWorker { *; }
-keep class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# ---------------------------------------------------------------------------
# OkHttp / Commons Compress / Coroutines safety
# ---------------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.**
-dontwarn com.google.errorprone.annotations.**
