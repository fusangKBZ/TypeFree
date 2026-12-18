package com.typefree.ime.ime.engine

import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate

/**
 * P6.1 instant single-Hanzi contextual ranker for 14-key Xiaohe 2-key ambiguous syllables.
 *
 * Pure in-memory rerank reusing [Flypy14Decoder]'s already-loaded LM tables without touching
 * decoder frames, disk I/O, or Rime JNI. Reorders only native full-coverage single-Hanzi
 * candidates within the first-screen top-10 window while leaving all other positions and
 * original input containers untouched.
 */
internal object Flypy14InstantRanker {

    private const val WINDOW_SIZE: Int = SingleCharNeuralReranker.DEFAULT_WINDOW_SIZE
    private const val LEAD_STABILITY_BONUS: Int = 9

    fun rank(
        decoder: Flypy14Decoder?,
        rawCode: String,
        context: String?,
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        meta: List<RimeCandidate>
    ): Pair<List<FlypyCandidate>, IntArray> {
        if (decoder == null || candidates.size < 2 || indices.size < 2 || meta.isEmpty()) {
            return candidates to indices
        }
        if (!SingleCharNeuralReranker.isEligibleRawCode(rawCode)) {
            return candidates to indices
        }

        val trimmedContext = context?.trimEnd().orEmpty()
        if (trimmedContext.isEmpty() || trimmedContext.last() !in '\u3400'..'\u9fff') {
            return candidates to indices
        }

        val slots = SingleCharNeuralReranker.slots(
            candidates = candidates,
            indices = indices,
            meta = meta,
            rawCode = rawCode,
            windowSize = WINDOW_SIZE
        )
        if (slots.size < 2) return candidates to indices

        val scores = IntArray(slots.size) { i ->
            val pos = slots[i]
            val ch = candidates[pos].text[0]
            decoder.instantCharCost(trimmedContext, ch) + pos -
                if (pos == 0) LEAD_STABILITY_BONUS else 0
        }

        val order = slots.indices.sortedWith(
            compareBy<Int> { scores[it] }.thenBy { it }
        )
        if (order.indices.all { order[it] == it }) {
            return candidates to indices
        }

        val reorderedCandidates = candidates.toMutableList()
        val reorderedIndices = indices.copyOf()
        for (i in slots.indices) {
            val dst = slots[i]
            val src = slots[order[i]]
            reorderedCandidates[dst] = candidates[src]
            reorderedIndices[dst] = indices[src]
        }
        return reorderedCandidates to reorderedIndices
    }
}
