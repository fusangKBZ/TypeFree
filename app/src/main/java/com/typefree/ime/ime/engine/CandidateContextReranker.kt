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

    /**
     * Optional hook allowing exact-`logZ` scores already produced by [NeuralBeamDecoder]
     * to be seeded into a scoped cache so downstream fusion ([Flypy14CandidateFusion]) reuses
     * them instead of running redundant full Transformer + `logZ` passes.
     */
    fun seedExactScore(
        precedingContext: String,
        sentence: String,
        exactScore: Float
    ) = Unit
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
 *   2. Uses a separate, wider window for single Hanzi.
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
        beamBridgeWords: List<String>? = null,
        precedingContextOverride: String? = null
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
            precedingContextOverride = precedingContextOverride,
            neuralScorer = neuralScorer,
            beamSlotCharLists = beamSlotCharLists,
            beamSlotPriors = beamSlotPriors,
            beamBridgeWords = beamBridgeWords,
            neuralBeamDecoder = neuralBeamDecoder
        )
        if (neuralReranked != null) {
            return balanceWordsAndSingleChars(neuralReranked, rimeCandidateMeta)
        }
        if (rimeCandidates.size == 1) {
            return listOf(IndexedCandidate(rimeCandidates[0], 0))
        }

        val cleanPrev = prevWord?.trim().orEmpty()
        val hasValidContext = contextScorer != null && cleanPrev.isNotEmpty() && PredictionStore.isValidWord(cleanPrev)
        val hasDomainHeat = domainHeatTracker.hasAnyActiveHeat()
        if (!hasValidContext && !hasDomainHeat) {
            val baseList = rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
            return balanceWordsAndSingleChars(baseList, rimeCandidateMeta)
        }
        val first = rimeCandidates.first().text
        if (first.length == 1 && LocalHanziPinyinConverter.isPureHanzi(first)) {
            val base = rimeCandidates.mapIndexed { n, item -> IndexedCandidate(item, n) }.toMutableList()
            val window = (0 until minOf(60, base.size)).filter {
                val text = base[it].candidate.text
                (text.length == 1 || it < WINDOW_SIZE) && LocalHanziPinyinConverter.isPureHanzi(text)
            }
            val scores = if (hasValidContext) contextScorer!!.scoreCandidates(
                prevPrevWord, cleanPrev, window.map { base[it].candidate.text }
            ) else emptyMap()
            // A prefix like 北京 + da can have a better phrase completion (大学).
            val slots = window.filter {
                val text = base[it].candidate.text
                text.length == 1 || (scores[text] ?: 0) > 0 || domainHeatTracker.scoreBoostFor(text) > 0
            }
            val hasAnyContextualSignal = slots.any { n ->
                val word = base[n].candidate.text
                (scores[word] ?: 0) > 0 || domainHeatTracker.scoreBoostFor(word) > 0
            }
            if (!hasAnyContextualSignal) {
                return base
            }
            // Keep the native winner unless there is actual contextual evidence.
            // Guard empty reading (e.g. 26-key polyphones with blank comment) so charMaxWeight never
            // scrambles polyphone readings.
            val sorted = slots.map { n ->
                val word = base[n].candidate.text
                val reading = rimeCandidateMeta?.getOrNull(n)?.comment?.trim().orEmpty()
                val freq = if (word.length == 1 && reading.isNotEmpty()) {
                    Flypy14SlotCharIndex.shared.frequencyFor(word[0], reading)
                } else {
                    0
                }
                val prior = ln(1.0 + freq.coerceAtLeast(0)).coerceAtMost(17.0) * 0.55
                val context = (scores[word] ?: 0).coerceIn(0, MAX_CONTEXT_BOOST) + domainHeatTracker.scoreBoostFor(word)
                val penalty = 5.0 * ln(n + 1.0) + 0.32 * n
                base[n] to (prior + context - penalty + if (n == 0) 7.0 else 0.0)
            }.sortedByDescending { it.second }
            slots.forEachIndexed { j, n -> base[n] = sorted[j].first }
            return base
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
            val baseList = rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
            return balanceWordsAndSingleChars(baseList, rimeCandidateMeta)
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
        return balanceWordsAndSingleChars(out, rimeCandidateMeta)
    }

    private fun tryNeuralSentenceRerank(
        rimeCandidates: List<FlypyCandidate>,
        rimeCandidateMeta: List<RimeCandidate>?,
        prevPrevWord: String?,
        prevWord: String?,
        precedingContextOverride: String? = null,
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

        val normalizedOverride = precedingContextOverride
            ?.trimEnd()
            ?.takeIf { it.isNotEmpty() }
            ?.takeLast(MAX_NEURAL_CONTEXT_CHARS)
        val precedingContext = normalizedOverride ?: buildString {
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
            val expectedLen = beamSlotCharLists.size
            neuralBeamDecoder.decodeSlotsWithPriorsAndBridges(
                precedingContext,
                beamSlotCharLists,
                beamSlotPriors,
                beamBridgeWords
            )
                .filter {
                    it.text.length == expectedLen &&
                        it.text.length >= 2 &&
                        LocalHanziPinyinConverter.isPureHanzi(it.text) &&
                        it.meanScore.isFinite()
                }
        } else {
            emptyList()
        }

        if (beamCandidates.isNotEmpty()) {
            return fuseBeamAndRimeSentences(
                rimeCandidates = rimeCandidates,
                rimeCandidateMeta = rimeCandidateMeta,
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
        rimeCandidateMeta: List<RimeCandidate>,
        sentenceIndices: List<Int>,
        sentenceTexts: List<String>,
        beamCandidates: List<NeuralBeamCandidate>,
        precedingContext: String,
        neuralScorer: NeuralSentenceScorer?,
        beamSlotCharLists: List<String>?,
        beamSlotPriors: List<FloatArray>?
    ): List<IndexedCandidate> {
        val rimeIndexByText = HashMap<String, Int>(rimeCandidates.size * 2)
        val partialCoverageTexts = HashSet<String>(rimeCandidates.size)
        for (i in rimeCandidates.indices) {
            val text = rimeCandidates[i].text
            rimeIndexByText.putIfAbsent(text, i)
            if (rimeCandidateMeta.getOrNull(i)?.isFullCoverage == false) {
                partialCoverageTexts.add(text)
            }
        }

        val scoreByText = LinkedHashMap<String, Float>(beamCandidates.size + sentenceTexts.size)
        for (bc in beamCandidates) {
            // Never promote a partial-coverage Rime candidate as a synthetic full sentence.
            val existingIdx = rimeIndexByText[bc.text]
            if (existingIdx != null && rimeCandidateMeta.getOrNull(existingIdx)?.isFullCoverage == false) {
                continue
            }
            if (existingIdx == null && bc.text in partialCoverageTexts) {
                continue
            }
            val prev = scoreByText[bc.text]
            if (prev == null || bc.meanScore > prev) {
                scoreByText[bc.text] = bc.meanScore
                if (neuralScorer != null && bc.meanScore.isFinite()) {
                    val meanPrior = computeMeanSlotPrior(bc.text, beamSlotCharLists, beamSlotPriors)
                    val pureExactScore = bc.meanScore - meanPrior
                    if (pureExactScore.isFinite()) {
                        neuralScorer.seedExactScore(precedingContext, bc.text, pureExactScore)
                    }
                }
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
            val rimeScores = runCatching {
                neuralScorer.scoreSentencesExact(precedingContext, missingRimeTexts)
            }.getOrNull()
            if (rimeScores != null && rimeScores.size == missingRimeTexts.size) {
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
        val overflowSentences = ArrayList<IndexedCandidate>(MAX_MERGED_SENTENCES)
        val cap = minOf(MAX_MERGED_SENTENCES, merged.size)
        var frontSentenceCount = 0
        for (i in 0 until cap) {
            val m = merged[i]
            if (!emittedTexts.add(m.text)) continue
            val cand = if (m.originalRimeIndex >= 0) {
                rimeCandidates[m.originalRimeIndex]
            } else {
                FlypyCandidate(text = m.text, codeHint = "")
            }
            val item = IndexedCandidate(cand, m.originalRimeIndex)
            if (frontSentenceCount < MAX_FRONT_SENTENCES) {
                out.add(item)
                frontSentenceCount++
            } else {
                overflowSentences.add(item)
            }
        }

        // Surface shorter words and single characters immediately after Top-2 full sentences
        val extraRimeSentences = ArrayList<IndexedCandidate>(4)
        for (i in rimeCandidates.indices) {
            val c = rimeCandidates[i]
            if (!emittedTexts.add(c.text)) continue
            val meta = rimeCandidateMeta.getOrNull(i)
            val isFullSentence = meta != null && meta.isSentence && meta.isFullCoverage
            if (isFullSentence) {
                extraRimeSentences.add(IndexedCandidate(c, i))
            } else {
                out.add(IndexedCandidate(c, i))
            }
        }
        out.addAll(overflowSentences)
        out.addAll(extraRimeSentences)
        return out
    }

    /**
     * Prevents candidate-bar flooding so users can quickly reach 2–4 char words and single
     * characters without scrolling past 4–8 near-duplicate sentences or dozens of 2-char collisions:
     * 1. Caps leading full-coverage assembled sentences to [MAX_FRONT_SENTENCES] (2), moving
     *    overflow sentences behind shorter words & single characters.
     * 2. On multi-character compositions (`leadLen >= 2`), if slots 0..3 contain zero single-char
     *    Hanzi candidates while later Rime slots do, promotes up to [PROMOTED_SINGLE_CHAR_COUNT] (2)
     *    highest-ranked single characters right after slot #4 (index 4), strictly preserving each
     *    candidate's native `originalRimeIndex` for partial selection and user-dict learning.
     */
    internal fun balanceWordsAndSingleChars(
        items: List<IndexedCandidate>,
        rimeCandidateMeta: List<RimeCandidate>?
    ): List<IndexedCandidate> {
        if (items.size < 3) return items

        // Pass 1: Keep at most MAX_FRONT_SENTENCES leading full-coverage assembled sentences
        val afterSentenceCap = if (rimeCandidateMeta != null && rimeCandidateMeta.isNotEmpty()) {
            val frontSentences = ArrayList<IndexedCandidate>(MAX_FRONT_SENTENCES)
            val nonSentences = ArrayList<IndexedCandidate>(items.size)
            val overflowSentences = ArrayList<IndexedCandidate>(4)
            var leadingSentenceBlock = true
            for (item in items) {
                val meta = if (item.originalRimeIndex in rimeCandidateMeta.indices) {
                    rimeCandidateMeta[item.originalRimeIndex]
                } else {
                    null
                }
                val isAssembledSentence = meta != null && meta.isSentence && meta.isFullCoverage
                if (leadingSentenceBlock && isAssembledSentence) {
                    if (frontSentences.size < MAX_FRONT_SENTENCES) {
                        frontSentences.add(item)
                    } else {
                        overflowSentences.add(item)
                    }
                } else {
                    leadingSentenceBlock = false
                    nonSentences.add(item)
                }
            }
            if (overflowSentences.isNotEmpty() && nonSentences.isNotEmpty()) {
                val rebuilt = ArrayList<IndexedCandidate>(items.size)
                rebuilt.addAll(frontSentences)
                rebuilt.addAll(nonSentences)
                rebuilt.addAll(overflowSentences)
                rebuilt
            } else {
                items
            }
        } else {
            items
        }

        // Pass 2: Guarantee top single-character accessibility on multi-char inputs without disturbing ranks 0..3
        return promoteAccessibleSingleChars(afterSentenceCap)
    }

    internal fun promoteAccessibleSingleChars(
        items: List<IndexedCandidate>
    ): List<IndexedCandidate> {
        if (items.size <= SINGLE_CHAR_PROMOTE_ANCHOR) return items
        val leadText = items[0].candidate.text
        if (leadText.length < 2 || !LocalHanziPinyinConverter.isPureHanzi(leadText)) {
            return items
        }

        val hasSingleCharInAnchor = (0 until SINGLE_CHAR_PROMOTE_ANCHOR).any { idx ->
            val t = items[idx].candidate.text
            t.length == 1 && LocalHanziPinyinConverter.isPureHanzi(t)
        }
        if (hasSingleCharInAnchor) return items

        val promotedIndices = ArrayList<Int>(PROMOTED_SINGLE_CHAR_COUNT)
        for (idx in SINGLE_CHAR_PROMOTE_ANCHOR until items.size) {
            val item = items[idx]
            val t = item.candidate.text
            if (item.originalRimeIndex >= 0 && t.length == 1 && LocalHanziPinyinConverter.isPureHanzi(t)) {
                promotedIndices.add(idx)
                if (promotedIndices.size >= PROMOTED_SINGLE_CHAR_COUNT) break
            }
        }
        if (promotedIndices.isEmpty()) return items

        val promotedSet = promotedIndices.toHashSet()
        val finalList = ArrayList<IndexedCandidate>(items.size)
        for (idx in 0 until SINGLE_CHAR_PROMOTE_ANCHOR) {
            finalList.add(items[idx])
        }
        for (idx in promotedIndices) {
            finalList.add(items[idx])
        }
        for (idx in SINGLE_CHAR_PROMOTE_ANCHOR until items.size) {
            if (idx !in promotedSet) {
                finalList.add(items[idx])
            }
        }
        return finalList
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
        if (beamSlotCharLists == null || text.length != beamSlotCharLists.size) {
            return 0f
        }
        val alignedPriors = beamSlotPriors?.takeIf { it.size == beamSlotCharLists.size }
        var sum = 0f
        for (i in text.indices) {
            val slotChars = beamSlotCharLists[i]
            val charIdx = slotChars.indexOf(text[i])
            if (charIdx >= 0) {
                if (alignedPriors != null && charIdx in alignedPriors[i].indices) {
                    sum += alignedPriors[i][charIdx]
                }
            } else if (slotChars.isNotEmpty()) {
                // Smooth penalty strictly below Flypy14SlotCharIndex.SOFT_PRIOR_FLOOR (-2.5f) so
                // characters pruned out of the top-80/100 beam slot never outscore rare in-slot chars.
                sum += PRUNED_CHAR_SLOT_PRIOR_PENALTY
            }
        }
        return sum / text.length.toFloat()
    }

    companion object {
        const val PRUNED_CHAR_SLOT_PRIOR_PENALTY: Float = -2.8f
        const val WINDOW_SIZE: Int = 12
        const val LONG_SENTENCE_BEAM_MIN_SLOTS: Int = 5
        const val MAX_NEURAL_CANDIDATES: Int = 6
        const val MAX_FUSED_MISSING_RIME_SENTENCES: Int = 2
        const val MAX_MERGED_SENTENCES: Int = 8
        const val MAX_FRONT_SENTENCES: Int = 2
        const val SINGLE_CHAR_PROMOTE_ANCHOR: Int = 4
        const val PROMOTED_SINGLE_CHAR_COUNT: Int = 2
        const val MAX_NEURAL_SCAN_WINDOW: Int = 10
        const val BASE_RANK_SCORE: Int = 100
        const val RANK_STEP_PENALTY: Int = 12
        const val MAX_CONTEXT_BOOST: Int = 42
        const val MAX_NEURAL_CONTEXT_CHARS: Int = 64
        const val TRIGRAM_BASE_BOOST: Int = 26
        const val BIGRAM_BASE_BOOST: Int = 20
        const val MAX_BIGRAM_BOOST: Int = 36
        const val MAX_PREFIX_CONTEXT_BOOST: Int = 14
        const val MIN_DECAYED_CONTEXT_SCORE: Double = 0.35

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
         * (with 30-day recency decay and smooth logarithmic trigram/bigram ramps) and local L1
         * [StaticPredictor] via `max(L2, L1)` (never additive, preventing double counting), plus
         * bounded prefix-match affinity for 3+ char phrases.
         */
        fun defaultScorer(
            predictionStore: PredictionStore,
            staticPredictor: StaticPredictor,
            nowMsProvider: () -> Long = { System.currentTimeMillis() }
        ): ContextMatchScorer {
            return ContextMatchScorer { prevPrevWord, prevWord, candidates ->
                val nowMs = nowMsProvider()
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
                        val triScore = predictionStore.getTrigramDecayedScore(prevPrevWord, prevWord, cand, nowMs)
                        if (triScore >= MIN_DECAYED_CONTEXT_SCORE) {
                            l2Score = if (triScore >= 1.0) {
                                // Smooth logarithmic ramp: decayed=1.0 -> 26, 3.0 -> 34, cap at 42
                                (TRIGRAM_BASE_BOOST + (ln(triScore) * 8.0).toInt())
                                    .coerceIn(TRIGRAM_BASE_BOOST, MAX_CONTEXT_BOOST)
                            } else {
                                (TRIGRAM_BASE_BOOST * triScore).toInt().coerceAtLeast(1)
                            }
                        }
                    }
                    if (l2Score == 0) {
                        val biScore = predictionStore.getBigramDecayedScore(prevWord, cand, nowMs)
                        if (biScore >= MIN_DECAYED_CONTEXT_SCORE) {
                            l2Score = if (biScore >= 1.0) {
                                // Smooth logarithmic ramp: decayed=1.0 -> 20, 2.0 -> 24, 5.0 -> 30, cap at 36
                                (BIGRAM_BASE_BOOST + (ln(biScore) * 6.0).toInt())
                                    .coerceIn(BIGRAM_BASE_BOOST, MAX_BIGRAM_BOOST)
                            } else {
                                (BIGRAM_BASE_BOOST * biScore).toInt().coerceAtLeast(1)
                            }
                        }
                    }
                    var merged = maxOf(l2Score, l1Score)
                    if (merged == 0 && cand.length >= 3 && LocalHanziPinyinConverter.isPureHanzi(cand)) {
                        val prefix2 = cand.substring(0, 2)
                        val pL1 = l1ScoreByWord[prefix2] ?: 0
                        val pBi = predictionStore.getBigramDecayedScore(prevWord, prefix2, nowMs)
                        val pL2 = if (pBi >= 1.0) {
                            (BIGRAM_BASE_BOOST + (ln(pBi) * 6.0).toInt()).coerceIn(BIGRAM_BASE_BOOST, MAX_BIGRAM_BOOST)
                        } else {
                            0
                        }
                        val bestPrefix = maxOf(pL1, pL2)
                        if (bestPrefix > 0) {
                            merged = (bestPrefix * 6 / 10).coerceAtMost(MAX_PREFIX_CONTEXT_BOOST)
                        }
                    }
                    if (merged > 0) {
                        result[cand] = merged
                    }
                }
                result
            }
        }
    }
}
