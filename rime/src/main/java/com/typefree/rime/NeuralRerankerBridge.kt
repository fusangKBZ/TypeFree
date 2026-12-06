package com.typefree.rime

import java.nio.charset.StandardCharsets

data class NeuralBeamCandidate(
    val text: String,
    val meanScore: Float
)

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

    fun lastLoadError(): String {
        if (!isNativeAvailable) return ""
        return runCatching {
            String(nativeGetLastLoadErrorUtf8(), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    /**
     * Non-blocking batch scoring for candidate sentences given [precedingContext].
     * Returns an empty [FloatArray] when no model is loaded, native libs are absent (JVM tests),
     * or the native model lock is busy.
     */
    fun scoreCandidates(
        precedingContext: String,
        candidates: List<String>,
        exactLogZ: Boolean = false
    ): FloatArray {
        if (candidates.isEmpty() || !isNativeAvailable) return FloatArray(0)
        val ctxBytes = precedingContext.toByteArray(StandardCharsets.UTF_8)
        val candBytes = Array(candidates.size) { i ->
            candidates[i].toByteArray(StandardCharsets.UTF_8)
        }
        return runCatching {
            nativeScoreCandidatesUtf8(ctxBytes, candBytes, exactLogZ)
        }.getOrDefault(FloatArray(0))
    }

    /**
     * Non-blocking incremental character-level beam search over per-syllable candidate char lists
     * (e.g. 14-key Xiaohe Shuangpin slots). Reuses prefix & per-level KV-cache across keystrokes.
     */
    fun beamDecodeSlots(
        precedingContext: String,
        slotCharLists: List<String>,
        earlyBeam: Int = DEFAULT_EARLY_BEAM,
        lateBeam: Int = DEFAULT_LATE_BEAM,
        earlySteps: Int = DEFAULT_EARLY_STEPS,
        topK: Int = DEFAULT_TOP_K,
        slotPriors: List<FloatArray>? = null,
        bridgeWords: List<String>? = null
    ): List<NeuralBeamCandidate> {
        if (slotCharLists.isEmpty() || !isNativeAvailable) return emptyList()
        val ctxBytes = precedingContext.toByteArray(StandardCharsets.UTF_8)
        val slotBytes = Array(slotCharLists.size) { i ->
            slotCharLists[i].toByteArray(StandardCharsets.UTF_8)
        }
        val priorsArr = if (slotPriors != null && slotPriors.size == slotCharLists.size) {
            Array(slotPriors.size) { i -> slotPriors[i] }
        } else {
            null
        }
        val bridgeBytes = if (bridgeWords != null && bridgeWords.size == slotCharLists.size) {
            Array(bridgeWords.size) { i -> bridgeWords[i].toByteArray(StandardCharsets.UTF_8) }
        } else {
            null
        }
        val rawRows = runCatching {
            nativeBeamDecodeSlotsUtf8(
                ctxBytes,
                slotBytes,
                priorsArr,
                bridgeBytes,
                earlyBeam,
                lateBeam,
                earlySteps,
                topK
            )
        }.getOrNull() ?: return emptyList()

        val out = ArrayList<NeuralBeamCandidate>(rawRows.size)
        for (rowBytes in rawRows) {
            val row = String(rowBytes, StandardCharsets.UTF_8)
            val tab = row.lastIndexOf('\t')
            if (tab <= 0 || tab + 1 >= row.length) continue
            val text = row.substring(0, tab)
            val score = row.substring(tab + 1).toFloatOrNull() ?: continue
            if (score.isFinite()) {
                out.add(NeuralBeamCandidate(text = text, meanScore = score))
            }
        }
        return out
    }

    fun clearBeamCache() {
        if (!isNativeAvailable) return
        runCatching { nativeClearBeamCache() }
    }

    const val DEFAULT_EARLY_BEAM: Int = 20
    const val DEFAULT_LATE_BEAM: Int = 16
    const val DEFAULT_EARLY_STEPS: Int = 3
    const val DEFAULT_TOP_K: Int = 6

    private external fun nativeLoadModel(pathUtf8: ByteArray): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeGetLastLoadErrorUtf8(): ByteArray
    private external fun nativeScoreCandidatesUtf8(
        contextUtf8: ByteArray,
        candidatesUtf8: Array<ByteArray>,
        exactLogZ: Boolean
    ): FloatArray
    private external fun nativeBeamDecodeSlotsUtf8(
        contextUtf8: ByteArray,
        slotCharsUtf8: Array<ByteArray>,
        slotPriors: Array<FloatArray>?,
        bridgeWordsUtf8: Array<ByteArray>?,
        earlyBeam: Int,
        lateBeam: Int,
        earlySteps: Int,
        topK: Int
    ): Array<ByteArray>
    private external fun nativeClearBeamCache()
}
