package com.typefree.imecore

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class V2Candidate(
    val text: String,
    val reading: String,
    val score: Float,
    val wordLogProb: Float,
    val neuralLogProb: Float,
    val flags: Int,
    val consumedKeys: Int
) {
    companion object {
        const val FLAG_WORD: Int = 1
        const val FLAG_SENTENCE: Int = 2
        const val FLAG_CHAR: Int = 4
        const val FLAG_USER: Int = 8
        const val FLAG_HOTWORD: Int = 16
        const val FLAG_MIXED_EN: Int = 32
        const val FLAG_CACHE_BOOST: Int = 64
        const val FLAG_FUZZY: Int = 128
    }
}

data class V2SpatialKey(
    val keyChar: Char,
    val altKey1: Char = '\u0000',
    val altPenalty1: Float = 0f,
    val altKey2: Char = '\u0000',
    val altPenalty2: Float = 0f
)

data class V2DecodeRequest(
    val rawCode: String,
    val lockedPrefixPinyin: String = "",
    val precedingContext: String = "",
    val afterContext: String = "",
    val appDomainId: Int = 0,
    val maxCandidates: Int = 40,
    val fuzzyMask: Int = 0,
    val enableSpatial: Boolean = false,
    val incognito: Boolean = false,
    val spatialKeys: List<V2SpatialKey> = emptyList()
)

/**
 * Process-wide Kotlin JNI facade for the standalone zero-Rime C++17 native engine
 * (`libtypeneo_v2.so`):
 * - Three-layer zero-copy mmap TDAT2 lexicon (Layer-0 base + Layer-1 delta shards + Layer-2 user trie)
 * - Synchronous `<3ms` Pass-1 word-char hybrid lattice + reverse A* potential cache
 * - ARMv8.2 Dual-Q8 SDOT + persistent thread-pool NeuralCoreV2 (`chinese-ime-lm` v2 & `typeneo-lm-v3`)
 * - Zero-Rime NativeOpenCC & NativePunctuator
 *
 * Safe in JVM unit tests when native libraries are absent (`isNativeLoaded() == false`).
 */
object TypeNeoV2Bridge {

    const val FLAG_WORD: Int = V2Candidate.FLAG_WORD
    const val FLAG_SENTENCE: Int = V2Candidate.FLAG_SENTENCE
    const val FLAG_CHAR: Int = V2Candidate.FLAG_CHAR
    const val FLAG_USER: Int = V2Candidate.FLAG_USER
    const val FLAG_HOTWORD: Int = V2Candidate.FLAG_HOTWORD
    const val FLAG_MIXED_EN: Int = V2Candidate.FLAG_MIXED_EN
    const val FLAG_CACHE_BOOST: Int = V2Candidate.FLAG_CACHE_BOOST
    const val FLAG_FUZZY: Int = V2Candidate.FLAG_FUZZY

    @Volatile
    private var nativeReady: Boolean = false

    @Volatile
    private var loadFailureReason: String = ""

    init {
        try {
            System.loadLibrary("typeneo_v2")
            nativeReady = true
        } catch (t: Throwable) {
            nativeReady = false
            loadFailureReason = t.message ?: t.javaClass.simpleName
        }
    }

    fun isNativeLoaded(): Boolean = nativeReady

