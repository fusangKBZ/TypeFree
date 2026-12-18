package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.rime.RimeCandidate

/**
 * Multi-way candidate fusion for 14-key Xiaohe Shuangpin combining:
 * - Native Rime candidates (preserving exact `originalRimeIndex`),
 * - Immediate local [Flypy14Decoder] candidates, and
 * - Asynchronous on-device neural reranker / beam candidates.
 *
 * Guarantees:
 * 1. Deduplicates by text while always preserving a candidate's native `originalRimeIndex`
 *    whenever the text exists in Rime's snapshot.
 * 2. Never treats partial-coverage native candidates or wrong-length synthetic entries as
 *    full-coverage synthetic sentences.
 * 3. Protects high-quality initial top-2 candidates, non-duplicate high-score neural full
 *    sentences, and the original native top-1 within a bounded front competition window, while
 *    keeping short prefixes and single characters readily accessible.
 */
internal class Flypy14SeededExactScoreCache(
    private val delegate: NeuralSentenceScorer,
    private val isStillValid: () -> Boolean = { true }
) : NeuralSentenceScorer {

    private data class CacheKey(
        val precedingContext: String,
        val sentence: String
    )

    private val scopedCache = Flypy14ScopedExactScoreCache(delegate, isStillValid)
    private val seededScores = HashMap<CacheKey, Float>(16)

    override fun seedExactScore(
        precedingContext: String,
        sentence: String,
        exactScore: Float
    ) {
        if (!exactScore.isFinite()) return
        val key = CacheKey(precedingContext, sentence)
        val prev = seededScores[key]
        if (prev == null || exactScore > prev) {
            seededScores[key] = exactScore
        }
    }

    override fun scoreSentences(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray {
        return scopedCache.scoreSentences(precedingContext, sentences)
    }

    override fun scoreSentencesExact(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray {
        if (!isStillValid() || sentences.isEmpty()) return FloatArray(0)
        val missing = ArrayList<String>(sentences.size)
        val missingPos = HashMap<String, Int>(sentences.size * 2)
        for (sentence in sentences) {
            val key = CacheKey(precedingContext, sentence)
            if (!seededScores.containsKey(key) && !missingPos.containsKey(sentence)) {
                missingPos[sentence] = missing.size
                missing.add(sentence)
            }
        }
        val freshScores = if (missing.isNotEmpty()) {
            val scored = scopedCache.scoreSentencesExact(precedingContext, missing)
            if (scored.size != missing.size) return FloatArray(0)
            scored
        } else {
            null
        }
        return FloatArray(sentences.size) { i ->
            val sentence = sentences[i]
            val seeded = seededScores[CacheKey(precedingContext, sentence)]
            if (seeded != null) {
                seeded
            } else {
                val pos = missingPos[sentence]
                if (freshScores != null && pos != null) freshScores[pos] else Float.NaN
            }
        }
    }
}

internal object Flypy14CandidateFusion {

    const val MAX_FUSED_FRONT_SENTENCES: Int = 3
    const val NEURAL_TAIL_PROMOTE_ANCHOR: Int = 5
    const val P2_LOCAL_PROMOTE_ANCHOR: Int = 6
    const val MAX_NEURAL_RETAINED_SENTENCES: Int = CandidateContextReranker.MAX_NEURAL_CANDIDATES
    const val MIN_NEURAL_PROMOTE_SYLLABLES: Int = Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES
    const val MIN_GRAPH_PROMOTE_SYLLABLES: Int = Flypy14CandidateGraph.MIN_SUPPLEMENTAL_SYLLABLES
    const val MAX_GRAPH_RETAINED_SENTENCES: Int = Flypy14CandidateGraph.MAX_STRONG_SUPPLEMENTAL_PATHS
    const val MAX_GRAPH_TAIL_ONLY_SENTENCES: Int = Flypy14CandidateGraph.MAX_TAIL_SUPPLEMENTAL_PATHS
    const val MAX_STRONG_GRAPH_INSERT_ANCHOR: Int = 8
    const val GRAPH_ONLY_COALESCE_DELAY_MS: Long = 45L

    /**
     * Post-P3 augmentation for asynchronous P4.0 word/character DAG paths.
     *
     * Guarantees:
     * - Deduplicates strictly against [ranked] and preserves native `originalRimeIndex` whenever
     *   a candidate text exists as a full-coverage entry in [rimeCandidateMeta].
     * - Never disturbs P3 top-5 (`0..4`), leading high-score full sentences right after top-5,
     *   or promoted single-char accessibility entries.
     * - Inserts up to [MAX_GRAPH_RETAINED_SENTENCES] (4) strong-evidence graph paths right after
     *   priority full sentences and before the weaker tail (targeting Top-10 visibility).
     * - Appends weaker / long-string paths without strong evidence only to the tail.
     * - Returns [ranked] unchanged (same reference) when no new valid paths qualify.
     */
    fun augmentWithGraphPaths(
        ranked: List<IndexedCandidate>,
        graphResult: Flypy14Decoder.AsyncGraphResult,
        rimeCandidateMeta: List<RimeCandidate>,
        expectedSyllableCount: Int
    ): List<IndexedCandidate> {
        if (expectedSyllableCount < MIN_GRAPH_PROMOTE_SYLLABLES || ranked.isEmpty() || graphResult.paths.isEmpty()) {
            return ranked
        }
        val existingTexts = HashSet<String>(ranked.size * 2 + 4)
        for (item in ranked) {
            existingTexts.add(item.candidate.text)
        }
        val split = Flypy14CandidateGraph.selectSplitSupplementalCandidates(
            paths = graphResult.paths,
            existingTexts = existingTexts,
            graph = graphResult.graph,
            referenceBestCost = graphResult.referenceBestCost,
            maxStrong = MAX_GRAPH_RETAINED_SENTENCES,
            maxTail = MAX_GRAPH_TAIL_ONLY_SENTENCES
        )
        if (split.isEmpty) return ranked

        val partialNativeTexts = HashSet<String>(rimeCandidateMeta.size + graphResult.graph.partialNativeTexts.size)
        partialNativeTexts.addAll(graphResult.graph.partialNativeTexts)
        val fullNativeIdxByText = HashMap<String, Int>(rimeCandidateMeta.size)
        for (i in rimeCandidateMeta.indices) {
            val meta = rimeCandidateMeta[i]
            if (meta.isFullCoverage) {
                fullNativeIdxByText.putIfAbsent(meta.text, i)
            } else {
                partialNativeTexts.add(meta.text)
            }
        }

        val addedTexts = HashSet<String>(existingTexts.size + split.strong.size + split.tail.size)
        addedTexts.addAll(existingTexts)

        fun normalize(raw: IndexedCandidate): IndexedCandidate? {
            val text = raw.candidate.text
            if (text in addedTexts) return null
            val nativeIdx = if (raw.originalRimeIndex >= 0) raw.originalRimeIndex else (fullNativeIdxByText[text] ?: -1)
            val norm = if (nativeIdx != raw.originalRimeIndex) raw.copy(originalRimeIndex = nativeIdx) else raw
            if (!Flypy14CandidateGraph.isValidGraphSupplemental(
                    item = norm,
                    expectedSyllableCount = expectedSyllableCount,
                    partialNativeTexts = partialNativeTexts,
                    rimeCandidateMeta = rimeCandidateMeta
                )
            ) {
                return null
            }
            if (!addedTexts.add(text)) return null
            return norm
        }

        val validStrong = ArrayList<IndexedCandidate>(split.strong.size)
        for (item in split.strong) {
            normalize(item)?.let { validStrong.add(it) }
        }
        val validTail = ArrayList<IndexedCandidate>(split.tail.size)
        for (item in split.tail) {
            normalize(item)?.let { validTail.add(it) }
        }
        if (validStrong.isEmpty() && validTail.isEmpty()) return ranked

        fun isFullCoverageFrontSentence(item: IndexedCandidate): Boolean {
            val text = item.candidate.text
            if (text.length != expectedSyllableCount || !LocalHanziPinyinConverter.isPureHanzi(text)) return false
            val idx = item.originalRimeIndex
            if (idx in rimeCandidateMeta.indices) {
                return rimeCandidateMeta[idx].isFullCoverage
            }
            return text !in partialNativeTexts
        }

        val result = ArrayList<IndexedCandidate>(ranked.size + validStrong.size + validTail.size)
        if (validStrong.isEmpty()) {
            result.addAll(ranked)
            result.addAll(validTail)
            return result
        }

        // Protect P3 top-5 (0..4), leading high-score full sentences immediately after top-5,
        // and the second promoted single-char entry at index 5 while keeping strong graph paths
        // ahead of the weaker tail and visible within Top-10.
        val maxAnchor = minOf(ranked.size, MAX_STRONG_GRAPH_INSERT_ANCHOR)
        var insertAnchor = minOf(NEURAL_TAIL_PROMOTE_ANCHOR, ranked.size)
        while (insertAnchor < maxAnchor) {
            val item = ranked[insertAnchor]
            val text = item.candidate.text
            val isProtectedSingleChar = insertAnchor == NEURAL_TAIL_PROMOTE_ANCHOR &&
                text.length == 1 &&
                LocalHanziPinyinConverter.isPureHanzi(text)
            if (isFullCoverageFrontSentence(item) || isProtectedSingleChar) {
                insertAnchor++
            } else {
                break
            }
        }

        for (i in 0 until insertAnchor) {
            result.add(ranked[i])
        }
        result.addAll(validStrong)
        for (i in insertAnchor until ranked.size) {
            result.add(ranked[i])
        }
        result.addAll(validTail)
        return result
    }

    fun merge(
        nativeRanked: List<IndexedCandidate>,
        localRanked: List<IndexedCandidate>,
        neuralRanked: List<IndexedCandidate>,
        rimeCandidateMeta: List<RimeCandidate>,
        expectedSyllableCount: Int,
        hasLocalDecoder: Boolean,
        precedingContext: String? = null,
        neuralScorer: NeuralSentenceScorer? = null,
        beamSlotCharLists: List<String>? = null,
        beamSlotPriors: List<FloatArray>? = null,
        contextReranker: CandidateContextReranker,
        neuralReadingValidator: ((String) -> Boolean)? = null
    ): List<IndexedCandidate> {
        if (neuralRanked.isEmpty()) return localRanked.ifEmpty { nativeRanked }

        val effectiveSyllableCount = if (expectedSyllableCount > 0) {
            expectedSyllableCount
        } else {
            beamSlotCharLists?.size ?: 0
        }

        val nativeByText = HashMap<String, IndexedCandidate>(nativeRanked.size * 2)
        for (item in nativeRanked) {
            if (item.originalRimeIndex >= 0) {
                nativeByText.putIfAbsent(item.candidate.text, item)
            }
        }
        for (item in localRanked) {
            if (item.originalRimeIndex >= 0) {
                nativeByText.putIfAbsent(item.candidate.text, item)
            }
        }
        for (item in neuralRanked) {
            if (item.originalRimeIndex >= 0) {
                nativeByText.putIfAbsent(item.candidate.text, item)
            }
        }
        val partialNativeTexts = HashSet<String>(rimeCandidateMeta.size)
        for (meta in rimeCandidateMeta) {
            if (!meta.isFullCoverage) {
                partialNativeTexts.add(meta.text)
            }
        }

        fun canonicalize(item: IndexedCandidate): IndexedCandidate {
            if (item.originalRimeIndex >= 0) return item
            return nativeByText[item.candidate.text] ?: item
        }

        fun isValidSyntheticFullSentence(text: String): Boolean {
            if (text.length < 2 || !LocalHanziPinyinConverter.isPureHanzi(text)) return false
            if (text in partialNativeTexts) return false
            return expectedSyllableCount <= 0 || text.length == expectedSyllableCount
        }

        fun isFullCoverageSentence(item: IndexedCandidate): Boolean {
            val norm = canonicalize(item)
            val idx = norm.originalRimeIndex
            if (idx in rimeCandidateMeta.indices) {
                val meta = rimeCandidateMeta[idx]
                return meta.isFullCoverage &&
                    norm.candidate.text.length >= 2 &&
                    LocalHanziPinyinConverter.isPureHanzi(norm.candidate.text)
            }
            return isValidSyntheticFullSentence(norm.candidate.text)
        }

        fun sanitizeList(source: List<IndexedCandidate>): List<IndexedCandidate> {
            val seen = HashSet<String>(source.size + 4)
            val out = ArrayList<IndexedCandidate>(source.size)
            for (raw in source) {
                val item = canonicalize(raw)
                val text = item.candidate.text
                if (item.originalRimeIndex < 0 && !isValidSyntheticFullSentence(text)) continue
                if (seen.add(text)) {
                    out.add(item)
                }
            }
            return out
        }

        fun matchesBeamSlots(text: String): Boolean {
            if (beamSlotCharLists == null) return true
            if (beamSlotCharLists.size != text.length) return false
            val alignedPriors = beamSlotPriors?.takeIf { it.size == beamSlotCharLists.size }
            for (i in text.indices) {
                val charIdx = beamSlotCharLists[i].indexOf(text[i])
                if (charIdx < 0) return false
                if (alignedPriors != null) {
                    val priors = alignedPriors[i]
                    if (charIdx in priors.indices && !priors[charIdx].isFinite()) {
                        return false
                    }
                }
            }
            return true
        }

        fun isEligibleNeuralSentenceForP3(item: IndexedCandidate): Boolean {
            if (effectiveSyllableCount < MIN_NEURAL_PROMOTE_SYLLABLES) return false
            val norm = canonicalize(item)
            val text = norm.candidate.text
            if (text.length != effectiveSyllableCount) return false
            if (!LocalHanziPinyinConverter.isPureHanzi(text)) return false
            if (text in partialNativeTexts) return false
            val idx = norm.originalRimeIndex
            if (idx >= 0) {
                val meta = rimeCandidateMeta.getOrNull(idx)
                if (meta != null && !meta.isFullCoverage) return false
                if (rimeCandidateMeta.isNotEmpty() && meta == null) return false
            }
            if (!matchesBeamSlots(text)) return false
            if (neuralReadingValidator != null && !neuralReadingValidator.invoke(text)) return false
            return true
        }

        fun promoteTailNeuralSentencesWithCount(
            p2Result: List<IndexedCandidate>,
            cleanNeural: List<IndexedCandidate>
        ): Pair<List<IndexedCandidate>, Int> {
            if (effectiveSyllableCount < MIN_NEURAL_PROMOTE_SYLLABLES) return p2Result to 0
            if (p2Result.size <= NEURAL_TAIL_PROMOTE_ANCHOR) return p2Result to 0

            val topNeuralSentences = ArrayList<IndexedCandidate>(MAX_NEURAL_RETAINED_SENTENCES)
            for (item in cleanNeural) {
                if (isEligibleNeuralSentenceForP3(item)) {
                    topNeuralSentences.add(item)
                    if (topNeuralSentences.size >= MAX_NEURAL_RETAINED_SENTENCES) break
                }
            }
            if (topNeuralSentences.isEmpty()) return p2Result to 0

            val indexByText = HashMap<String, Int>(p2Result.size * 2)
            for (i in p2Result.indices) {
                indexByText.putIfAbsent(p2Result[i].candidate.text, i)
            }

            val promotedIndices = ArrayList<Int>(topNeuralSentences.size)
            val promotedSet = HashSet<Int>(topNeuralSentences.size * 2)
            for (neuralItem in topNeuralSentences) {
                val idx = indexByText[neuralItem.candidate.text] ?: continue
                if (idx >= NEURAL_TAIL_PROMOTE_ANCHOR && promotedSet.add(idx)) {
                    promotedIndices.add(idx)
                }
            }
            if (promotedIndices.isEmpty()) return p2Result to 0

            val result = ArrayList<IndexedCandidate>(p2Result.size)
            for (i in 0 until NEURAL_TAIL_PROMOTE_ANCHOR) {
                result.add(p2Result[i])
            }
            for (idx in promotedIndices) {
                result.add(p2Result[idx])
            }
            for (i in NEURAL_TAIL_PROMOTE_ANCHOR until p2Result.size) {
                if (i !in promotedSet) {
                    result.add(p2Result[i])
                }
            }
            return result to promotedIndices.size
        }

        fun promoteTailGraphSentences(
            p3Result: List<IndexedCandidate>,
            cleanLocal: List<IndexedCandidate>,
            cleanNative: List<IndexedCandidate>,
            p3PromotedCount: Int,
            p2PromotedCount: Int
        ): List<IndexedCandidate> {
            if (effectiveSyllableCount < MIN_GRAPH_PROMOTE_SYLLABLES) return p3Result
            val p4Anchor = maxOf(
                NEURAL_TAIL_PROMOTE_ANCHOR + p3PromotedCount,
                P2_LOCAL_PROMOTE_ANCHOR + p3PromotedCount + p2PromotedCount
            )
            if (p3Result.size <= p4Anchor) return p3Result

            val nativeTextSet = HashSet<String>(cleanNative.size * 2 + 4)
            for (item in cleanNative) {
                nativeTextSet.add(item.candidate.text)
            }

            val indexByText = HashMap<String, Int>(p3Result.size * 2)
            for (i in p3Result.indices) {
                indexByText.putIfAbsent(p3Result[i].candidate.text, i)
            }

            val promotedIndices = ArrayList<Int>(MAX_GRAPH_RETAINED_SENTENCES)
            val promotedSet = HashSet<Int>(MAX_GRAPH_RETAINED_SENTENCES * 2)
            for (localItem in cleanLocal) {
                val text = localItem.candidate.text
                if (text in nativeTextSet) continue
                if (!Flypy14CandidateGraph.isValidGraphSupplemental(
                        item = localItem,
                        expectedSyllableCount = effectiveSyllableCount,
                        partialNativeTexts = partialNativeTexts,
                        rimeCandidateMeta = rimeCandidateMeta
                    )
                ) {
                    continue
                }
                val idx = indexByText[text] ?: continue
                if (idx >= p4Anchor && promotedSet.add(idx)) {
                    promotedIndices.add(idx)
                    if (promotedIndices.size >= MAX_GRAPH_RETAINED_SENTENCES) break
                }
            }
            if (promotedIndices.isEmpty()) return p3Result

            val result = ArrayList<IndexedCandidate>(p3Result.size)
            for (i in 0 until p4Anchor) {
                result.add(p3Result[i])
            }
            for (idx in promotedIndices) {
                result.add(p3Result[idx])
            }
            for (i in p4Anchor until p3Result.size) {
                if (i !in promotedSet) {
                    result.add(p3Result[i])
                }
            }
            return result
        }

        val cleanNeural = sanitizeList(neuralRanked)

        // When local decoder did not participate, sanitize/dedup neural output directly so
        // native + neural beam layout and Top-2 sentence cap remain strictly preserved, then
        // promote tail neural sentences from position 6 while keeping indices 0..4 intact.
        if (!hasLocalDecoder || localRanked === nativeRanked) {
            return promoteTailNeuralSentencesWithCount(cleanNeural, cleanNeural).first
        }

        val cleanLocal = sanitizeList(localRanked)
        val cleanNative = sanitizeList(nativeRanked)

        // Build bounded front competition pool:
        // - Top-2 full-coverage sentences from neural
        // - Initial top-2 full-coverage candidates from local (protecting first-round winners)
        // - Original native top-1 full-coverage candidate
        val frontPool = ArrayList<IndexedCandidate>(5)
        val frontPoolSeen = HashSet<String>(8)
        fun addToFrontPool(item: IndexedCandidate?) {
            if (item == null) return
            val norm = canonicalize(item)
            if (!isFullCoverageSentence(norm)) return
            if (frontPoolSeen.add(norm.candidate.text)) {
                frontPool.add(norm)
            }
        }

        var neuralFrontAdded = 0
        for (item in cleanNeural) {
            if (isFullCoverageSentence(item)) {
                addToFrontPool(item)
                neuralFrontAdded++
                if (neuralFrontAdded >= CandidateContextReranker.MAX_FRONT_SENTENCES) break
            }
        }
        var localFrontAdded = 0
        for (item in cleanLocal.take(2)) {
            if (isFullCoverageSentence(item)) {
                addToFrontPool(item)
                localFrontAdded++
                if (localFrontAdded >= 2) break
            }
        }
        addToFrontPool(cleanNative.firstOrNull())

        val rankedFront: List<IndexedCandidate> = if (frontPool.size >= 2 && neuralScorer != null) {
            val cleanContext = precedingContext?.trimEnd()
                ?.takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
                .orEmpty()
            val texts = frontPool.map { it.candidate.text }
            val scores = runCatching {
                neuralScorer.scoreSentencesExact(cleanContext, texts)
            }.getOrNull()
            if (scores != null && scores.size == frontPool.size && scores.all { it.isFinite() }) {
                val combinedScores = FloatArray(frontPool.size) { i ->
                    val prior = computeFusionSlotPrior(
                        text = texts[i],
                        beamSlotCharLists = beamSlotCharLists,
                        beamSlotPriors = beamSlotPriors,
                        contextReranker = contextReranker
                    )
                    scores[i] + prior
                }
                frontPool.indices
                    .sortedWith(compareByDescending<Int> { combinedScores[it] }.thenBy { it })
                    .map { frontPool[it] }
            } else {
                frontPool
            }
        } else {
            frontPool
        }

        val emitted = HashSet<String>(cleanNeural.size + cleanLocal.size + 4)
        val out = ArrayList<IndexedCandidate>(cleanNeural.size + cleanLocal.size)
        val overflowFront = ArrayList<IndexedCandidate>(4)

        val frontCap = minOf(MAX_FUSED_FRONT_SENTENCES, rankedFront.size)
        for (i in rankedFront.indices) {
            val item = rankedFront[i]
            if (!emitted.add(item.candidate.text)) continue
            if (out.size < frontCap) {
                out.add(item)
            } else {
                overflowFront.add(item)
            }
        }

        // Surface short prefixes, partial words, and single chars immediately after front sentences.
        val tailSentences = ArrayList<IndexedCandidate>(8)
        for (source in listOf(cleanNeural, cleanLocal, cleanNative)) {
            for (item in source) {
                if (item.candidate.text in emitted) continue
                if (isFullCoverageSentence(item)) {
                    if (emitted.add(item.candidate.text)) {
                        tailSentences.add(item)
                    }
                } else {
                    if (emitted.add(item.candidate.text)) {
                        out.add(item)
                    }
                }
            }
        }

        out.addAll(overflowFront)
        out.addAll(tailSentences)
        val balanced = contextReranker.promoteAccessibleSingleChars(out)
        val (p2Result, p2PromotedCount) = run {
            val anchor = P2_LOCAL_PROMOTE_ANCHOR
            if (balanced.size <= anchor) return@run balanced to 0
            val maxRetained = 4
            val indexByText = HashMap<String, Int>(balanced.size * 2)
            for (i in balanced.indices) {
                indexByText.putIfAbsent(balanced[i].candidate.text, i)
            }
            val promotedIndices = ArrayList<Int>(maxRetained)
            val promotedSet = HashSet<Int>(maxRetained * 2)
            for (localItem in cleanLocal.take(4)) {
                if (!isFullCoverageSentence(localItem)) continue
                val idx = indexByText[localItem.candidate.text] ?: continue
                if (idx >= anchor && promotedSet.add(idx)) {
                    promotedIndices.add(idx)
                    if (promotedIndices.size >= maxRetained) break
                }
            }
            if (promotedIndices.isEmpty()) return@run balanced to 0
            val result = ArrayList<IndexedCandidate>(balanced.size)
            for (i in 0 until anchor) {
                result.add(balanced[i])
            }
            for (idx in promotedIndices) {
                result.add(balanced[idx])
            }
            for (i in anchor until balanced.size) {
                if (i !in promotedSet) {
                    result.add(balanced[i])
                }
            }
            result to promotedIndices.size
        }
        val (p3Result, p3PromotedCount) = promoteTailNeuralSentencesWithCount(p2Result, cleanNeural)
        return promoteTailGraphSentences(
            p3Result = p3Result,
            cleanLocal = cleanLocal,
            cleanNative = cleanNative,
            p3PromotedCount = p3PromotedCount,
            p2PromotedCount = p2PromotedCount
        )
    }

    internal fun computeFusionSlotPrior(
        text: String,
        beamSlotCharLists: List<String>?,
        beamSlotPriors: List<FloatArray>?,
        contextReranker: CandidateContextReranker
    ): Float {
        if (beamSlotCharLists == null || text.length != beamSlotCharLists.size) {
            return 0f
        }
        if (beamSlotPriors != null && beamSlotPriors.size == beamSlotCharLists.size) {
            return contextReranker.computeMeanSlotPrior(text, beamSlotCharLists, beamSlotPriors)
        }
        // Even when explicit per-slot prior arrays are omitted, characters absent from non-empty
        // top-100 beam slots must still receive the smooth pruned-char penalty (-2.8f) rather than 0.0f.
        var penaltySum = 0f
        for (i in text.indices) {
            val slotChars = beamSlotCharLists[i]
            if (slotChars.isNotEmpty() && slotChars.indexOf(text[i]) < 0) {
                penaltySum += CandidateContextReranker.PRUNED_CHAR_SLOT_PRIOR_PENALTY
            }
        }
        return penaltySum / text.length.toFloat()
    }
}
