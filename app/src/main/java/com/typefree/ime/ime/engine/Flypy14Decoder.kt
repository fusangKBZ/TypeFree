package com.typefree.ime.ime.engine

import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex.ResolvedBeamInputs
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate
import kotlin.math.roundToInt

/** One per engine. Lower costs win, in units of 1/6 nat. Only the current composition is cached. */
internal class Flypy14Decoder private constructor(
    private val lexicon: Flypy14Words?,
    private val graphIndexProvider: (String, Int) -> List<Flypy14CandidateGraph.ExternalWordEntry> =
        Flypy14CandidateGraph.defaultGraphIndexProvider,
    private val personalLookup: (String, Int) -> List<String> =
        Flypy14CandidateGraph.defaultPersonalLookup
) {
    private val initial = IntArray(65536) { 80 }
    private val fallback = IntArray(65536) { 80 }
    private val pairs = arrayOfNulls<String>(65536)
    private val triples = HashMap<Int, String>(56000)
    private data class Path(val text: String, val cost: Int)
    private data class Frame(val chars: String, val priors: FloatArray, val links: String,
                             val paths: List<Path>, val words: List<Flypy14Words.Word>, val tokens: String)
    private val frames = ArrayList<Frame>()
    private var history = ""

    /** Immutable read-only snapshot captured on the hot path for deferred background P4.0 graph search. */
    data class AsyncGraphRequest(
        val rawCode: String,
        val code: String,
        val tail: String,
        val input: ResolvedBeamInputs,
        val native: List<IndexedCandidate>,
        val meta: List<RimeCandidate>,
        val referenceBestCost: Int
    )

    /** Read-only background P4.0 graph search result consumed during post-P3 fusion. */
    data class AsyncGraphResult(
        val graph: Flypy14CandidateGraph.BuiltGraph,
        val paths: List<Flypy14CandidateGraph.GraphPath>,
        val referenceBestCost: Int
    )

    private fun createBoundLmScorer(boundTail: String): Flypy14CandidateGraph.LmScorer =
        object : Flypy14CandidateGraph.LmScorer {
            override fun charEmission(all: String, historyLen: Int, pos: Int, input: ResolvedBeamInputs): Int {
                val j = historyLen + pos
                val prev = if (j == 0) '\u0000' else all[j - 1]
                val row = if (j < 2) null else triples[key(all[j - 2], prev)]
                return cost(prev, row, all[j], input.bridgeWords[pos]) +
                    penalty(input.slotCharLists[pos].indexOf(all[j]), input.slotPriors[pos])
            }

            override fun stepCost(prev: Char, prevPrev: Char, ch: Char, links: String): Int {
                val row = if (prev == '\u0000' || prevPrev == '\u0000') null else triples[key(prevPrev, prev)]
                return cost(prev, row, ch, links)
            }

            override fun slotPenalty(index: Int, priors: FloatArray): Int = penalty(index, priors)

            override fun finalCost(text: String, baseCost: Int): Int =
                finalCostForHistory(text, baseCost, boundTail)
        }

    fun reset() {
        history = ""
        frames.clear()
    }

    /**
     * Pure read-only single-char LM cost conditioned on up to two trailing consecutive Hanzi
     * in [context]. Reuses the loaded tables and [cost] without mutating [history] or [frames].
     */
    internal fun instantCharCost(context: String, ch: Char): Int {
        val tail = context.takeLast(2).takeLastWhile { it in '\u3400'..'\u9fff' }
        val prev = tail.lastOrNull() ?: '\u0000'
        return cost(prev, row(tail), ch, "")
    }

    private fun lookup(row: String?, ch: Char): Int {
        if (row == null) return -1
        var lo = 0
        var hi = row.length / 2
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val c = row[2 * mid]
            if (c == ch) return row[2 * mid + 1].code - 33
            if (c < ch) lo = mid + 1 else hi = mid
        }
        return -1
    }

    private fun cost(prev: Char, row: String?, ch: Char, links: String): Int {
        if (prev == '\u0000') return initial[ch.code]
        val bi = lookup(pairs[prev.code], ch)
        val tri = lookup(row, ch)
        val base = when {
            tri >= 0 -> tri
            bi >= 0 -> bi + if (row == null) 0 else 3
            else -> fallback[ch.code] + 7
        }
        var i = 0
        while (i + 1 < links.length) {
            if (links[i] == prev && links[i + 1] == ch) return base - 5
            i += 2
        }
        return base
    }

    private fun row(prefix: String): String? = if (prefix.length < 2) null
        else triples[key(prefix[prefix.length - 2], prefix.last())]

    private fun penalty(index: Int, priors: FloatArray): Int =
        if (index < 0) 0 else index / 14 - if (index < priors.size) (priors[index] * 6).roundToInt() else 0

    private fun expand(parents: List<Path>, chars: String, priors: FloatArray, links: String): List<Path> {
        // Keep only winning edges, then materialize strings once per retained path.
        val best = LongArray(WIDTH) { Long.MAX_VALUE }
        var n = 0
        for (p in parents.indices) {
            val path = parents[p]
            val prev = path.text.lastOrNull() ?: '\u0000'
            val row = row(path.text)
            for (i in chars.indices) {
                val score = path.cost + cost(prev, row, chars[i], links) + penalty(i, priors)
                val edge = (score.toLong() shl 32) or (p.toLong() shl 16) or i.toLong()
                if (edge >= best[WIDTH - 1]) continue
                var j = minOf(n, WIDTH - 1)
                while (j > 0 && edge < best[j - 1]) {
                    best[j] = best[j - 1]
                    j--
                }
                best[j] = edge
                if (n < WIDTH) n++
            }
        }
        return List(n) {
            val edge = best[it]
            Path(parents[(edge.toInt() ushr 16)].text + chars[edge.toInt() and 65535], (edge shr 32).toInt())
        }
    }

    private fun wordCost(lm: Int, word: Flypy14Words.Word): Int {
        // Longer dictionary spans can recover a name even if its first character was pruned.
        val discount = 3 + (word.text.length - 2) * 4
        return minOf(lm, (lm + word.cost) / 2) - discount
    }

    private fun emission(all: String, i: Int, input: ResolvedBeamInputs): Int {
        val j = history.length + i
        val prev = if (j == 0) '\u0000' else all[j - 1]
        val row = if (j < 2) null else triples[key(all[j - 2], prev)]
        return cost(prev, row, all[j], input.bridgeWords[i]) +
            penalty(input.slotCharLists[i].indexOf(all[j]), input.slotPriors[i])
    }

    private fun search(code: String, input: ResolvedBeamInputs, context: String): List<Path> {
        if (history != context) {
            reset()
            history = context
        }
        var keep = 0
        while (keep < minOf(frames.size, input.slotCharLists.size)) {
            val old = frames[keep]
            if (!code.regionMatches(2 * keep, old.tokens, 0, 2) || old.chars != input.slotCharLists[keep] || old.links != input.bridgeWords[keep] ||
                !old.priors.contentEquals(input.slotPriors[keep])) break
            keep++
        }
        while (frames.size > keep) frames.removeAt(frames.lastIndex)
        for (i in keep until input.slotCharLists.size) {
            val parents = frames.lastOrNull()?.paths ?: listOf(Path(context, 0))
            val chars = input.slotCharLists[i]
            val priors = input.slotPriors[i]
            val links = input.bridgeWords[i]
            val singles = expand(parents, chars, priors, links)
            val words = lexicon?.endingAt(code, i + 1).orEmpty()
            val paths = if (words.isEmpty()) singles else {
                val proposals = ArrayList<Path>(singles)
                for (word in words) {
                    val start = i + 1 - word.text.length
                    val sources = if (start == 0) listOf(Path(context, 0)) else frames[start - 1].paths
                    for (p in 0 until minOf(6, sources.size)) {
                        val parent = sources[p]
                        val text = parent.text + word.text
                        var lm = 0
                        for (j in start..i) lm += emission(text, j, input)
                        proposals.add(Path(text, parent.cost + wordCost(lm, word)))
                    }
                }
                proposals.sortBy { it.cost }
                proposals.distinctBy { it.text }.take(WIDTH)
            }
            frames.add(Frame(chars, priors, links, paths, words, code.substring(i * 2, i * 2 + 2)))
        }
        return frames.last().paths
    }

    // Give native hypotheses the same score even if their prefixes fell outside the beam.
    private fun score(text: String, input: ResolvedBeamInputs): Int {
        val all = history + text
        val best = IntArray(text.length + 1)
        val sums = IntArray(text.length + 1)
        for (i in text.indices) {
            val ch = emission(all, i, input)
            sums[i + 1] = sums[i] + ch
            best[i + 1] = best[i] + ch
            for (word in frames[i].words) {
                val start = i + 1 - word.text.length
                if (text.startsWith(word.text, start)) {
                    best[i + 1] = minOf(best[i + 1], best[start] + wordCost(sums[i + 1] - sums[start], word))
                }
            }
        }
        return best.last()
    }

    private fun finalCost(text: String, base: Int): Int = finalCostForHistory(text, base, history)

    private fun finalCostForHistory(text: String, base: Int, hist: String): Int {
        var cost = base
        // Strong left-context evidence is most informative at a short word boundary.
        if (hist.isNotEmpty() && text.length <= 3) {
            val first = cost(hist.last(), row(hist), text[0], "")
            val second = cost(text[0], triples[key(hist.last(), text[0])], text[1], "")
            val independent = initial[text[0].code] + cost(text[0], null, text[1], "")
            cost -= ((independent - first - second).coerceIn(-8, 24) * 2) / 3
        }
        // A common conversational ending is often pruned in favour of the first half of a word.
        if (text.length >= 3 && text.last() in "吗呢吧啊哦呀啦嘛呗哇") cost -= 11
        return cost
    }

    /**
     * Thread-safe, read-only background P4.0 graph build and beam search.
     * Never reads or writes mutable decoder state (`history`/`frames`), never invokes Rime/JNI,
     * and never performs disk I/O.
     */
    fun searchGraphAsync(request: AsyncGraphRequest): AsyncGraphResult? {
        val size = request.input.slotCharLists.size
        if (size < Flypy14CandidateGraph.MIN_SUPPLEMENTAL_SYLLABLES) return null
        val graph = Flypy14CandidateGraph.build(
            code = request.code,
            input = request.input,
            native = request.native,
            meta = request.meta,
            lexicon = lexicon,
            graphIndexProvider = graphIndexProvider,
            personalLookup = personalLookup
        )
        if (!graph.hasExternalEvidence) return null
        val scorer = createBoundLmScorer(request.tail)
        val graphPaths = Flypy14CandidateGraph.search(
            graph = graph,
            input = request.input,
            history = request.tail,
            scorer = scorer
        )
        if (graphPaths.isEmpty()) return null
        val refBest = minOf(request.referenceBestCost, graphPaths.first().cost)
        return AsyncGraphResult(
            graph = graph,
            paths = graphPaths,
            referenceBestCost = refBest
        )
    }

    fun merge(
        rawCode: String,
        input: ResolvedBeamInputs,
        context: String?,
        native: List<IndexedCandidate>,
        meta: List<RimeCandidate>,
        onGraphRequest: ((AsyncGraphRequest) -> Unit)? = null
    ): List<IndexedCandidate> {
        val size = input.slotCharLists.size
        if (size < 2 || native.isEmpty()) return native
        val lead = native.first().candidate.text
        if (lead.any { it !in '\u3400'..'\u9fff' }) return native
        val tail = context.orEmpty().takeLast(2).takeLastWhile { it in '\u3400'..'\u9fff' }
        val code = Flypy14CandidateGraph.normalizeCompactCode(rawCode, size) ?: return native
        val paths = search(code, input, tail)
        if (paths.isEmpty()) return native

        val ranked = LinkedHashMap<String, Pair<IndexedCandidate, Int>>()
        val seen = HashSet<String>()
        for ((rank, entry) in native.withIndex()) {
            val text = entry.candidate.text
            if (!seen.add(text) || text.length != size) continue
            val info = meta.getOrNull(entry.originalRimeIndex) ?: continue
            if (!info.isFullCoverage || text.any { it !in '\u3400'..'\u9fff' }) continue
            val bonus = (if (info.isSentence) 4 else 10) + (if (rank == 0) 6 else 0)
            ranked[text] = entry to (finalCost(text, score(text, input)) - bonus)
        }
        val best = paths.first().cost
        for (path in paths.take(8)) {
            if (path.cost > best + 21) break
            val text = path.text.substring(tail.length)
            if (!seen.add(text)) continue
            if (size == 2 && frames.last().words.none { it.text == text }) continue
            ranked[text] = IndexedCandidate(FlypyCandidate(text, ""), -1) to finalCost(text, path.cost)
        }

        val result = ArrayList<IndexedCandidate>(native.size + 6)
        val added = HashSet<String>()
        fun add(item: IndexedCandidate) {
            if (added.add(item.candidate.text)) result.add(item)
        }
        val first = meta.getOrNull(native.first().originalRimeIndex)
        val order = ranked.values.sortedBy { it.second }
        val winner = order.firstOrNull()
        val contextualWin = size <= 3 && tail.isNotEmpty() && winner != null &&
            (size != 2 || winner.first.originalRimeIndex >= 0) &&
            winner.second + 5 < (ranked[lead]?.second ?: Int.MIN_VALUE)
        // Keep direct lexical hits unless there is clear evidence at a short word boundary.
        if (first == null || native.first().originalRimeIndex != 0 ||
            (!contextualWin && (size == 2 || !first.isSentence && first.isFullCoverage))) add(native.first())
        if (winner != null) add(winner.first)
        add(native.first())
        if (size == 2) {
            // Keep common homophones within easy reach on high-collision codes.
            for (entry in native.take(2)) {
                if (entry.candidate.text.length == size) add(entry)
            }
        }
        for ((candidate, _) in order) {
            if (result.size >= 3) break
            add(candidate)
        }
        native.getOrNull(1)?.let { add(it) }
        if (size == 2) native.getOrNull(2)?.takeIf { it.candidate.text.length == size }?.let { add(it) }
        for ((candidate, _) in order) {
            if (result.size >= 4) break
            add(candidate)
        }
        native.forEach { add(it) }
        if (size == 2 && pairFallbackEnabled && !hasStrongFullNativeWord(native, meta, size)) {
            val fallbackPairs = selectPairFallbackCandidates(paths, tail, input, added)
            if (fallbackPairs.isNotEmpty()) {
                val insertAt = minOf(PAIR_FALLBACK_INSERT_INDEX, result.size)
                result.addAll(insertAt, fallbackPairs)
            }
        }

        // Defer P4.0 graph construction & beam search off the hot keystroke path:
        // capture only an immutable read-only request for the trailing background worker.
        if (onGraphRequest != null && size >= Flypy14CandidateGraph.MIN_SUPPLEMENTAL_SYLLABLES) {
            val bestBaseText = paths.first().text.substring(tail.length)
            val bestBaseFinal = finalCostForHistory(bestBaseText, paths.first().cost, tail)
            val leadRankedCost = ranked[lead]?.second ?: Int.MAX_VALUE
            val referenceBest = minOf(bestBaseFinal, leadRankedCost)
            onGraphRequest(
                AsyncGraphRequest(
                    rawCode = rawCode,
                    code = code,
                    tail = tail,
                    input = input,
                    native = native,
                    meta = meta,
                    referenceBestCost = referenceBest
                )
            )
        }
        return result
    }

    private fun hasBridgeLink(links: String, prev: Char, ch: Char): Boolean {
        var i = 0
        while (i + 1 < links.length) {
            if (links[i] == prev && links[i + 1] == ch) return true
            i += 2
        }
        return false
    }

    private fun isKnownCommonChar(ch: Char): Boolean =
        initial[ch.code] < PAIR_FALLBACK_RARE_CHAR_COST || fallback[ch.code] < PAIR_FALLBACK_RARE_CHAR_COST

    private fun hasStrongFullNativeWord(
        native: List<IndexedCandidate>,
        meta: List<RimeCandidate>,
        size: Int
    ): Boolean {
        for (entry in native) {
            val text = entry.candidate.text
            if (text.length != size || text.any { it !in '\u3400'..'\u9fff' }) continue
            val info = meta.getOrNull(entry.originalRimeIndex) ?: continue
            if (info.isFullCoverage && !info.isSentence) return true
        }
        return false
    }

    private fun selectPairFallbackCandidates(
        paths: List<Path>,
        tail: String,
        input: ResolvedBeamInputs,
        existingTexts: Set<String>
    ): List<IndexedCandidate> {
        if (input.slotCharLists.size != 2 || paths.isEmpty()) return emptyList()
        val slot0 = input.slotCharLists[0]
        val slot1 = input.slotCharLists[1]
        val links0 = input.bridgeWords.getOrElse(0) { "" }
        val links1 = input.bridgeWords.getOrElse(1) { "" }
        val bestCost = paths.first().cost
        val candidates = ArrayList<Pair<IndexedCandidate, Int>>(PAIR_FALLBACK_MAX_COUNT)
        val localSeen = HashSet<String>()

        for (path in paths) {
            if (path.cost > bestCost + PAIR_FALLBACK_COST_MARGIN) break
            if (path.text.length != tail.length + 2) continue
            val text = path.text.substring(tail.length)
            if (text in existingTexts || !localSeen.add(text)) continue
            val c0 = text[0]
            val c1 = text[1]
            if (c0 !in '\u4e00'..'\u9fff' || c1 !in '\u4e00'..'\u9fff') continue
            if (slot0.indexOf(c0) < 0 || slot1.indexOf(c1) < 0) continue

            val pairBi = lookup(pairs[c0.code], c1)
            val pairTri = if (tail.isNotEmpty()) lookup(triples[key(tail.last(), c0)], c1) else -1
            val hasPairBridge = hasBridgeLink(links1, c0, c1)
            val hasCollocationEvidence =
                pairTri in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    pairBi in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    hasPairBridge

            val ctxBi = if (tail.isNotEmpty()) lookup(pairs[tail.last().code], c0) else -1
            val ctxTri = if (tail.length >= 2) lookup(row(tail), c0) else -1
            val hasCtxBridge = tail.isNotEmpty() && hasBridgeLink(links0, tail.last(), c0)
            val hasContextEvidence =
                ctxTri in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    ctxBi in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    hasCtxBridge

            if (!hasCollocationEvidence && !hasContextEvidence) continue

            val c0Credible =
                isKnownCommonChar(c0) ||
                    ctxBi in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    ctxTri in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST
            val c1Credible =
                isKnownCommonChar(c1) ||
                    pairBi in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST ||
                    pairTri in 0..PAIR_FALLBACK_EVIDENCE_MAX_COST
            if (!c0Credible || !c1Credible) continue

            candidates.add(
                IndexedCandidate(FlypyCandidate(text, ""), -1) to finalCost(text, path.cost)
            )
        }

        if (candidates.size <= 1) return candidates.map { it.first }
        candidates.sortBy { it.second }
        return candidates.take(PAIR_FALLBACK_MAX_COUNT).map { it.first }
    }

    companion object {
        private const val WIDTH = 16
        private const val PAIR_FALLBACK_INSERT_INDEX = 5
        private const val PAIR_FALLBACK_MAX_COUNT = 2
        private const val PAIR_FALLBACK_COST_MARGIN = 21
        private const val PAIR_FALLBACK_EVIDENCE_MAX_COST = 55
        private const val PAIR_FALLBACK_RARE_CHAR_COST = 68

        @Volatile
        var pairFallbackEnabled: Boolean = false
        private fun key(a: Char, b: Char) = (a.code shl 16) or b.code

        fun load(lines: Sequence<String>, lexicon: Flypy14Words? = null): Flypy14Decoder =
            loadWithGraphSources(lines, lexicon)

        internal fun loadWithGraphSources(
            lines: Sequence<String>,
            lexicon: Flypy14Words? = null,
            graphIndexProvider: (String, Int) -> List<Flypy14CandidateGraph.ExternalWordEntry> =
                Flypy14CandidateGraph.defaultGraphIndexProvider,
            personalLookup: (String, Int) -> List<String> =
                Flypy14CandidateGraph.defaultPersonalLookup
        ): Flypy14Decoder = Flypy14Decoder(lexicon, graphIndexProvider, personalLookup).apply {
            for (line in lines) {
                if (line.isBlank() || line.startsWith('#')) continue
                val split = line.indexOf('\t')
                require(split in 1..2)
                val data = line.substring(split + 1)
                require(data.length % 2 == 0)
                when {
                    split == 2 -> triples[key(line[0], line[1])] = data
                    line[0] == '^' || line[0] == '*' -> {
                        val table = if (line[0] == '^') initial else fallback
                        for (i in data.indices step 2) table[data[i].code] = data[i + 1].code - 33
                    }
                    else -> pairs[line[0].code] = data
                }
            }
            require(pairs.any { it != null } && initial.any { it < 80 } && fallback.any { it < 80 })
        }
    }
}
