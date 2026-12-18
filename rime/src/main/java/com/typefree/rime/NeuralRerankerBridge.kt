package com.typefree.rime

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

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

    private const val BMP_VOCAB_MASK_BYTES: Int = 8192

    private val lifecycleLock = Any()
    private val prefixReuseLock = Any()
    private val modelGenerationRef = AtomicLong(0L)

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var bmpVocabMask: ByteArray? = null

    @Volatile
    var flypy14PrefixReuseEnabled: Boolean = true
        private set

    @Volatile
    private var flypy14Active: Boolean = false

    @Volatile
    private var lastSyncedNativePrefixReuse: Boolean? = null

    /**
     * Monotonic seqlock-style generation counter for model lifecycle transitions:
     * - Even values denote a stable model state.
     * - Odd values denote an in-flight [loadModel] or [unloadModel] transition.
     * Incremented before and after every lifecycle operation so same-path reloads,
     * weight switches, load failures, and unloads are all detectable without locking.
     */
    val modelGeneration: Long
        get() = modelGenerationRef.get()

    val isNativeAvailable: Boolean
        get() = RimeBridge.isNativeLibraryReady

    fun loadModel(filePath: String): Boolean {
        if (filePath.isBlank() || !isNativeAvailable) return false
        synchronized(lifecycleLock) {
            modelGenerationRef.incrementAndGet()
            return try {
                loadedModelPath = null
                bmpVocabMask = null
                ensureNativePrefixReuseSynced()
                val ok = runCatching {
                    nativeLoadModel(filePath.toByteArray(StandardCharsets.UTF_8))
                }.getOrDefault(false)
                if (ok) {
                    val mask = runCatching { nativeGetBmpVocabMask() }.getOrNull()
                    bmpVocabMask = if (mask != null && mask.size == BMP_VOCAB_MASK_BYTES) mask else null
                    loadedModelPath = filePath
                } else {
                    bmpVocabMask = null
                    loadedModelPath = null
                }
                ok
            } finally {
                modelGenerationRef.incrementAndGet()
            }
        }
    }

    fun unloadModel() {
        synchronized(lifecycleLock) {
            modelGenerationRef.incrementAndGet()
            try {
                loadedModelPath = null
                bmpVocabMask = null
                if (isNativeAvailable) {
                    runCatching { nativeUnloadModel() }
                }
            } finally {
                modelGenerationRef.incrementAndGet()
            }
        }
    }

    fun isLoaded(): Boolean {
        if (!isNativeAvailable) return false
        val genBefore = modelGenerationRef.get()
        if ((genBefore and 1L) != 0L) return false
        val loaded = runCatching { nativeIsLoaded() }.getOrDefault(false)
        if (!loaded) return false
        return modelGenerationRef.get() == genBefore
    }

    fun currentLoadedModelPath(): String? {
        if (!isNativeAvailable) return null
        val genBefore = modelGenerationRef.get()
        if ((genBefore and 1L) != 0L) return null
        val path = loadedModelPath ?: return null
        val loaded = runCatching { nativeIsLoaded() }.getOrDefault(false)
        if (!loaded) return null
        return if (modelGenerationRef.get() == genBefore) path else null
    }

    fun lastLoadError(): String {
        if (!isNativeAvailable) return ""
        return runCatching {
            String(nativeGetLastLoadErrorUtf8(), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    /**
     * O(1) lock-free, zero-JNI lookup for whether a BMP character exists in the currently loaded
     * neural reranker vocabulary.
     *
     * Returns `null` when no model is loaded, a load/unload transition is in flight or occurred
     * concurrently, or the cached bitmap is absent/invalid; `true` if known; `false` if OOV.
     */
    fun isKnownBmpChar(ch: Char): Boolean? {
        val genBefore = modelGenerationRef.get()
        if ((genBefore and 1L) != 0L) return null
        if (loadedModelPath == null) return null
        val mask = bmpVocabMask ?: return null
        if (mask.size != BMP_VOCAB_MASK_BYTES) return null
        val code = ch.code
        val known = ((mask[code ushr 3].toInt() and 0xFF) and (1 shl (code and 7))) != 0
        return if (modelGenerationRef.get() == genBefore) known else null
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
        val genBefore = modelGenerationRef.get()
        if ((genBefore and 1L) != 0L) return FloatArray(0)
        ensureNativePrefixReuseSynced()
        val ctxBytes = precedingContext.toByteArray(StandardCharsets.UTF_8)
        val candBytes = Array(candidates.size) { i ->
            candidates[i].toByteArray(StandardCharsets.UTF_8)
        }
        val scores = runCatching {
            nativeScoreCandidatesUtf8(ctxBytes, candBytes, exactLogZ)
        }.getOrDefault(FloatArray(0))
        if (scores.isEmpty() || modelGenerationRef.get() != genBefore) return FloatArray(0)
        return scores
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
        val genBefore = modelGenerationRef.get()
        if ((genBefore and 1L) != 0L) return emptyList()
        ensureNativePrefixReuseSynced()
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
        if (rawRows.isEmpty() || modelGenerationRef.get() != genBefore) return emptyList()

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

    /**
     * In-process rollback switch for native changing-context common-prefix KV reuse.
     * Applies across all input schemes (14-key, 26-key double-pinyin, full pinyin, and T9).
     */
    fun setFlypy14PrefixReuse(value: Boolean) {
        synchronized(prefixReuseLock) {
            flypy14PrefixReuseEnabled = value
            syncNativePrefixReuseLocked()
        }
    }

    /**
     * Retained for caller compatibility. Native changing-context common-prefix KV reuse is
     * enabled for all schemes whenever [flypy14PrefixReuseEnabled] is true.
     */
    fun setFlypy14Active(active: Boolean) {
        synchronized(prefixReuseLock) {
            flypy14Active = active
            syncNativePrefixReuseLocked()
        }
    }

    private fun ensureNativePrefixReuseSynced() {
        if (!isNativeAvailable) return
        val effective = flypy14PrefixReuseEnabled
        if (lastSyncedNativePrefixReuse == effective) return
        synchronized(prefixReuseLock) {
            syncNativePrefixReuseLocked()
        }
    }

    private fun syncNativePrefixReuseLocked() {
        val effective = flypy14PrefixReuseEnabled
        if (!isNativeAvailable) {
            lastSyncedNativePrefixReuse = null
            return
        }
        if (lastSyncedNativePrefixReuse == effective) return
        val synced = runCatching {
            nativeSetPrefixReuseEnabled(effective)
            true
        }.getOrDefault(false)
        if (synced) {
            lastSyncedNativePrefixReuse = effective
        }
    }

    fun clearBeamCache() {
        if (!isNativeAvailable) return
        runCatching { nativeClearBeamCache() }
    }

    /**
     * Non-blocking signal from the input foreground to abort any in-flight native neural work
     * and optionally clear cached prefix/KV state for privacy isolation.
     * Always forwards to native atomics even during model load/unload transitions so active
     * inference aborts promptly and privacy clears are never dropped.
     */
    fun cancelPending(clearPrefix: Boolean = false) {
        if (!isNativeAvailable) return
        runCatching { nativeCancelPending(clearPrefix) }
    }

    const val DEFAULT_EARLY_BEAM: Int = 20
    const val DEFAULT_LATE_BEAM: Int = 16
    const val DEFAULT_EARLY_STEPS: Int = 3
    const val DEFAULT_TOP_K: Int = 6

    private external fun nativeLoadModel(pathUtf8: ByteArray): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeGetBmpVocabMask(): ByteArray?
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
    private external fun nativeCancelPending(clearPrefix: Boolean)
    private external fun nativeSetPrefixReuseEnabled(enabled: Boolean)
}
