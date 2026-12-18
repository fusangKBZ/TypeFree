package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate

/**
 * Contextual neural reranker for short full-coverage phrases.
 *
 * - Default (all schemes): compares competing full-coverage 2..4 char Hanzi words sharing the
 *   exact same Pinyin reading.
 * - 14-key Xiaohe 2-syllable extension ([allowCrossReadingTwoChar]): when a 14-key code consists
 *   of exactly two complete syllables with at least one ambiguous token (no lock, no all-exact
 *   swipe), allows full-coverage 2-char Hanzi words with different legal readings matching the
 *   exact characters and syllable boundaries of [rawCode] to compete in the same round.
 */
internal object ShortPhraseReranker {
    private val separators = Regex("[ ']+")
    private const val MAX_SAME_READING_SLOTS = 6
    private const val MAX_CROSS_READING_SLOTS = 24
    private const val RANK_PENALTY = 0.18f
    private const val LEAD_PROTECT_MARGIN = 1.15f
    private const val CROSS_READING_RANK_PENALTY = 0.06f
    private const val CROSS_READING_LEAD_BONUS = 0.5f

    private fun reading(meta: RimeCandidate): String =
        meta.comment.trim().lowercase().replace(separators, " ")

    /**
     * Parses [rawCode] as two complete 14-key Xiaohe syllables (either 4 chars or 2 + `'` + 2)
     * containing at least one ambiguous dual-key token. Returns `null` for locks, all-lowercase
     * exact swipes, odd/incomplete inputs, or non-2-syllable codes.
     */
    internal fun parseFlypy14TwoCharSlots(rawCode: String): Pair<String, String>? {
        if (rawCode.isEmpty() || rawCode.startsWith(";") || rawCode.endsWith("'")) return null
        val parts = rawCode.split('\'')
        val (slot0, slot1) = when (parts.size) {
            1 -> {
                if (parts[0].length != 4) return null
                parts[0].substring(0, 2) to parts[0].substring(2, 4)
            }
            2 -> {
                if (parts[0].length != 2 || parts[1].length != 2) return null
                parts[0] to parts[1]
            }
            else -> return null
        }
        val allChars = slot0 + slot1
        if (allChars.any { !Flypy14KeyHelper.isFlypy14InputChar(it) }) return null
        if (allChars.none { Flypy14KeyHelper.isAmbiguousToken(it) }) return null
        return slot0 to slot1
    }

    fun isEligibleFlypy14TwoCharCode(rawCode: String): Boolean {
        val (slot0, slot1) = parseFlypy14TwoCharSlots(rawCode) ?: return false
        return Flypy14KeyHelper.validSyllablesForSlot(slot0).isNotEmpty() &&
            Flypy14KeyHelper.validSyllablesForSlot(slot1).isNotEmpty()
    }

    private fun matchesTwoCharReading(
        normalizedReading: String,
        valid0: Set<String>,
        valid1: Set<String>
    ): Boolean {
        if (normalizedReading.isEmpty()) return false
        val parts = normalizedReading.split(' ')
        return parts.size == 2 && parts[0] in valid0 && parts[1] in valid1
    }

    fun slots(
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        meta: List<RimeCandidate>,
        allowEmptyReading: Boolean,
        rawCode: String = "",
        allowCrossReadingTwoChar: Boolean = false
    ): List<Int> {
        val firstIndex = indices.firstOrNull() ?: return emptyList()
        if (firstIndex < 0) return emptyList()
        val first = meta.getOrNull(firstIndex) ?: return emptyList()
        if (first.isSentence || !first.isFullCoverage || first.text != candidates.firstOrNull()?.text ||
            !LocalHanziPinyinConverter.isPureHanzi(first.text)
        ) {
            return emptyList()
        }

        if (allowCrossReadingTwoChar && first.text.length == 2) {
            val pair = parseFlypy14TwoCharSlots(rawCode)
            if (pair != null) {
                val valid0 = Flypy14KeyHelper.validSyllablesForSlot(pair.first).toHashSet()
                val valid1 = Flypy14KeyHelper.validSyllablesForSlot(pair.second).toHashSet()
                if (valid0.isNotEmpty() && valid1.isNotEmpty() &&
                    matchesTwoCharReading(reading(first), valid0, valid1)
                ) {
                    val slots = ArrayList<Int>(MAX_CROSS_READING_SLOTS)
                    val limit = minOf(candidates.size, indices.size)
                    for (n in 0 until limit) {
                        val rimeIdx = indices[n]
                        if (rimeIdx < 0) continue
                        val item = meta.getOrNull(rimeIdx) ?: continue
                        if (item.isFullCoverage && !item.isSentence && item.text == candidates[n].text &&
                            item.text.length == 2 && LocalHanziPinyinConverter.isPureHanzi(item.text) &&
                            matchesTwoCharReading(reading(item), valid0, valid1)
                        ) {
                            slots.add(n)
                            if (slots.size == MAX_CROSS_READING_SLOTS) break
                        }
                    }
                    return if (slots.size > 1 && slots.first() == 0) slots else emptyList()
                }
            }
        }

        if (first.text.length !in 2..4) return emptyList()
        val sound = reading(first)
        if (sound.isEmpty() && !allowEmptyReading) return emptyList()
        val slots = ArrayList<Int>(MAX_SAME_READING_SLOTS)
        for (n in 0 until minOf(12, candidates.size, indices.size)) {
            val rimeIdx = indices[n]
            if (rimeIdx < 0) continue
            val item = meta.getOrNull(rimeIdx) ?: continue
            if (item.isFullCoverage && !item.isSentence && item.text == candidates[n].text &&
                item.text.length == first.text.length && LocalHanziPinyinConverter.isPureHanzi(item.text) &&
                reading(item) == sound
            ) {
                slots.add(n)
                if (slots.size == MAX_SAME_READING_SLOTS) break
            }
        }
        return if (slots.size > 1 && slots.first() == 0) slots else emptyList()
    }

