package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot

/**
 * Contextual neural reranker for 14-key Xiaohe single-syllable (2-key) inputs.
 *
 * Reorders ONLY native full-coverage single-Hanzi candidates, keeping English words,
 * punctuation, multi-char phrases, personal-preference anchors, tail items, and every
 * native Rime index intact.
 *
 * - P2 ([refine]): bounded first-screen window (default top 10).
 * - P3.0 ([refineExpandedPool]): preserves top-10 eligible order, appends remaining
 *   current-page and deeper native eligible single-Hanzi up to [MAX_POOL_SIZE] (48),
 *   scores in one exact pass, lets top [TOP1_COMPETE_LIMIT] (24) compete for rank 0
 *   with a [TOP1_DISPLACE_MARGIN] (1.0) guard over reconstructed P2 top-1, and sorts
 *   the remaining pool by 48-pool score.
 */
internal object SingleCharNeuralReranker {

    const val DEFAULT_WINDOW_SIZE: Int = 10
    const val MAX_POOL_SIZE: Int = 48
    const val TOP1_COMPETE_LIMIT: Int = 24
    private const val RANK_PENALTY_STEP: Float = 0.08f
    private const val POOL_RANK_PENALTY_STEP: Float = 0.025f
    private const val LEAD_STABILITY_BONUS: Float = 0.25f
    private const val TOP1_DISPLACE_MARGIN: Float = 1.0f

    internal data class ExpandedPoolRefinement(
        val candidates: List<FlypyCandidate>,
        val indices: IntArray,
        val usedExpandedSnapshot: Boolean
    )

    private data class PoolEntry(
        val candidate: FlypyCandidate,
        val rimeIndex: Int
    )

    private val separators = Regex("[ ']+")

    private fun normalizeReading(comment: String): String =
        comment.trim().lowercase().replace(separators, " ")

    private fun isHanziChar(ch: Char): Boolean = ch in '\u3400'..'\u9FFF'

    private fun isEligibleNativeSingleChar(
        text: String,
        meta: RimeCandidate,
        validSyllables: Set<String>,
        protectedText: String?
    ): Boolean {
        if (text.length != 1 || !LocalHanziPinyinConverter.isPureHanzi(text)) return false
        if (protectedText != null && text == protectedText) return false
        if (meta.text != text || !meta.isFullCoverage) return false
        val reading = normalizeReading(meta.comment)
        if (reading.isNotEmpty() && reading !in validSyllables) return false
        return true
    }

    private fun has8105ReadingForSlot(
        rawCode: String,
        text: String,
        slotIndex: Flypy14SlotCharIndex,
        priorLookup: Pair<String, FloatArray>?
    ): Boolean {
        if (slotIndex.readingForCandidate(rawCode, text) != null) return true
        return priorLookup != null && priorLookup.first.indexOf(text[0]) >= 0
    }

    private fun isEligibleExpandedAddition(
        text: String,
        rawCode: String,
        slotIndex: Flypy14SlotCharIndex?,
        priorLookup: Pair<String, FloatArray>?,
        isKnownChar: (Char) -> Boolean?
    ): Boolean {
        val known = runCatching { isKnownChar(text[0]) }.getOrNull()
        if (known == false) return false
        if (slotIndex != null && slotIndex.isLoaded) {
            if (known != true) return false
            return has8105ReadingForSlot(rawCode, text, slotIndex, priorLookup)
        }
        return true
    }

    /**
     * Validates that a deeper [RimeContextSnapshot] belongs to the exact same composition
     * and preserves the entire [baseSnapshot] candidate prefix before using it to expand
     * the single-char rerank pool.
     */
    fun isValidExpandedSnapshot(
        baseSnapshot: RimeContextSnapshot,
        expandedSnapshot: RimeContextSnapshot,
        expectedRawCode: String
    ): Boolean {
        if (expectedRawCode.isEmpty()) return false
        if (expandedSnapshot.candidates.size <= baseSnapshot.candidates.size) return false
        if (expandedSnapshot.rawInput.isNotEmpty() && expandedSnapshot.rawInput != expectedRawCode) {
            return false
        }
        if (baseSnapshot.rawInput.isNotEmpty() && expandedSnapshot.rawInput != baseSnapshot.rawInput) {
            return false
        }
        if (baseSnapshot.preedit.isNotEmpty() &&
            expandedSnapshot.preedit.isNotEmpty() &&
            expandedSnapshot.preedit != baseSnapshot.preedit
        ) {
            return false
        }
        val (inCompPrefix, _) = T9PinyinHelper.splitRimePreedit(
            expandedSnapshot.preedit.ifEmpty { expectedRawCode }
        )
        if (inCompPrefix.isNotEmpty()) return false
        for (i in baseSnapshot.candidates.indices) {
            if (expandedSnapshot.candidates[i] != baseSnapshot.candidates[i]) {
                return false
            }
        }
        return true
    }

