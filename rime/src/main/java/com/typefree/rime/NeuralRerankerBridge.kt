package com.typefree.rime

import java.nio.charset.StandardCharsets

/**
 * Process-wide Kotlin JNI facade for the zero-dependency C++17 + ARM64 NEON
 * `chinese-ime-lm` safetensors neural sentence reranker compiled inside `librime_jni`.
 *
 * Uses a dedicated native mutex with `try_to_lock` on the keystroke scoring path so
 * model loading/unloading never blocks typing or competes with `librime`'s `g_mutex`.
 */
object NeuralRerankerBridge {

    @Volatile
    private var loadedModelPath: String? = null

    val isNativeAvailable: Boolean
        get() = RimeBridge.isNativeLibraryReady

    fun loadModel(filePath: String): Boolean {
        if (filePath.isBlank() || !isNativeAvailable) return false
        val ok = runCatching {
            nativeLoadModel(filePath.toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault(false)
        loadedModelPath = if (ok) filePath else null
        return ok
    }

    fun unloadModel() {
        loadedModelPath = null
        if (!isNativeAvailable) return
        runCatching { nativeUnloadModel() }
    }

    fun isLoaded(): Boolean {
        if (!isNativeAvailable) return false
        return runCatching { nativeIsLoaded() }.getOrDefault(false)
    }

    fun currentLoadedModelPath(): String? = if (isLoaded()) loadedModelPath else null

    /**
     * Non-blocking batch scoring for candidate sentences given [precedingContext].
     * Returns an empty [FloatArray] when no model is loaded, native libs are absent (JVM tests),
     * or the native model lock is busy.
     */
    fun scoreCandidates(precedingContext: String, candidates: List<String>): FloatArray {
        if (candidates.isEmpty() || !isNativeAvailable) return FloatArray(0)
        val ctxBytes = precedingContext.toByteArray(StandardCharsets.UTF_8)
        val candBytes = Array(candidates.size) { i ->
            candidates[i].toByteArray(StandardCharsets.UTF_8)
        }
        return runCatching {
            nativeScoreCandidatesUtf8(ctxBytes, candBytes)
        }.getOrDefault(FloatArray(0))
    }

    private external fun nativeLoadModel(pathUtf8: ByteArray): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeScoreCandidatesUtf8(
        contextUtf8: ByteArray,
        candidatesUtf8: Array<ByteArray>
    ): FloatArray
}
