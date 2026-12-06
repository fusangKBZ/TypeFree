package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.DomainHeatTracker
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.rime.NeuralBeamCandidate
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.rime.RimeCandidate
import kotlin.math.ln

/**
 * Batch scorer for contextual (prevPrevWord, prevWord -> candidate) affinity.
 * Implementations should return bounded boost scores in `[0, CandidateContextReranker.MAX_CONTEXT_BOOST]`.
 */
fun interface ContextMatchScorer {
    fun scoreCandidates(
        prevPrevWord: String?,
        prevWord: String,
        candidates: List<String>
    ): Map<String, Int>
}

/**
 * On-device character-level neural sentence scorer (e.g. 8 MB `rerank-6x256.safetensors`).
 * Returns mean per-character log-probability per candidate, or an empty array when unavailable.
 */
fun interface NeuralSentenceScorer {
    fun scoreSentences(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray

    /**
     * Optional exact `logZ`-normalized scorer used solely when fusing `<= 2` missing Rime
     * sentences with exact-`logZ` neural beam outputs on the same probability scale.
     * Defaults to [scoreSentences] for test lambdas and lightweight implementations.
     */
    fun scoreSentencesExact(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray = scoreSentences(precedingContext, sentences)
}

/**
 * On-device incremental character-level neural beam decoder for high-ambiguity layouts
 * (e.g. 14-key Xiaohe Shuangpin). Takes per-syllable candidate char strings and returns
 * top-K decoded sentences along with their mean per-character log-probabilities.
 */
fun interface NeuralBeamDecoder {
    fun decodeSlots(
        precedingContext: String,
        slotCharLists: List<String>
    ): List<NeuralBeamCandidate>

    /**
     * Prior-aware overload carrying per-slot character emission log-priors.
     * Defaults to [decodeSlots] for existing test lambdas.
     */
    fun decodeSlotsWithPriors(
        precedingContext: String,
        slotCharLists: List<String>,
        slotPriors: List<FloatArray>?
    ): List<NeuralBeamCandidate> = decodeSlots(precedingContext, slotCharLists)

    /**
     * Bridge-aware overload carrying per-slot 2-char lexicon bridge words alongside slot priors.
     * Defaults to [decodeSlotsWithPriors] for existing test implementations.
     */
    fun decodeSlotsWithPriorsAndBridges(
        precedingContext: String,
        slotCharLists: List<String>,
        slotPriors: List<FloatArray>?,
        bridgeWords: List<String>?
    ): List<NeuralBeamCandidate> = decodeSlotsWithPriors(precedingContext, slotCharLists, slotPriors)
}

/**
 * Unified 0ms in-composition candidate reranker shared by all 4 TypeNeo schemes
 * (Full Pinyin, 26-key Flypy, 14-key Flypy, and T9 9-key):
 * - Combines preceding-word contextual affinity (`max(L2 personal, L1 static)` so co-occurrences
 *   are never double-counted) with session-level vertical domain heat ([DomainHeatTracker]).
 * - Strictly preserves each candidate's original Rime index so selecting any promoted candidate
 *   invokes `rimeBridge.selectCandidate(originalRimeIndex)` without breaking partial selection
 *   or Rime's user-dict learning.
 * - Guards against over-promotion:
 *   1. Completely skipped when `isFixedCandidateOrder == true`.
 *   2. Only reranks the leading [WINDOW_SIZE] (12) candidates (`O(12)` latency < 0.05ms).
 *   3. Long-phrase protection: never lets a shorter contextual candidate overtake a much longer
 *      exact sentence/phrase anchored at rank 0 (`leadLen - candLen >= 2`).
 */
class CandidateContextReranker(
    val domainHeatTracker: DomainHeatTracker = DomainHeatTracker()
) {
    data class IndexedCandidate(
        val candidate: FlypyCandidate,
        val originalRimeIndex: Int
    )

    fun rerank(
        rimeCandidates: List<FlypyCandidate>,
        prevPrevWord: String? = null,
        prevWord: String? = null,
        isFixedCandidateOrder: Boolean = false,
        contextScorer: ContextMatchScorer? = null,
        rimeCandidateMeta: List<RimeCandidate>? = null,
        neuralScorer: NeuralSentenceScorer? = null,
        beamSlotCharLists: List<String>? = null,
        neuralBeamDecoder: NeuralBeamDecoder? = null,
        beamSlotPriors: List<FloatArray>? = null,
        beamBridgeWords: List<String>? = null
    ): List<IndexedCandidate> {
        if (rimeCandidates.isEmpty()) return emptyList()
        val hasBeamSlots = !beamSlotCharLists.isNullOrEmpty() && neuralBeamDecoder != null
        if (isFixedCandidateOrder || (rimeCandidates.size == 1 && !hasBeamSlots)) {
            return rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
        }

        // Stage 1: On-device neural sentence reranker (+ optional 14-key incremental beam fusion)
        // with strict dictionary-hit protection gate.
        // Only triggers when Rime's rank-0 candidate is an assembled full-coverage sentence
        // (NEVER overrides exact dictionary `phrase`/`user_phrase` hits).
        val neuralReranked = tryNeuralSentenceRerank(
            rimeCandidates = rimeCandidates,
            rimeCandidateMeta = rimeCandidateMeta,
            prevPrevWord = prevPrevWord,
            prevWord = prevWord,
            neuralScorer = neuralScorer,
            beamSlotCharLists = beamSlotCharLists,
            beamSlotPriors = beamSlotPriors,
            beamBridgeWords = beamBridgeWords,
            neuralBeamDecoder = neuralBeamDecoder
        )
        if (neuralReranked != null) {
            return neuralReranked
        }
        if (rimeCandidates.size == 1) {
            return listOf(IndexedCandidate(rimeCandidates[0], 0))
        }

        val cleanPrev = prevWord?.trim().orEmpty()
        val hasValidContext = contextScorer != null && cleanPrev.isNotEmpty() && PredictionStore.isValidWord(cleanPrev)
        val hasDomainHeat = domainHeatTracker.hasAnyActiveHeat()
        if (!hasValidContext && !hasDomainHeat) {
            return rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
        }

        val windowSize = minOf(WINDOW_SIZE, rimeCandidates.size)
        val windowTexts = ArrayList<String>(windowSize)
        for (i in 0 until windowSize) {
            windowTexts.add(rimeCandidates[i].text)
        }

        val contextScores = if (hasValidContext) {
            contextScorer!!.scoreCandidates(
                prevPrevWord = prevPrevWord?.trim()?.takeIf { it.isNotEmpty() },
                prevWord = cleanPrev,
                candidates = windowTexts
            )
        } else {
            emptyMap()
        }

        val leadText = rimeCandidates[0].text
        val leadHanziLen = if (LocalHanziPinyinConverter.isPureHanzi(leadText)) leadText.length else 0

        data class ScoredItem(
            val candidate: FlypyCandidate,
            val originalIndex: Int,
            val totalScore: Int
        )

        val scoredWindow = ArrayList<ScoredItem>(windowSize)
        var anyBoost = false
        for (idx in 0 until windowSize) {
            val cand = rimeCandidates[idx]
            val text = cand.text
            val ctxBoost = (contextScores[text] ?: 0).coerceIn(0, MAX_CONTEXT_BOOST)
            val domBoost = domainHeatTracker.scoreBoostFor(text)
            var combinedBoost = ctxBoost + domBoost

            // Long-phrase / sentence protection: never let a short 1-2 char candidate overtake a
            // significantly longer exact Rime phrase/sentence at rank 0 (e.g. 4+ char phrase).
            if (idx > 0 && combinedBoost > 0 && leadHanziLen >= 3 && LocalHanziPinyinConverter.isPureHanzi(text)) {
                if (leadHanziLen - text.length >= 2) {
                    val maxAllowedScoreBelowLead = (BASE_RANK_SCORE - 1) - baseScore(idx)
                    combinedBoost = combinedBoost.coerceAtMost(maxAllowedScoreBelowLead.coerceAtLeast(0))
                }
            }

            if (combinedBoost > 0) anyBoost = true
            scoredWindow.add(
                ScoredItem(
                    candidate = cand,
                    originalIndex = idx,
                    totalScore = baseScore(idx) + combinedBoost
                )
            )
        }

        if (!anyBoost) {
            return rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
        }

        scoredWindow.sortWith(
            compareByDescending<ScoredItem> { it.totalScore }
                .thenBy { it.originalIndex }
        )

        val out = ArrayList<IndexedCandidate>(rimeCandidates.size)
        for (item in scoredWindow) {
            out.add(IndexedCandidate(item.candidate, item.originalIndex))
        }
        for (idx in windowSize until rimeCandidates.size) {
            out.add(IndexedCandidate(rimeCandidates[idx], idx))
        }
        return out
    }

    private fun tryNeuralSentenceRerank(
        rimeCandidates: List<FlypyCandidate>,
        rimeCandidateMeta: List<RimeCandidate>?,
        prevPrevWord: String?,
        prevWord: String?,
        neuralScorer: NeuralSentenceScorer?,
        beamSlotCharLists: List<String>?,
        beamSlotPriors: List<FloatArray>?,
        beamBridgeWords: List<String>?,
        neuralBeamDecoder: NeuralBeamDecoder?
    ): List<IndexedCandidate>? {
        if (rimeCandidateMeta == null || rimeCandidateMeta.size != rimeCandidates.size) {
            return null
        }
        val leadMeta = rimeCandidateMeta[0]
        val beamSlotCount = beamSlotCharLists?.size ?: 0
        val allowBeamOnLead = neuralBeamDecoder != null &&
            beamSlotCount >= Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES &&
            isLeadCandidateEligibleForBeam(leadMeta, beamSlotCount)
        val isStrictSentenceLead = leadMeta.isSentence && leadMeta.isFullCoverage
        // Strict anti-regression gate: never override trusted 2-4 char dictionary hits or partial prefixes,
        // while allowing 5+ syllable full-length sentences to trigger neural beam even if Rime flagged them
        // as `user_phrase`/`completion` instead of `sentence`.
        if (!isStrictSentenceLead && !allowBeamOnLead) {
            return null
        }

        val scanLimit = minOf(MAX_NEURAL_SCAN_WINDOW, rimeCandidates.size)
        val sentenceIndices = ArrayList<Int>(MAX_NEURAL_CANDIDATES)
        val sentenceTexts = ArrayList<String>(MAX_NEURAL_CANDIDATES)
        for (i in 0 until scanLimit) {
            val meta = rimeCandidateMeta[i]
            val text = rimeCandidates[i].text
            if (meta.isSentence && meta.isFullCoverage && text.length >= 2) {
                sentenceIndices.add(i)
                sentenceTexts.add(text)
                if (sentenceIndices.size >= MAX_NEURAL_CANDIDATES) break
            }
        }

        val precedingContext = buildString {
            val p2 = prevPrevWord?.trim().orEmpty()
            val p1 = prevWord?.trim().orEmpty()
            if (p2.isNotEmpty()) append(p2)
            if (p1.isNotEmpty()) append(p1)
        }

        // Optional 14-key neural incremental beam fusion: rescues long sentences pruned by Rime Poet
        // and merges them with Rime's full-coverage sentences on the exact same neural score scale.
        val beamCandidates = if (
            beamSlotCharLists != null &&
            beamSlotCharLists.size >= Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES &&
            neuralBeamDecoder != null
        ) {
            neuralBeamDecoder.decodeSlotsWithPriorsAndBridges(
                precedingContext,
                beamSlotCharLists,
                beamSlotPriors,
                beamBridgeWords
            )
                .filter { it.text.length >= 2 && it.meanScore.isFinite() }
        } else {
            emptyList()
        }

        if (beamCandidates.isNotEmpty()) {
            return fuseBeamAndRimeSentences(
                rimeCandidates = rimeCandidates,
                sentenceIndices = sentenceIndices,
                sentenceTexts = sentenceTexts,
                beamCandidates = beamCandidates,
                precedingContext = precedingContext,
                neuralScorer = neuralScorer,
                beamSlotCharLists = beamSlotCharLists,
                beamSlotPriors = beamSlotPriors
            )
        }

        if (neuralScorer == null || sentenceIndices.size < 2) return null

        val scores = neuralScorer.scoreSentences(precedingContext, sentenceTexts)
        if (scores.size != sentenceIndices.size) return null
        for (s in scores) {
            if (!s.isFinite()) return null
        }

        val rankedOrder = sentenceIndices.indices.sortedWith(
            compareByDescending<Int> { scores[it] }.thenBy { it }
        )
        // Reorder ONLY the full-coverage sentence slots in-place; preserve non-sentence slots & exact Rime indices.
        val result = rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }.toMutableList()
        for (slotPos in sentenceIndices.indices) {
            val targetSlot = sentenceIndices[slotPos]
            val chosenRimeIdx = sentenceIndices[rankedOrder[slotPos]]
            result[targetSlot] = IndexedCandidate(rimeCandidates[chosenRimeIdx], chosenRimeIdx)
        }
        return result
    }

    private fun fuseBeamAndRimeSentences(
        rimeCandidates: List<FlypyCandidate>,
        sentenceIndices: List<Int>,
        sentenceTexts: List<String>,
        beamCandidates: List<NeuralBeamCandidate>,
        precedingContext: String,
        neuralScorer: NeuralSentenceScorer?,
        beamSlotCharLists: List<String>?,
        beamSlotPriors: List<FloatArray>?
    ): List<IndexedCandidate> {
        val rimeIndexByText = HashMap<String, Int>(rimeCandidates.size * 2)
        for (i in rimeCandidates.indices) {
            rimeIndexByText.putIfAbsent(rimeCandidates[i].text, i)
        }

        val scoreByText = LinkedHashMap<String, Float>(beamCandidates.size + sentenceTexts.size)
        for (bc in beamCandidates) {
            val prev = scoreByText[bc.text]
            if (prev == null || bc.meanScore > prev) {
                scoreByText[bc.text] = bc.meanScore
            }
        }

        val missingRimeTexts = ArrayList<String>(MAX_FUSED_MISSING_RIME_SENTENCES)
        for (rt in sentenceTexts) {
            if (!scoreByText.containsKey(rt)) {
                missingRimeTexts.add(rt)
                if (missingRimeTexts.size >= MAX_FUSED_MISSING_RIME_SENTENCES) break
            }
        }
        if (missingRimeTexts.isNotEmpty() && neuralScorer != null) {
            val rimeScores = neuralScorer.scoreSentencesExact(precedingContext, missingRimeTexts)
            if (rimeScores.size == missingRimeTexts.size) {
                for (i in missingRimeTexts.indices) {
                    val s = rimeScores[i]
                    if (s.isFinite()) {
                        val rt = missingRimeTexts[i]
                        val meanPrior = computeMeanSlotPrior(rt, beamSlotCharLists, beamSlotPriors)
                        scoreByText[rt] = s + meanPrior
                    }
                }
            }
        }

        data class MergedSentence(
            val text: String,
            val score: Float,
            val originalRimeIndex: Int,
            val tieOrder: Int
        )

        val merged = ArrayList<MergedSentence>(scoreByText.size)
        var order = 0
        for ((text, score) in scoreByText) {
            val rimeIdx = rimeIndexByText[text] ?: -1
            merged.add(MergedSentence(text, score, rimeIdx, order++))
        }
        merged.sortWith(
            compareByDescending<MergedSentence> { it.score }
                .thenBy { if (it.originalRimeIndex >= 0) 0 else 1 }
                .thenBy { it.tieOrder }
        )

        val emittedTexts = HashSet<String>(rimeCandidates.size + beamCandidates.size)
        val out = ArrayList<IndexedCandidate>(rimeCandidates.size + beamCandidates.size)
        val cap = minOf(MAX_MERGED_SENTENCES, merged.size)
        for (i in 0 until cap) {
            val m = merged[i]
            if (!emittedTexts.add(m.text)) continue
            val cand = if (m.originalRimeIndex >= 0) {
                rimeCandidates[m.originalRimeIndex]
            } else {
                FlypyCandidate(text = m.text, codeHint = "")
            }
            out.add(IndexedCandidate(cand, m.originalRimeIndex))
        }

        // Preserve any remaining Rime candidates (e.g. partial prefixes & un-rescued sentences)
        for (i in rimeCandidates.indices) {
            val c = rimeCandidates[i]
            if (emittedTexts.add(c.text)) {
                out.add(IndexedCandidate(c, i))
            }
        }
        return out
    }

    /**
     * Fast O(1) eligibility check telling [RimeInputEngine] whether the current Rime snapshot
     * can benefit from an asynchronous neural rerank / beam pass (avoids scheduling background
     * work on exact dictionary hits, single characters, or fixed-order mode).
     */
    fun isNeuralRefinementEligible(
        rimeCandidateMeta: List<RimeCandidate>,
        isFixedCandidateOrder: Boolean,
        hasBeamSlots: Boolean,
        hasNeuralScorer: Boolean,
        hasNeuralBeamDecoder: Boolean,
        beamSlotCount: Int = 0
    ): Boolean {
        if (isFixedCandidateOrder || rimeCandidateMeta.isEmpty()) return false
        val lead = rimeCandidateMeta[0]
        val effectiveSlots = if (beamSlotCount > 0) beamSlotCount else if (hasBeamSlots) Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES else 0
        if (hasBeamSlots && hasNeuralBeamDecoder && isLeadCandidateEligibleForBeam(lead, effectiveSlots)) {
            return true
        }
        if (!lead.isSentence || !lead.isFullCoverage) return false
        if (!hasNeuralScorer) return false
        var fullSentenceCount = 0
        val limit = minOf(MAX_NEURAL_SCAN_WINDOW, rimeCandidateMeta.size)
        for (i in 0 until limit) {
            val meta = rimeCandidateMeta[i]
            if (meta.isSentence && meta.isFullCoverage && meta.text.length >= 2) {
                fullSentenceCount++
                if (fullSentenceCount >= 2) return true
            }
        }
        return false
    }

    internal fun isLeadCandidateEligibleForBeam(
        leadMeta: RimeCandidate,
        beamSlotCount: Int
    ): Boolean {
        if (leadMeta.isSentence && leadMeta.isFullCoverage) return true
        // Long sentences (5+ syllables, e.g. 12-char `完全不知到这个人在说什么`) cannot be a regular
        // 2-4 char dictionary hotword; allow beam rescue when Rime covered all slots even if flagged
        // as user_phrase/completion instead of sentence.
        if (beamSlotCount >= LONG_SENTENCE_BEAM_MIN_SLOTS) {
            val textLen = leadMeta.text.length
            if (leadMeta.isFullCoverage && textLen >= LONG_SENTENCE_BEAM_MIN_SLOTS) {
                return true
            }
            if (textLen == beamSlotCount && leadMeta.text.all { it.code >= 0x3400 }) {
                return true
            }
        }
        return false
    }

    internal fun computeMeanSlotPrior(
        text: String,
        beamSlotCharLists: List<String>?,
        beamSlotPriors: List<FloatArray>?
    ): Float {
        if (beamSlotCharLists == null || beamSlotPriors == null) return 0f
        if (beamSlotCharLists.size != beamSlotPriors.size || text.length != beamSlotCharLists.size) {
            return 0f
        }
        var sum = 0f
        for (i in text.indices) {
            val slotChars = beamSlotCharLists[i]
            val slotPriors = beamSlotPriors[i]
            val charIdx = slotChars.indexOf(text[i])
            if (charIdx in slotPriors.indices) {
                sum += slotPriors[charIdx]
            }
        }
        return sum / text.length.toFloat()
    }

    companion object {
        const val WINDOW_SIZE: Int = 12
        const val LONG_SENTENCE_BEAM_MIN_SLOTS: Int = 5
        const val MAX_NEURAL_CANDIDATES: Int = 6
        const val MAX_FUSED_MISSING_RIME_SENTENCES: Int = 2
        const val MAX_MERGED_SENTENCES: Int = 8
        const val MAX_NEURAL_SCAN_WINDOW: Int = 10
        const val BASE_RANK_SCORE: Int = 100
        const val RANK_STEP_PENALTY: Int = 12
        const val MAX_CONTEXT_BOOST: Int = 42

        fun baseScore(rank: Int): Int = BASE_RANK_SCORE - rank * RANK_STEP_PENALTY

        fun defaultNeuralScorer(): NeuralSentenceScorer = object : NeuralSentenceScorer {
            override fun scoreSentences(precedingContext: String, sentences: List<String>): FloatArray {
                return if (!NeuralRerankerBridge.isLoaded()) FloatArray(0)
                else NeuralRerankerBridge.scoreCandidates(precedingContext, sentences, exactLogZ = false)
            }

            override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray {
                return if (!NeuralRerankerBridge.isLoaded()) FloatArray(0)
                else NeuralRerankerBridge.scoreCandidates(precedingContext, sentences, exactLogZ = true)
            }
        }

        fun defaultNeuralBeamDecoder(): NeuralBeamDecoder = object : NeuralBeamDecoder {
            override fun decodeSlots(precedingContext: String, slotCharLists: List<String>): List<NeuralBeamCandidate> {
                return if (!NeuralRerankerBridge.isLoaded()) emptyList()
                else NeuralRerankerBridge.beamDecodeSlots(precedingContext, slotCharLists)
            }

            override fun decodeSlotsWithPriors(
                precedingContext: String,
                slotCharLists: List<String>,
                slotPriors: List<FloatArray>?
            ): List<NeuralBeamCandidate> {
                return decodeSlotsWithPriorsAndBridges(
                    precedingContext = precedingContext,
                    slotCharLists = slotCharLists,
                    slotPriors = slotPriors,
                    bridgeWords = null
                )
            }

            override fun decodeSlotsWithPriorsAndBridges(
                precedingContext: String,
                slotCharLists: List<String>,
                slotPriors: List<FloatArray>?,
                bridgeWords: List<String>?
            ): List<NeuralBeamCandidate> {
                return if (!NeuralRerankerBridge.isLoaded()) emptyList()
                else NeuralRerankerBridge.beamDecodeSlots(
                    precedingContext = precedingContext,
                    slotCharLists = slotCharLists,
                    slotPriors = slotPriors,
                    bridgeWords = bridgeWords
                )
            }
        }

        /**
         * Creates the default production [ContextMatchScorer] combining personal L2 [PredictionStore]
         * and local L1 [StaticPredictor] via `max(L2, L1)` (never additive, preventing double counting).
         */
        fun defaultScorer(
            predictionStore: PredictionStore,
            staticPredictor: StaticPredictor
        ): ContextMatchScorer {
            return ContextMatchScorer { prevPrevWord, prevWord, candidates ->
                val result = HashMap<String, Int>(candidates.size)
                val l1List = staticPredictor.predictWords(prevWord, limit = 12)
                val l1ScoreByWord = if (l1List.isNotEmpty()) {
                    HashMap<String, Int>(l1List.size * 2).also { map ->
                        l1List.forEachIndexed { rank, w ->
                            // Top static predictions score 26 down to 18
                            val score = (26 - rank).coerceAtLeast(18)
                            map.putIfAbsent(w, score)
                        }
                    }
                } else {
                    emptyMap()
                }

                for (cand in candidates) {
                    if (cand.isEmpty() || cand == prevWord || !PredictionStore.isValidWord(cand)) continue
                    val l1Score = l1ScoreByWord[cand] ?: 0
                    var l2Score = 0
                    if (!prevPrevWord.isNullOrEmpty()) {
                        val tri = predictionStore.getTrigramCount(prevPrevWord, prevWord, cand)
                        if (tri > 0) {
                            l2Score = MAX_CONTEXT_BOOST
                        }
                    }
                    if (l2Score == 0) {
                        val bi = predictionStore.getBigramCount(prevWord, cand)
                        if (bi > 0) {
                            // Smooth logarithmic ramp: count=1 -> 20, count=2 -> 24, count=5 -> 30, cap at 36
                            l2Score = (20 + (ln(bi.toDouble()) * 6.0).toInt()).coerceIn(20, 36)
                        }
                    }
                    val merged = maxOf(l2Score, l1Score)
                    if (merged > 0) {
                        result[cand] = merged
                    }
                }
                result
            }
        }
    }
}