    fun hasUsableChineseContext(context: String?): Boolean {
        if (context.isNullOrBlank()) return false
        val trimmed = context.trimEnd().takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
        return trimmed.any(::isHanziChar)
    }

    /**
     * Eligible iff [rawCode] is exactly one complete 14-key Xiaohe syllable (2 chars, no `'`),
     * contains at least one ambiguous dual-key token (protecting all-lowercase exact swipes),
     * and maps to at least one valid Mandarin syllable.
     */
    fun isEligibleRawCode(rawCode: String): Boolean {
        if (rawCode.length != 2) return false
        val c0 = rawCode[0]
        val c1 = rawCode[1]
        if (!Flypy14KeyHelper.isFlypy14InputChar(c0) || !Flypy14KeyHelper.isFlypy14InputChar(c1)) {
            return false
        }
        if (!Flypy14KeyHelper.isAmbiguousToken(c0) && !Flypy14KeyHelper.isAmbiguousToken(c1)) {
            return false
        }
        return Flypy14KeyHelper.validSyllablesForSlot(rawCode).isNotEmpty()
    }

    fun slots(
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        meta: List<RimeCandidate>,
        rawCode: String,
        protectedText: String? = null,
        windowSize: Int = DEFAULT_WINDOW_SIZE
    ): List<Int> {
        if (!isEligibleRawCode(rawCode) || windowSize < 2) return emptyList()
        val validSyllables = Flypy14KeyHelper.validSyllablesForSlot(rawCode).toHashSet()
        if (validSyllables.isEmpty()) return emptyList()

        val limit = minOf(windowSize, candidates.size, indices.size)
        val out = ArrayList<Int>(limit)
        for (pos in 0 until limit) {
            val text = candidates[pos].text
            if (text.length != 1 || !LocalHanziPinyinConverter.isPureHanzi(text)) continue
            if (protectedText != null && text == protectedText) continue
            val rimeIdx = indices[pos]
            if (rimeIdx < 0) continue
            val itemMeta = meta.getOrNull(rimeIdx) ?: continue
            if (itemMeta.text != text || !itemMeta.isFullCoverage) continue
            val reading = normalizeReading(itemMeta.comment)
            if (reading.isNotEmpty() && reading !in validSyllables) continue
            out.add(pos)
        }
        return if (out.size >= 2) out else emptyList()
    }

    fun refine(
        context: String,
        scorer: NeuralSentenceScorer,
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        slots: List<Int>,
        rawCode: String,
        slotIndex: Flypy14SlotCharIndex? = null
    ): Pair<List<FlypyCandidate>, IntArray>? {
        if (slots.size < 2 || !hasUsableChineseContext(context) || !isEligibleRawCode(rawCode)) {
            return null
        }
        val cleanContext = context.trimEnd().takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
        val slotTexts = slots.map { candidates[it].text }
        val scores = runCatching {
            scorer.scoreSentencesExact(cleanContext, slotTexts)
        }.getOrNull() ?: return null
        if (scores.size != slots.size || scores.any { !it.isFinite() }) return null

        val priorLookup = if (slotIndex != null && slotIndex.isLoaded) {
            slotIndex.charsAndPriorsForSlot(rawCode[0], rawCode[1])
        } else {
            null
        }

        val adjusted = FloatArray(slots.size) { i ->
            val ch = slotTexts[i][0]
            val emissionPrior = if (priorLookup != null) {
                val charIdx = priorLookup.first.indexOf(ch)
                if (charIdx in priorLookup.second.indices) priorLookup.second[charIdx] else 0f
            } else {
                0f
            }
            scores[i] + emissionPrior - RANK_PENALTY_STEP * i + if (i == 0) LEAD_STABILITY_BONUS else 0f
        }

        val order = slots.indices.sortedWith(
            compareByDescending<Int> { adjusted[it] }.thenBy { it }
        )
        if (order.indices.all { order[it] == it }) return null

        val result = candidates.toMutableList()
        val mapping = indices.copyOf()
        slots.forEachIndexed { i, dst ->
            val src = slots[order[i]]
            result[dst] = candidates[src]
            mapping[dst] = indices[src]
        }
        return result to mapping
    }