    private fun scoreGroupedByFirstChar(
        cleanContext: String,
        scorer: NeuralSentenceScorer,
        candidates: List<FlypyCandidate>,
        slots: List<Int>
    ): FloatArray? {
        val groups = LinkedHashMap<Char, ArrayList<Int>>(slots.size)
        for (n in slots.indices) {
            val pos = slots[n]
            if (pos !in candidates.indices) return null
            val text = candidates[pos].text
            if (text.isEmpty()) return null
            groups.getOrPut(text[0]) { ArrayList(4) }.add(n)
        }
        val groupedSlotOrder = IntArray(slots.size)
        val groupedTexts = ArrayList<String>(slots.size)
        var cursor = 0
        for (group in groups.values) {
            for (n in group) {
                groupedSlotOrder[cursor++] = n
                groupedTexts.add(candidates[slots[n]].text)
            }
        }
        val groupedScores = runCatching {
            scorer.scoreSentencesExact(cleanContext, groupedTexts)
        }.getOrNull() ?: return null
        if (groupedScores.size != slots.size || groupedScores.any { !it.isFinite() }) return null
        val mapped = FloatArray(slots.size)
        for (i in groupedSlotOrder.indices) {
            mapped[groupedSlotOrder[i]] = groupedScores[i]
        }
        return mapped
    }

    fun refine(
        context: String,
        scorer: NeuralSentenceScorer,
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        slots: List<Int>,
        meta: List<RimeCandidate>? = null,
        crossReadingTwoChar: Boolean = false
    ): Pair<List<FlypyCandidate>, IntArray>? {
        if (slots.size < 2 || context.isBlank()) return null
        if (crossReadingTwoChar && !SingleCharNeuralReranker.hasUsableChineseContext(context)) {
            return null
        }
        val cleanContext = context.trimEnd().takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
        val scores = if (crossReadingTwoChar) {
            scoreGroupedByFirstChar(cleanContext, scorer, candidates, slots) ?: return null
        } else {
            runCatching {
                scorer.scoreSentencesExact(cleanContext, slots.map { candidates[it].text })
            }.getOrNull() ?: return null
        }
        if (scores.size != slots.size || scores.any { !it.isFinite() }) return null
        val adjusted = if (crossReadingTwoChar) {
            // 14-key P3.1 2-char cross-reading scoring: mean LM score - 0.06 * pos + 0.5 for rank 0.
            FloatArray(slots.size) { n ->
                val slotPos = slots[n]
                scores[n] - CROSS_READING_RANK_PENALTY * slotPos +
                    if (n == 0) CROSS_READING_LEAD_BONUS else 0f
            }
        } else {
            // Require an extra margin to displace a dictionary winner. Ties preserve the initial order.
            FloatArray(slots.size) { n ->
                val slotPos = slots[n]
                scores[n] - RANK_PENALTY * slotPos + if (n == 0) LEAD_PROTECT_MARGIN else 0f
            }
        }
        val order = scores.indices.sortedWith(compareByDescending<Int> { adjusted[it] }.thenBy { it })
        if (order.indices.all { order[it] == it }) return null
        val result = candidates.toMutableList()
        val mapping = indices.copyOf()
        slots.forEachIndexed { n, dst ->
            val src = slots[order[n]]
            result[dst] = candidates[src]
            mapping[dst] = indices[src]
        }
        return result to mapping
    }
}
