package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.DomainHeatTracker
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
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
        contextScorer: ContextMatchScorer? = null
    ): List<IndexedCandidate> {
        if (rimeCandidates.isEmpty()) return emptyList()
        if (isFixedCandidateOrder || rimeCandidates.size == 1) {
            return rimeCandidates.mapIndexed { idx, c -> IndexedCandidate(c, idx) }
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

    companion object {
        const val WINDOW_SIZE: Int = 12
        const val BASE_RANK_SCORE: Int = 100
        const val RANK_STEP_PENALTY: Int = 12
        const val MAX_CONTEXT_BOOST: Int = 42

        fun baseScore(rank: Int): Int = BASE_RANK_SCORE - rank * RANK_STEP_PENALTY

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