    /**
     * P3.0 expanded-pool single-Hanzi neural reranker for 14-key Xiaohe:
     * - Preserves the initial order of top-10 eligible items ([baseSlots]).
     * - Appends remaining eligible native single-Hanzi from the current page and optional
     *   validated [expandedMeta], deduplicated up to [maxPoolSize] (48).
     * - Scores all pool items in a single [NeuralSentenceScorer.scoreSentencesExact] call.
     * - Computes 48-pool score `score + emissionPrior - 0.025 * rank + (if (rank == 0) 0.25 else 0)`.
     * - Reconstructs the legacy P2 top-1 over [baseSlots] using the same scores (`-0.08 * rank`),
     *   and allows only the top [TOP1_COMPETE_LIMIT] (24) to displace it when leading by at least
     *   [TOP1_DISPLACE_MARGIN] (1.0). Remaining pool items are ordered by 48-pool score.
     * - Preserves all ineligible positions, [protectedText], tail items, and native Rime mappings.
     */
    fun refineExpandedPool(
        context: String,
        scorer: NeuralSentenceScorer,
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        baseSlots: List<Int>,
        baseMeta: List<RimeCandidate>,
        rawCode: String,
        slotIndex: Flypy14SlotCharIndex? = null,
        protectedText: String? = null,
        expandedMeta: List<RimeCandidate>? = null,
        windowSize: Int = DEFAULT_WINDOW_SIZE,
        maxPoolSize: Int = MAX_POOL_SIZE,
        isKnownChar: (Char) -> Boolean? = { NeuralRerankerBridge.isKnownBmpChar(it) }
    ): ExpandedPoolRefinement? {
        if (baseSlots.size < 2 || !hasUsableChineseContext(context) ||
            !isEligibleRawCode(rawCode) || maxPoolSize < 2
        ) {
            return null
        }
        val validSyllables = Flypy14KeyHelper.validSyllablesForSlot(rawCode).toHashSet()
        if (validSyllables.isEmpty()) return null

        val effectiveMeta = expandedMeta?.takeIf { it.size > baseMeta.size } ?: baseMeta
        val hasDeeperMeta = effectiveMeta !== baseMeta

        val topLimit = minOf(windowSize, candidates.size, indices.size)
        val pageLimit = minOf(candidates.size, indices.size)
        val baseSlotSet = baseSlots.toHashSet()
        val fixedTexts = HashSet<String>()
        if (protectedText != null) fixedTexts.add(protectedText)
        for (pos in 0 until topLimit) {
            if (pos !in baseSlotSet) {
                fixedTexts.add(candidates[pos].text)
            }
        }

        val pool = ArrayList<PoolEntry>(maxPoolSize)
        val poolSlots = ArrayList<Int>(minOf(maxPoolSize, pageLimit))
        val seenPoolTexts = HashSet<String>(maxPoolSize * 2)

        for (pos in baseSlots) {
            if (pos !in 0 until pageLimit) continue
            val rimeIdx = indices[pos]
            if (rimeIdx < 0) continue
            val text = candidates[pos].text
            if (seenPoolTexts.add(text)) {
                pool.add(PoolEntry(candidates[pos], rimeIdx))
                poolSlots.add(pos)
                if (pool.size >= maxPoolSize) break
            }
        }
        val baseCount = pool.size
        if (baseCount < 2) return null

        val priorLookup = if (slotIndex != null && slotIndex.isLoaded) {
            slotIndex.charsAndPriorsForSlot(rawCode[0], rawCode[1])
        } else {
            null
        }

        for (pos in topLimit until pageLimit) {
            val text = candidates[pos].text
            if (pool.size < maxPoolSize) {
                val rimeIdx = indices[pos]
                val itemMeta = if (rimeIdx >= 0) effectiveMeta.getOrNull(rimeIdx) else null
                if (itemMeta != null &&
                    isEligibleNativeSingleChar(text, itemMeta, validSyllables, protectedText) &&
                    text !in fixedTexts &&
                    isEligibleExpandedAddition(text, rawCode, slotIndex, priorLookup, isKnownChar) &&
                    seenPoolTexts.add(text)
                ) {
                    pool.add(PoolEntry(candidates[pos], rimeIdx))
                    poolSlots.add(pos)
                    continue
                }
            }
            fixedTexts.add(text)
        }

        var deeperPoolCount = 0
        if (hasDeeperMeta && pool.size < maxPoolSize) {
            for (rimeIdx in baseMeta.size until effectiveMeta.size) {
                val rc = effectiveMeta[rimeIdx]
                if (isEligibleNativeSingleChar(rc.text, rc, validSyllables, protectedText) &&
                    rc.text !in fixedTexts &&
                    isEligibleExpandedAddition(rc.text, rawCode, slotIndex, priorLookup, isKnownChar) &&
                    seenPoolTexts.add(rc.text)
                ) {
                    pool.add(PoolEntry(FlypyCandidate(text = rc.text, codeHint = ""), rimeIdx))
                    deeperPoolCount++
                    if (pool.size >= maxPoolSize) break
                }
            }
        }

        val cleanContext = context.trimEnd().takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
        val poolTexts = pool.map { it.candidate.text }
        val scores = runCatching {
            scorer.scoreSentencesExact(cleanContext, poolTexts)
        }.getOrNull() ?: return null
        if (scores.size != pool.size || scores.any { !it.isFinite() }) return null

        val emissionPriors = FloatArray(pool.size) { i ->
            val ch = poolTexts[i][0]
            if (priorLookup != null) {
                val charIdx = priorLookup.first.indexOf(ch)
                if (charIdx in priorLookup.second.indices) priorLookup.second[charIdx] else 0f
            } else {
                0f
            }
        }

        val poolAdjusted = FloatArray(pool.size) { i ->
            scores[i] + emissionPriors[i] - POOL_RANK_PENALTY_STEP * i +
                if (i == 0) LEAD_STABILITY_BONUS else 0f
        }
        val legacyAdjusted = FloatArray(baseCount) { i ->
            scores[i] + emissionPriors[i] - RANK_PENALTY_STEP * i +
                if (i == 0) LEAD_STABILITY_BONUS else 0f
        }

        var legacyTop1 = 0
        for (i in 1 until baseCount) {
            if (legacyAdjusted[i] > legacyAdjusted[legacyTop1]) {
                legacyTop1 = i
            }
        }
        val top1Limit = minOf(TOP1_COMPETE_LIMIT, pool.size)
        var bestTop24 = 0
        for (i in 1 until top1Limit) {
            if (poolAdjusted[i] > poolAdjusted[bestTop24]) {
                bestTop24 = i
            }
        }

        val winnerIdx = if (bestTop24 == legacyTop1 ||
            poolAdjusted[bestTop24] - poolAdjusted[legacyTop1] >= TOP1_DISPLACE_MARGIN
        ) {
            bestTop24
        } else {
            legacyTop1
        }

        val remaining = pool.indices
            .filter { it != winnerIdx }
            .sortedWith(compareByDescending<Int> { poolAdjusted[it] }.thenBy { it })

        val order = ArrayList<Int>(pool.size)
        order.add(winnerIdx)
        order.addAll(remaining)
        if (order.indices.all { order[it] == it }) return null

        val result = candidates.toMutableList()
        val mapping = ArrayList<Int>(indices.size + deeperPoolCount + 16)
        for (idx in indices) mapping.add(idx)

        for (i in poolSlots.indices) {
            val dst = poolSlots[i]
            val entry = pool[order[i]]
            result[dst] = entry.candidate
            mapping[dst] = entry.rimeIndex
        }

        val usedExpanded = hasDeeperMeta && deeperPoolCount > 0
        if (usedExpanded) {
            while (mapping.size < result.size) mapping.add(-1)
            val seenResultTexts = HashSet<String>(result.size + effectiveMeta.size)
            for (c in result) seenResultTexts.add(c.text)
            for (i in poolSlots.size until order.size) {
                val entry = pool[order[i]]
                if (seenResultTexts.add(entry.candidate.text)) {
                    result.add(entry.candidate)
                    mapping.add(entry.rimeIndex)
                }
            }
            for (rimeIdx in baseMeta.size until effectiveMeta.size) {
                val rc = effectiveMeta[rimeIdx]
                if (seenResultTexts.add(rc.text)) {
                    result.add(FlypyCandidate(text = rc.text, codeHint = ""))
                    mapping.add(rimeIdx)
                }
            }
        }

        return ExpandedPoolRefinement(
            candidates = result,
            indices = mapping.toIntArray(),
            usedExpandedSnapshot = usedExpanded
        )
    }
}