    fun initBaseLexicon(baseTdatPath: String): Boolean {
        if (!nativeReady || baseTdatPath.isBlank()) return false
        return runCatching {
            nativeInitBaseLexicon(baseTdatPath.toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault(false)
    }

    fun mountDeltaShard(shardId: String, deltaTdatPath: String): Boolean {
        if (!nativeReady || shardId.isBlank() || deltaTdatPath.isBlank()) return false
        return runCatching {
            nativeMountDeltaShard(
                shardId.toByteArray(StandardCharsets.UTF_8),
                deltaTdatPath.toByteArray(StandardCharsets.UTF_8)
            )
        }.getOrDefault(false)
    }

    fun unmountDeltaShard(shardId: String): Boolean {
        if (!nativeReady || shardId.isBlank()) return false
        return runCatching {
            nativeUnmountDeltaShard(shardId.toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault(false)
    }

    fun upsertUserEntry(
        canonicalPinyin: String,
        text: String,
        logBoost: Float,
        flags: Int
    ): Boolean {
        if (!nativeReady || text.isBlank()) return false
        return runCatching {
            nativeUpsertUserEntry(
                canonicalPinyin.toByteArray(StandardCharsets.UTF_8),
                text.toByteArray(StandardCharsets.UTF_8),
                logBoost,
                flags
            )
        }.getOrDefault(false)
    }

    fun deleteUserEntry(canonicalPinyin: String, text: String): Boolean {
        if (!nativeReady || text.isBlank()) return false
        return runCatching {
            nativeDeleteUserEntry(
                canonicalPinyin.toByteArray(StandardCharsets.UTF_8),
                text.toByteArray(StandardCharsets.UTF_8)
            )
        }.getOrDefault(false)
    }

    fun setPinOrBlock(canonicalPinyin: String, text: String, state: Int): Boolean {
        if (!nativeReady || text.isBlank()) return false
        return runCatching {
            nativeSetPinOrBlock(
                canonicalPinyin.toByteArray(StandardCharsets.UTF_8),
                text.toByteArray(StandardCharsets.UTF_8),
                state
            )
        }.getOrDefault(false)
    }

    fun clearUserLayer() {
        if (!nativeReady) return
        runCatching { nativeClearUserLayer() }
    }

    fun updateSessionCache(
        beforeCtx: String,
        afterCtx: String,
        chatCtx: String,
        appDomainId: Int
    ) {
        if (!nativeReady) return
        runCatching {
            nativeUpdateSessionCache(
                beforeCtx.toByteArray(StandardCharsets.UTF_8),
                afterCtx.toByteArray(StandardCharsets.UTF_8),
                chatCtx.toByteArray(StandardCharsets.UTF_8),
                appDomainId
            )
        }
    }

    fun recordUndoRejection(text: String) {
        if (!nativeReady || text.isBlank()) return
        runCatching { nativeRecordUndoRejection(text.toByteArray(StandardCharsets.UTF_8)) }
    }

    fun clearSessionCache() {
        if (!nativeReady) return
        runCatching { nativeClearSessionCache() }
    }

    fun loadNeuralModel(safetensorsPath: String): Boolean {
        if (!nativeReady || safetensorsPath.isBlank()) return false
        return runCatching {
            nativeLoadNeuralModel(safetensorsPath.toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault(false)
    }

    fun unloadNeuralModel() {
        if (!nativeReady) return
        runCatching { nativeUnloadNeuralModel() }
    }

    fun isNeuralLoaded(): Boolean {
        if (!nativeReady) return false
        return runCatching { nativeIsNeuralLoaded() }.getOrDefault(false)
    }

    fun cancelPending(clearPrefixCache: Boolean = false) {
        if (!nativeReady) return
        runCatching { nativeCancelPending(clearPrefixCache) }
    }

    fun setScoringWeights(
        wSp: Float,
        wNn: Float,
        wLex: Float,
        wPr: Float,
        wCache: Float,
        wUser: Float,
        wDom: Float
    ) {
        if (!nativeReady) return
        runCatching {
            nativeSetScoringWeights(wSp, wNn, wLex, wPr, wCache, wUser, wDom)
        }
    }

    fun decodePass1(req: V2DecodeRequest): List<V2Candidate> {
        if (!nativeReady || req.rawCode.isEmpty()) return emptyList()
        val payload = runCatching {
            nativeDecodePass1(
                req.rawCode.toByteArray(StandardCharsets.UTF_8),
                req.lockedPrefixPinyin.toByteArray(StandardCharsets.UTF_8),
                req.precedingContext.toByteArray(StandardCharsets.UTF_8),
                req.afterContext.toByteArray(StandardCharsets.UTF_8),
                req.appDomainId,
                req.maxCandidates,
                req.fuzzyMask,
                req.enableSpatial,
                req.incognito,
                packSpatialKeys(req.spatialKeys)
            )
        }.getOrNull() ?: return emptyList()
        return unpackCandidates(payload)
    }

    fun decodeNeuralBeam(req: V2DecodeRequest): List<V2Candidate> {
        if (!nativeReady || req.rawCode.isEmpty()) return emptyList()
        val payload = runCatching {
            nativeDecodeNeuralBeam(
                req.rawCode.toByteArray(StandardCharsets.UTF_8),
                req.lockedPrefixPinyin.toByteArray(StandardCharsets.UTF_8),
                req.precedingContext.toByteArray(StandardCharsets.UTF_8),
                req.afterContext.toByteArray(StandardCharsets.UTF_8),
                req.appDomainId,
                req.maxCandidates,
                req.fuzzyMask,
                req.enableSpatial,
                req.incognito,
                packSpatialKeys(req.spatialKeys)
            )
        }.getOrNull() ?: return emptyList()
        return unpackCandidates(payload)
    }

    fun predictNextPhrases(
        precedingContext: String,
        maxResults: Int = 6,
        incognito: Boolean = false
    ): List<V2Candidate> {
        if (!nativeReady || precedingContext.isEmpty() || maxResults <= 0) return emptyList()
        val payload = runCatching {
            nativePredictNextPhrases(
                precedingContext.toByteArray(StandardCharsets.UTF_8),
                maxResults,
                incognito
            )
        }.getOrNull() ?: return emptyList()
        return unpackCandidates(payload)
    }

    fun convertTraditional(text: String, openCcDir: String, mode: Int): String {
        if (text.isEmpty() || mode <= 0) return text
        if (!nativeReady) return text
        val bytes = runCatching {
            nativeConvertTraditional(
                text.toByteArray(StandardCharsets.UTF_8),
                openCcDir.toByteArray(StandardCharsets.UTF_8),
                mode
            )
        }.getOrNull() ?: return text
        return String(bytes, StandardCharsets.UTF_8)
    }

    fun mapPunctuation(asciiKey: Char, fullShape: Boolean): String {
        if (!nativeReady) {
            return mapPunctuationFallback(asciiKey, fullShape)
        }
        val bytes = runCatching {
            nativeMapPunctuation(asciiKey.code, fullShape)
        }.getOrNull() ?: return mapPunctuationFallback(asciiKey, fullShape)
        return String(bytes, StandardCharsets.UTF_8)
    }

    fun getLastError(): String {
        if (!nativeReady) return loadFailureReason
        return runCatching {
            String(nativeGetLastError(), StandardCharsets.UTF_8)
        }.getOrDefault(loadFailureReason)
    }

    private fun packSpatialKeys(keys: List<V2SpatialKey>): ByteArray? {
        if (keys.isEmpty()) return null
        // Record format (12 bytes each, little-endian):
        // u8 keyChar, u8 altKey1, u8 altKey2, u8 pad, f32 altPenalty1, f32 altPenalty2
        val buf = ByteBuffer.allocate(keys.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        for (k in keys) {
            buf.put((k.keyChar.code and 0x7F).toByte())
            buf.put((k.altKey1.code and 0x7F).toByte())
            buf.put((k.altKey2.code and 0x7F).toByte())
            buf.put(0)
            buf.putFloat(k.altPenalty1)
            buf.putFloat(k.altPenalty2)
        }
        return buf.array()
    }

    private fun unpackCandidates(bytes: ByteArray): List<V2Candidate> {
        if (bytes.size < 4) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0) return emptyList()
        val out = ArrayList<V2Candidate>(count.coerceAtMost(256))
        for (i in 0 until count) {
            if (buf.remaining() < 24) break
            val score = buf.float
            val wordLp = buf.float
            val neuralLp = buf.float
            val flags = buf.int
            val consumed = buf.int
            val textLen = buf.short.toInt() and 0xFFFF
            val readingLen = buf.short.toInt() and 0xFFFF
            if (buf.remaining() < textLen + readingLen) break
            val textBytes = ByteArray(textLen)
            buf.get(textBytes)
            val readingBytes = ByteArray(readingLen)
            buf.get(readingBytes)
            if (score.isFinite()) {
                out.add(
                    V2Candidate(
                        text = String(textBytes, StandardCharsets.UTF_8),
                        reading = String(readingBytes, StandardCharsets.UTF_8),
                        score = score,
                        wordLogProb = wordLp,
                        neuralLogProb = neuralLp,
                        flags = flags,
                        consumedKeys = consumed
                    )
                )
            }
        }
        return out
    }

    private fun mapPunctuationFallback(asciiKey: Char, fullShape: Boolean): String {
        if (!fullShape) return asciiKey.toString()
        return when (asciiKey) {
            ',' -> "，"
            '.' -> "。"
            '?' -> "？"
            '!' -> "！"
            ':' -> "："
            ';' -> "；"
            '(' -> "（"
            ')' -> "）"
            '[' -> "【"
            ']' -> "】"
            '<' -> "《"
            '>' -> "》"
            '\\' -> "、"
            '^' -> "……"
            '_' -> "——"
            '~' -> "～"
            '`' -> "·"
            '$' -> "￥"
            '"' -> "“"
            '\'' -> "‘"
            else -> asciiKey.toString()
        }
    }

    private external fun nativeInitBaseLexicon(baseTdatPathUtf8: ByteArray): Boolean
    private external fun nativeMountDeltaShard(shardIdUtf8: ByteArray, deltaTdatPathUtf8: ByteArray): Boolean
    private external fun nativeUnmountDeltaShard(shardIdUtf8: ByteArray): Boolean
    private external fun nativeUpsertUserEntry(
        canonicalPinyinUtf8: ByteArray,
        textUtf8: ByteArray,
        logBoost: Float,
        flags: Int
    ): Boolean
    private external fun nativeDeleteUserEntry(canonicalPinyinUtf8: ByteArray, textUtf8: ByteArray): Boolean
    private external fun nativeSetPinOrBlock(
        canonicalPinyinUtf8: ByteArray,
        textUtf8: ByteArray,
        state: Int
    ): Boolean
    private external fun nativeClearUserLayer()
    private external fun nativeUpdateSessionCache(
        beforeCtxUtf8: ByteArray,
        afterCtxUtf8: ByteArray,
        chatCtxUtf8: ByteArray,
        appDomainId: Int
    )
    private external fun nativeRecordUndoRejection(textUtf8: ByteArray)
    private external fun nativeClearSessionCache()
    private external fun nativeLoadNeuralModel(safetensorsPathUtf8: ByteArray): Boolean
    private external fun nativeUnloadNeuralModel()
    private external fun nativeIsNeuralLoaded(): Boolean
    private external fun nativeCancelPending(clearPrefixCache: Boolean)
    private external fun nativeSetScoringWeights(
        wSp: Float,
        wNn: Float,
        wLex: Float,
        wPr: Float,
        wCache: Float,
        wUser: Float,
        wDom: Float
    )
    private external fun nativeDecodePass1(
        rawCodeUtf8: ByteArray,
        lockedPrefixPinyinUtf8: ByteArray,
        precedingContextUtf8: ByteArray,
        afterContextUtf8: ByteArray,
        appDomainId: Int,
        maxCandidates: Int,
        fuzzyMask: Int,
        enableSpatial: Boolean,
        incognito: Boolean,
        spatialKeysPacked: ByteArray?
    ): ByteArray
    private external fun nativeDecodeNeuralBeam(
        rawCodeUtf8: ByteArray,
        lockedPrefixPinyinUtf8: ByteArray,
        precedingContextUtf8: ByteArray,
        afterContextUtf8: ByteArray,
        appDomainId: Int,
        maxCandidates: Int,
        fuzzyMask: Int,
        enableSpatial: Boolean,
        incognito: Boolean,
        spatialKeysPacked: ByteArray?
    ): ByteArray
    private external fun nativePredictNextPhrases(
        precedingContextUtf8: ByteArray,
        maxResults: Int,
        incognito: Boolean
    ): ByteArray
    private external fun nativeConvertTraditional(
        textUtf8: ByteArray,
        openCcDirUtf8: ByteArray,
        mode: Int
    ): ByteArray
    private external fun nativeMapPunctuation(asciiCode: Int, fullShape: Boolean): ByteArray
    private external fun nativeGetLastError(): ByteArray
}
