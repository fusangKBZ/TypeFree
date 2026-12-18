package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex.ResolvedBeamInputs
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Bounded syllable-position word/character candidate DAG and constrained beam search for
 * 14-key Xiaohe Shuangpin (P4.0).
 *
 * Unifies:
 * - Single-character slot hypotheses (`ResolvedBeamInputs`),
 * - Compact built-in words (`Flypy14Words`),
 * - Rime native exact full/partial edges (`RimeCandidate` metadata),
 * - Enabled local personal lexicon words (`Flypy14PersonalLexicon.shared.lookup`),
 * - Enabled dictionary graph index spans (`Flypy14GraphIndex.shared.endingAt`), and
 * - Validation/dedup hooks shared with neural fusion (`Flypy14CandidateFusion`).
 *
 * Guarantees:
 * - Strictly bounded per-position edge counts, native scan window, beam width, and parent fan-in.
 * - Zero synchronous disk I/O, zero new JNI calls, zero extra neural scoring, zero unbounded scans.
 * - Preserves distinct segmentations and valid readings during search, recovers slot-pruned
 *   characters through attested multi-character word edges, generates word+char hybrid paths,
 *   and preserves native priority and exact `originalRimeIndex` mapping on deduplication.
 */
internal object Flypy14CandidateGraph {

    const val MIN_SUPPLEMENTAL_SYLLABLES: Int = 3
    const val MAX_SYLLABLES: Int = Flypy14SlotCharIndex.MAX_BEAM_SYLLABLES
    const val MAX_EDGE_LENGTH: Int = 8
    const val MAX_NATIVE_META_SCAN: Int = 48
    const val MAX_COMPACT_WORDS_PER_END: Int = 16
    const val MAX_GRAPH_INDEX_PER_END: Int = 16
    const val MAX_SINGLE_RECOVERY_PER_POS: Int = 4
    const val MAX_PERSONAL_PER_SPAN: Int = 4
    const val MAX_MULTI_EDGES_PER_END: Int = 32
    const val BEAM_WIDTH: Int = 20
    const val MAX_PARENTS_PER_WORD_EDGE: Int = 6
    const val MAX_READINGS_PER_TEXT_IN_BEAM: Int = 2
    const val MAX_SAME_TRAILING_WORD_IN_BEAM: Int = 4
    const val MAX_SUPPLEMENTAL_PATHS: Int = 6
    const val MAX_STRONG_SUPPLEMENTAL_PATHS: Int = 4
    const val MAX_TAIL_SUPPLEMENTAL_PATHS: Int = 2

    private const val PRUNED_CHAR_EMISSION_CAP_PERSONAL: Int = 32
    private const val PRUNED_CHAR_EMISSION_CAP_LEXICON: Int = 38
    private const val SUPPLEMENTAL_COST_MARGIN_DEFAULT: Int = 22
    private const val SUPPLEMENTAL_COST_MARGIN_NATIVE_ONLY: Int = 14
    private const val SUPPLEMENTAL_COST_MARGIN_PERSONAL: Int = 34
    private const val SUPPLEMENTAL_COST_MARGIN_PRUNED_RECOVERY: Int = 28
    private const val STRONG_COST_MARGIN_SHORT_GRAPH: Int = 18
    private const val STRONG_COST_MARGIN_SHORT_NATIVE: Int = 12
    private const val STRONG_COST_MARGIN_SHORT_PRUNED: Int = 24
    private const val STRONG_COST_MARGIN_PERSONAL: Int = 28
    private const val STRONG_COST_MARGIN_LONG_GRAPH: Int = 14
    private const val STRONG_COST_MARGIN_LONG_PRUNED: Int = 22

    enum class EdgeSource(val priority: Int) {
        SINGLE_CHAR(0),
        COMPACT_WORD(1),
        GRAPH_INDEX(2),
        RIME_NATIVE(3),
        PERSONAL_LEXICON(4),
        NEURAL_SENTENCE(5)
    }

    data class ExternalWordEntry(
        val text: String,
        val exactCode: String,
        val weight: Int,
        val source: String
    )

    data class GraphEdge(
        val start: Int,
        val end: Int,
        val text: String,
        val exactCode: String,
        val lexiconCost: Int,
        val sourceBonus: Int,
        val source: EdgeSource,
        val originalRimeIndex: Int = -1,
        val isFullCoverage: Boolean = false,
        val isNativeSentence: Boolean = false,
        val isNewNativeEdge: Boolean = false,
        val recoversPrunedChar: Boolean = false,
        val isPersonalSource: Boolean = false
    ) {
        val length: Int get() = end - start
    }

    data class GraphPath(
        val text: String,
        val cost: Int,
        val rawPathCost: Int,
        val exactCode: String,
        val segmentBoundaries: List<Int>,
        val originalRimeIndex: Int,
        val usesGraphIndex: Boolean,
        val usesPersonalLexicon: Boolean,
        val usesNewNativePartialEdge: Boolean,
        val recoversPrunedChar: Boolean,
        val isWordCharHybrid: Boolean,
        val alternativeReadingCount: Int,
        val maxWordEdgeLen: Int = 1
    ) {
        val hasNewEvidence: Boolean
            get() = usesGraphIndex || usesPersonalLexicon || usesNewNativePartialEdge || recoversPrunedChar

        val isFullPhraseEdge: Boolean
            get() = maxWordEdgeLen == text.length && segmentBoundaries.size <= 1
    }

    data class SupplementalCandidates(
        val strong: List<IndexedCandidate>,
        val tail: List<IndexedCandidate>
    ) {
        val isEmpty: Boolean get() = strong.isEmpty() && tail.isEmpty()
    }

    interface LmScorer {
        fun charEmission(all: String, historyLen: Int, pos: Int, input: ResolvedBeamInputs): Int
        fun stepCost(prev: Char, prevPrev: Char, ch: Char, links: String): Int
        fun slotPenalty(index: Int, priors: FloatArray): Int
        fun finalCost(text: String, baseCost: Int): Int
    }

    class BuiltGraph(
        val syllableCount: Int,
        val code: String,
        val edgesEndingAt: Array<List<GraphEdge>>,
        val singleRecoveryAt: Array<List<GraphEdge>>,
        val fullNativeIndexByText: Map<String, Int>,
        val partialNativeTexts: Set<String>,
        val hasGraphIndexEdge: Boolean,
        val hasPersonalEdge: Boolean,
        val hasNewNativePartialEdge: Boolean,
        val hasPrunedCharRecovery: Boolean
    ) {
        val hasExternalEvidence: Boolean
            get() = hasGraphIndexEdge || hasPersonalEdge || hasNewNativePartialEdge || hasPrunedCharRecovery
    }

    private data class EdgeDedupKey(
        val start: Int,
        val text: String,
        val exactCode: String
    )

    private data class BeamState(
        val text: String,
        val exactCode: String,
        val cost: Int,
        val segmentMask: Int,
        val usedMultiCharEdge: Boolean,
        val usedSingleCharEdge: Boolean,
        val usesGraphIndex: Boolean,
        val usesPersonalLexicon: Boolean,
        val usesNewNativePartialEdge: Boolean,
        val recoversPrunedChar: Boolean,
        val originalRimeIndex: Int,
        val lastEdgeText: String,
        val maxWordEdgeLen: Int = 1
    ) {
        val hasNewEvidence: Boolean
            get() = usesGraphIndex || usesPersonalLexicon || usesNewNativePartialEdge || recoversPrunedChar
    }

    private val SYLLABLE_ALIASES: Map<String, String> = mapOf(
        "lue" to "lve",
        "nue" to "nve",
        "jv" to "ju",
        "qv" to "qu",
        "xv" to "xu",
        "yv" to "yu",
        "jve" to "jue",
        "qve" to "que",
        "xve" to "xue",
        "yve" to "yue"
    )

    private val VALID_XIAOHE_PAIR: BooleanArray = BooleanArray(26 * 26).apply {
        for (pair in Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN.keys) {
            if (pair.length == 2 && pair[0] in 'a'..'z' && pair[1] in 'a'..'z') {
                this[(pair[0] - 'a') * 26 + (pair[1] - 'a')] = true
            }
        }
    }

    private val TOKEN_LETTER_MASK: IntArray = IntArray(128).apply {
        for (c in 'a'..'z') {
            this[c.code] = 1 shl (c - 'a')
        }
        for (row in Flypy14KeyHelper.KEY_ROWS) {
            for (spec in row) {
                var mask = 1 shl (spec.leftChar - 'a')
                spec.rightChar?.let { mask = mask or (1 shl (it - 'a')) }
                this[spec.tapToken.code] = mask
            }
        }
    }

    val defaultGraphIndexProvider: (String, Int) -> List<ExternalWordEntry> = { code, end ->
        val raw = runCatching { Flypy14GraphIndex.shared.endingAt(code, end) }.getOrNull()
        if (raw.isNullOrEmpty()) {
            emptyList()
        } else {
            val out = ArrayList<ExternalWordEntry>(minOf(raw.size, MAX_GRAPH_INDEX_PER_END * 2))
            for (entry in raw) {
                out.add(
                    ExternalWordEntry(
                        text = entry.text,
                        exactCode = entry.exactCode,
                        weight = entry.weight,
                        source = entry.source
                    )
                )
            }
            out
        }
    }

    val defaultPersonalLookup: (String, Int) -> List<String> = { subCode, limit ->
        val lex = Flypy14PersonalLexicon.shared
        if (!lex.isReady || lex.entryCount <= 0) {
            emptyList()
        } else {
            lex.lookup(subCode, limit)
        }
    }

    /**
     * Validates [rawCode] respecting `'` syllable boundaries and returns the compact 2*N token
     * sequence if valid, or `null` otherwise.
     */
    fun normalizeCompactCode(rawCode: String, expectedSyllables: Int): String? {
        if (rawCode.isEmpty() || expectedSyllables <= 0 || expectedSyllables > MAX_SYLLABLES) return null
        val first = rawCode[0]
        if (first == ';' || first == '/' || first == '\'' || rawCode[rawCode.lastIndex] == '\'') return null
        val sb = StringBuilder(rawCode.length)
        var segLen = 0
        for (i in rawCode.indices) {
            val ch = rawCode[i]
            if (ch == '\'') {
                if (segLen == 0 || (segLen and 1) != 0) return null
                segLen = 0
                continue
            }
            if (!Flypy14KeyHelper.isFlypy14InputChar(ch)) return null
            sb.append(ch)
            segLen++
        }
        if (segLen == 0 || (segLen and 1) != 0) return null
        if (sb.length != 2 * expectedSyllables) return null
        return sb.toString()
    }

    /**
     * Checks that [exactCode] is a valid sequence of lowercase 2-letter Xiaohe syllables matching
     * [code] starting at [startSyllable], strictly enforcing exact lowercase swipe tokens as well
     * as dual-key token compatibility.
     */
    fun matchesCodeSpan(code: String, startSyllable: Int, exactCode: String): Boolean {
        val charStart = startSyllable * 2
        if (exactCode.isEmpty() || (exactCode.length and 1) != 0) return false
        if (charStart < 0 || charStart + exactCode.length > code.length) return false
        var i = 0
        while (i < exactCode.length) {
            val e0 = exactCode[i]
            val e1 = exactCode[i + 1]
            if (e0 !in 'a'..'z' || e1 !in 'a'..'z') return false
            val raw0 = code[charStart + i].code
            val raw1 = code[charStart + i + 1].code
            if (raw0 >= TOKEN_LETTER_MASK.size || raw1 >= TOKEN_LETTER_MASK.size) return false
            val m0 = TOKEN_LETTER_MASK[raw0]
            val m1 = TOKEN_LETTER_MASK[raw1]
            if ((m0 and (1 shl (e0 - 'a'))) == 0 || (m1 and (1 shl (e1 - 'a'))) == 0) return false
            if (!VALID_XIAOHE_PAIR[(e0 - 'a') * 26 + (e1 - 'a')]) return false
            i += 2
        }
        return true
    }

    /**
     * Builds a bounded syllable-position DAG for [code] and [input], gathering and validating
     * compact words, Rime native full/partial exact edges, personal lexicon words, and enabled
     * dictionary graph index spans.
     */
    fun build(
        code: String,
        input: ResolvedBeamInputs,
        native: List<IndexedCandidate>,
        meta: List<RimeCandidate>,
        lexicon: Flypy14Words? = null,
        graphIndexProvider: (String, Int) -> List<ExternalWordEntry> = defaultGraphIndexProvider,
        personalLookup: (String, Int) -> List<String> = defaultPersonalLookup,
        slotCharIndex: Flypy14SlotCharIndex? = Flypy14SlotCharIndex.shared
    ): BuiltGraph {
        val n = input.slotCharLists.size
        val multiBuckets = Array(n + 1) { HashMap<EdgeDedupKey, GraphEdge>(16) }
        val singleRecoveryBuckets = Array(n) { HashMap<EdgeDedupKey, GraphEdge>(4) }
        val compactKeys = HashSet<Pair<Int, String>>(32)
        val fullNativeIndexByText = HashMap<String, Int>(minOf(meta.size, MAX_NATIVE_META_SCAN) * 2 + 4)
        val partialNativeTexts = HashSet<String>(minOf(meta.size, MAX_NATIVE_META_SCAN) + 4)

        var hasGraphIndexEdge = false
        var hasPersonalEdge = false
        var hasNewNativePartialEdge = false
        var hasPrunedCharRecovery = false

        fun countPrunedChars(start: Int, text: String): Int {
            var count = 0
            for (k in text.indices) {
                if (input.slotCharLists[start + k].indexOf(text[k]) < 0) count++
            }
            return count
        }

        fun offerMultiEdge(edge: GraphEdge) {
            val end = edge.end
            if (end !in 2..n || edge.start < 0 || edge.start >= end) return
            val key = EdgeDedupKey(edge.start, edge.text, edge.exactCode)
            val bucket = multiBuckets[end]
            val prev = bucket[key]
            if (prev == null) {
                bucket[key] = edge
            } else {
                bucket[key] = mergeDuplicateEdges(prev, edge)
            }
            if (edge.recoversPrunedChar) hasPrunedCharRecovery = true
        }

        fun offerSingleRecoveryEdge(edge: GraphEdge) {
            val pos = edge.start
            if (pos !in 0 until n || edge.end != pos + 1 || edge.text.length != 1) return
            val key = EdgeDedupKey(pos, edge.text, edge.exactCode)
            val bucket = singleRecoveryBuckets[pos]
            val prev = bucket[key]
            if (prev == null) {
                bucket[key] = edge
            } else {
                bucket[key] = mergeDuplicateEdges(prev, edge)
            }
            if (edge.recoversPrunedChar) hasPrunedCharRecovery = true
        }

        // 1. Compact built-in words (Flypy14Words)
        if (lexicon != null) {
            for (end in 2..n) {
                val spans = lexicon.endingSpansAt(code, end, MAX_COMPACT_WORDS_PER_END)
                for (span in spans) {
                    val len = span.text.length
                    val start = end - len
                    if (len < 2 || start < 0 || len > MAX_EDGE_LENGTH) continue
                    if (!isPureBmpHanzi(span.text)) continue
                    if (!matchesCodeSpan(code, start, span.exactCode)) continue
                    compactKeys.add(start to span.text)
                    val pruned = countPrunedChars(start, span.text)
                    offerMultiEdge(
                        GraphEdge(
                            start = start,
                            end = end,
                            text = span.text,
                            exactCode = span.exactCode,
                            lexiconCost = span.cost.coerceIn(0, 99),
                            sourceBonus = 0,
                            source = EdgeSource.COMPACT_WORD,
                            recoversPrunedChar = pruned > 0
                        )
                    )
                }
            }
        }

        // 2. Rime native full-coverage and partial-coverage exact edges (strictly bounded scan)
        val metaScanLimit = minOf(meta.size, MAX_NATIVE_META_SCAN)
        val nativeRankByRimeIdx = HashMap<Int, Int>(minOf(native.size, MAX_NATIVE_META_SCAN) * 2 + 4)
        for (rank in 0 until minOf(native.size, MAX_NATIVE_META_SCAN)) {
            val idx = native[rank].originalRimeIndex
            if (idx >= 0) nativeRankByRimeIdx.putIfAbsent(idx, rank)
        }
        for (rimeIdx in 0 until metaScanLimit) {
            val rc = meta[rimeIdx]
            val text = rc.text
            if (!rc.isFullCoverage) {
                partialNativeTexts.add(text)
            }
            if (!isPureBmpHanzi(text)) continue
            val len = text.length
            if (rc.isFullCoverage) {
                if (len != n) continue
                fullNativeIndexByText.putIfAbsent(text, rimeIdx)
                val exactCode = resolveNativeExactCode(
                    code = code,
                    startSyllable = 0,
                    text = text,
                    comment = rc.comment,
                    input = input,
                    slotCharIndex = slotCharIndex
                ) ?: continue
                val rank = nativeRankByRimeIdx[rimeIdx] ?: rimeIdx
                val lexCost = (16 + rank * 2).coerceAtMost(54)
                val bonus = if (!rc.isSentence) 6 else 3
                val pruned = countPrunedChars(0, text)
                offerMultiEdge(
                    GraphEdge(
                        start = 0,
                        end = n,
                        text = text,
                        exactCode = exactCode,
                        lexiconCost = lexCost,
                        sourceBonus = bonus,
                        source = EdgeSource.RIME_NATIVE,
                        originalRimeIndex = rimeIdx,
                        isFullCoverage = true,
                        isNativeSentence = rc.isSentence,
                        recoversPrunedChar = pruned > 0
                    )
                )
            } else if (len in 2 until minOf(n, MAX_EDGE_LENGTH + 1)) {
                val exactCode = resolveNativeExactCode(
                    code = code,
                    startSyllable = 0,
                    text = text,
                    comment = rc.comment,
                    input = input,
                    slotCharIndex = slotCharIndex
                ) ?: continue
                val rank = nativeRankByRimeIdx[rimeIdx] ?: rimeIdx
                val lexCost = (18 + rank * 2).coerceAtMost(56)
                val isNew = (0 to text) !in compactKeys
                val pruned = countPrunedChars(0, text)
                if (isNew) hasNewNativePartialEdge = true
                offerMultiEdge(
                    GraphEdge(
                        start = 0,
                        end = len,
                        text = text,
                        exactCode = exactCode,
                        lexiconCost = lexCost,
                        sourceBonus = 3,
                        source = EdgeSource.RIME_NATIVE,
                        originalRimeIndex = rimeIdx,
                        isFullCoverage = false,
                        isNativeSentence = rc.isSentence,
                        isNewNativeEdge = isNew,
                        recoversPrunedChar = pruned > 0
                    )
                )
            }
        }

        // 3. Enabled personal lexicon edges (lock-free atomic snapshot read)
        val skipDefaultPersonal = personalLookup === defaultPersonalLookup &&
            (!Flypy14PersonalLexicon.shared.isReady || Flypy14PersonalLexicon.shared.entryCount <= 0)
        if (!skipDefaultPersonal) {
            val maxPersonalLen = minOf(n, MAX_EDGE_LENGTH)
            for (end in 2..n) {
                for (len in 2..minOf(end, maxPersonalLen)) {
                    val start = end - len
                    val subCode = code.substring(2 * start, 2 * end)
                    val personalMatches = personalLookup(subCode, MAX_PERSONAL_PER_SPAN)
                    if (personalMatches.isEmpty()) continue
                    for (rank in personalMatches.indices) {
                        val word = personalMatches[rank]
                        if (word.length != len || !isPureBmpHanzi(word)) continue
                        val pruned = countPrunedChars(start, word)
                        val resolvedExact = resolveUnambiguousExactCode(code, start, word, slotCharIndex).orEmpty()
                        hasPersonalEdge = true
                        offerMultiEdge(
                            GraphEdge(
                                start = start,
                                end = end,
                                text = word,
                                exactCode = resolvedExact,
                                lexiconCost = (14 + rank * 3).coerceAtMost(32),
                                sourceBonus = 10,
                                source = EdgeSource.PERSONAL_LEXICON,
                                originalRimeIndex = if (start == 0 && end == n) fullNativeIndexByText[word] ?: -1 else -1,
                                isFullCoverage = start == 0 && end == n,
                                recoversPrunedChar = pruned > 0,
                                isPersonalSource = true
                            )
                        )
                    }
                }
            }
        }

        // 4. Enabled dictionary / unified graph index spans (Flypy14GraphIndex.shared.endingAt)
        for (end in 1..n) {
            val entries = graphIndexProvider(code, end)
            if (entries.isEmpty()) continue
            var acceptedMulti = 0
            var acceptedSingle = 0
            for (entry in entries) {
                val text = entry.text
                val len = text.length
                if (len <= 0 || len > end || len > MAX_EDGE_LENGTH) continue
                if (!isPureBmpHanzi(text)) continue
                val start = end - len
                if (!matchesCodeSpan(code, start, entry.exactCode)) continue
                val isPersonalSrc = isPersonalSourceTag(entry.source)
                val lexCost = weightToLexiconCost(entry.weight)
                val bonus = sourceTagBonus(entry.source)
                val pruned = countPrunedChars(start, text)
                if (len == 1) {
                    if (acceptedSingle >= MAX_SINGLE_RECOVERY_PER_POS) continue
                    // Only keep single-char graph index entries if they recover a pruned slot char
                    // or carry personal/user source evidence.
                    if (pruned == 0 && !isPersonalSrc) continue
                    acceptedSingle++
                    hasGraphIndexEdge = true
                    offerSingleRecoveryEdge(
                        GraphEdge(
                            start = start,
                            end = end,
                            text = text,
                            exactCode = entry.exactCode,
                            lexiconCost = lexCost,
                            sourceBonus = bonus,
                            source = EdgeSource.GRAPH_INDEX,
                            recoversPrunedChar = pruned > 0,
                            isPersonalSource = isPersonalSrc
                        )
                    )
                } else {
                    if (acceptedMulti >= MAX_GRAPH_INDEX_PER_END) continue
                    acceptedMulti++
                    hasGraphIndexEdge = true
                    if (isPersonalSrc) hasPersonalEdge = true
                    offerMultiEdge(
                        GraphEdge(
                            start = start,
                            end = end,
                            text = text,
                            exactCode = entry.exactCode,
                            lexiconCost = lexCost,
                            sourceBonus = bonus,
                            source = EdgeSource.GRAPH_INDEX,
                            originalRimeIndex = if (start == 0 && end == n) fullNativeIndexByText[text] ?: -1 else -1,
                            isFullCoverage = start == 0 && end == n,
                            recoversPrunedChar = pruned > 0,
                            isPersonalSource = isPersonalSrc
                        )
                    )
                }
            }
        }

        // Materialize strictly bounded edge lists per ending syllable with source diversity
        val finalEdges = Array<List<GraphEdge>>(n + 1) { end ->
            val bucket = multiBuckets[end]
            if (bucket.isEmpty()) emptyList() else boundMultiEdges(bucket.values)
        }
        val finalSingleRecoveries = Array<List<GraphEdge>>(n) { pos ->
            val bucket = singleRecoveryBuckets[pos]
            if (bucket.isEmpty()) {
                emptyList()
            } else {
                bucket.values
                    .sortedWith(EDGE_RANK_COMPARATOR)
                    .take(MAX_SINGLE_RECOVERY_PER_POS)
            }
        }

        return BuiltGraph(
            syllableCount = n,
            code = code,
            edgesEndingAt = finalEdges,
            singleRecoveryAt = finalSingleRecoveries,
            fullNativeIndexByText = fullNativeIndexByText,
            partialNativeTexts = partialNativeTexts,
            hasGraphIndexEdge = hasGraphIndexEdge,
            hasPersonalEdge = hasPersonalEdge,
            hasNewNativePartialEdge = hasNewNativePartialEdge,
            hasPrunedCharRecovery = hasPrunedCharRecovery
        )
    }

    /**
     * Runs bounded multi-prefix beam search over [graph], combining single characters,
     * word edges, word+char hybrids, and pruned-char recoveries while preserving distinct
     * segmentations and valid polyphone readings.
     */
    fun search(
        graph: BuiltGraph,
        input: ResolvedBeamInputs,
        history: String,
        scorer: LmScorer,
        maxResults: Int = MAX_SUPPLEMENTAL_PATHS * 2
    ): List<GraphPath> {
        val n = graph.syllableCount
        if (n <= 0 || maxResults <= 0) return emptyList()
        val historyLen = history.length
        val beams = arrayOfNulls<List<BeamState>>(n + 1)
        beams[0] = listOf(
            BeamState(
                text = history,
                exactCode = "",
                cost = 0,
                segmentMask = 0,
                usedMultiCharEdge = false,
                usedSingleCharEdge = false,
                usesGraphIndex = false,
                usesPersonalLexicon = false,
                usesNewNativePartialEdge = false,
                recoversPrunedChar = false,
                originalRimeIndex = -1,
                lastEdgeText = ""
            )
        )

        val singleBestEdges = LongArray(BEAM_WIDTH)
        for (end in 1..n) {
            val pos = end - 1
            val parents = beams[pos].orEmpty()
            val chars = input.slotCharLists[pos]
            val priors = input.slotPriors[pos]
            val links = input.bridgeWords[pos]
            val proposals = ArrayList<BeamState>(BEAM_WIDTH * 3)

            // 1. Single-char expansion (fast top-K primitive array)
            if (parents.isNotEmpty() && chars.isNotEmpty()) {
                singleBestEdges.fill(Long.MAX_VALUE)
                var bestCount = 0
                for (p in parents.indices) {
                    val parent = parents[p]
                    val prev = parent.text.lastOrNull() ?: '\u0000'
                    val prevPrev = if (parent.text.length >= 2) parent.text[parent.text.length - 2] else '\u0000'
                    for (ci in chars.indices) {
                        val score = parent.cost +
                            scorer.stepCost(prev, prevPrev, chars[ci], links) +
                            scorer.slotPenalty(ci, priors)
                        val packed = (score.toLong() shl 32) or (p.toLong() shl 16) or ci.toLong()
                        if (packed >= singleBestEdges[BEAM_WIDTH - 1]) continue
                        var j = minOf(bestCount, BEAM_WIDTH - 1)
                        while (j > 0 && packed < singleBestEdges[j - 1]) {
                            singleBestEdges[j] = singleBestEdges[j - 1]
                            j--
                        }
                        singleBestEdges[j] = packed
                        if (bestCount < BEAM_WIDTH) bestCount++
                    }
                }
                for (k in 0 until bestCount) {
                    val packed = singleBestEdges[k]
                    val parent = parents[(packed.toInt() ushr 16) and 0xFFFF]
                    val ch = chars[packed.toInt() and 0xFFFF]
                    val score = (packed shr 32).toInt()
                    proposals.add(
                        BeamState(
                            text = parent.text + ch,
                            exactCode = parent.exactCode + "..",
                            cost = score,
                            segmentMask = parent.segmentMask or (1 shl pos),
                            usedMultiCharEdge = parent.usedMultiCharEdge,
                            usedSingleCharEdge = true,
                            usesGraphIndex = parent.usesGraphIndex,
                            usesPersonalLexicon = parent.usesPersonalLexicon,
                            usesNewNativePartialEdge = parent.usesNewNativePartialEdge,
                            recoversPrunedChar = parent.recoversPrunedChar,
                            originalRimeIndex = -1,
                            lastEdgeText = ch.toString(),
                            maxWordEdgeLen = parent.maxWordEdgeLen
                        )
                    )
                }
            }

            // 2. Single-char recovery edges from GraphIndex (if any)
            val singleRecoveries = graph.singleRecoveryAt[pos]
            if (singleRecoveries.isNotEmpty() && parents.isNotEmpty()) {
                val parentCap = minOf(MAX_PARENTS_PER_WORD_EDGE, parents.size)
                for (edge in singleRecoveries) {
                    val ch = edge.text[0]
                    val slotIdx = chars.indexOf(ch)
                    for (p in 0 until parentCap) {
                        val parent = parents[p]
                        val prev = parent.text.lastOrNull() ?: '\u0000'
                        val prevPrev = if (parent.text.length >= 2) parent.text[parent.text.length - 2] else '\u0000'
                        var chScore = scorer.stepCost(prev, prevPrev, ch, links) + scorer.slotPenalty(slotIdx, priors)
                        if (slotIdx < 0) {
                            val cap = if (edge.isPersonalSource) PRUNED_CHAR_EMISSION_CAP_PERSONAL else PRUNED_CHAR_EMISSION_CAP_LEXICON
                            if (chScore > cap) chScore = cap
                        }
                        val adjusted = minOf(chScore, (chScore + edge.lexiconCost) / 2) - edge.sourceBonus
                        proposals.add(
                            BeamState(
                                text = parent.text + ch,
                                exactCode = parent.exactCode + edge.exactCode.ifEmpty { ".." },
                                cost = parent.cost + adjusted,
                                segmentMask = parent.segmentMask or (1 shl pos),
                                usedMultiCharEdge = parent.usedMultiCharEdge,
                                usedSingleCharEdge = true,
                                usesGraphIndex = true,
                                usesPersonalLexicon = parent.usesPersonalLexicon || edge.isPersonalSource,
                                usesNewNativePartialEdge = parent.usesNewNativePartialEdge,
                                recoversPrunedChar = parent.recoversPrunedChar || edge.recoversPrunedChar,
                                originalRimeIndex = -1,
                                lastEdgeText = edge.text,
                                maxWordEdgeLen = parent.maxWordEdgeLen
                            )
                        )
                    }
                }
            }

            // 3. Multi-char word edges ending at `end` (retaining multiple prefixes)
            val wordEdges = graph.edgesEndingAt[end]
            for (edge in wordEdges) {
                val sources = beams[edge.start].orEmpty()
                if (sources.isEmpty()) continue
                val parentCap = minOf(MAX_PARENTS_PER_WORD_EDGE, sources.size)
                val edgeCode = if (edge.exactCode.length == 2 * edge.length) {
                    edge.exactCode
                } else {
                    "..".repeat(edge.length)
                }
                for (p in 0 until parentCap) {
                    val parent = sources[p]
                    val combinedText = parent.text + edge.text
                    val edgeCost = scoreMultiCharEdge(
                        fullText = combinedText,
                        historyLen = historyLen,
                        edge = edge,
                        input = input,
                        scorer = scorer
                    )
                    val preservedRimeIdx = if (edge.start == 0 && end == n && edge.originalRimeIndex >= 0) {
                        edge.originalRimeIndex
                    } else {
                        -1
                    }
                    proposals.add(
                        BeamState(
                            text = combinedText,
                            exactCode = parent.exactCode + edgeCode,
                            cost = parent.cost + edgeCost,
                            segmentMask = parent.segmentMask or (1 shl edge.start),
                            usedMultiCharEdge = true,
                            usedSingleCharEdge = parent.usedSingleCharEdge,
                            usesGraphIndex = parent.usesGraphIndex || edge.source == EdgeSource.GRAPH_INDEX,
                            usesPersonalLexicon = parent.usesPersonalLexicon ||
                                edge.source == EdgeSource.PERSONAL_LEXICON || edge.isPersonalSource,
                            usesNewNativePartialEdge = parent.usesNewNativePartialEdge ||
                                (edge.source == EdgeSource.RIME_NATIVE && !edge.isFullCoverage && edge.isNewNativeEdge),
                            recoversPrunedChar = parent.recoversPrunedChar || edge.recoversPrunedChar,
                            originalRimeIndex = preservedRimeIdx,
                            lastEdgeText = edge.text,
                            maxWordEdgeLen = maxOf(parent.maxWordEdgeLen, edge.length)
                        )
                    )
                }
            }

            beams[end] = pruneBeam(
                proposals = proposals,
                keepDistinctReadings = true,
                beamLimit = if (end == n) BEAM_WIDTH + 4 else BEAM_WIDTH
            )
        }

        val finalBeam = beams[n].orEmpty()
        if (finalBeam.isEmpty()) return emptyList()

        // Deduplicate final paths by candidate text while counting distinct valid readings
        // and preserving exact native originalRimeIndex whenever present.
        val readingSetsByText = HashMap<String, HashSet<String>>(finalBeam.size * 2)
        val bestByText = LinkedHashMap<String, GraphPath>(finalBeam.size * 2)
        for (state in finalBeam) {
            val candText = state.text.substring(historyLen)
            if (candText.length != n || !isPureBmpHanzi(candText)) continue
            val adjCost = scorer.finalCost(candText, state.cost)
            val nativeIdx = graph.fullNativeIndexByText[candText] ?: state.originalRimeIndex
            val readings = readingSetsByText.getOrPut(candText) { HashSet(2) }
            if (state.exactCode.isNotEmpty()) readings.add(state.exactCode)
            val candidate = GraphPath(
                text = candText,
                cost = adjCost,
                rawPathCost = state.cost,
                exactCode = state.exactCode,
                segmentBoundaries = decodeSegmentBoundaries(state.segmentMask, n),
                originalRimeIndex = nativeIdx,
                usesGraphIndex = state.usesGraphIndex,
                usesPersonalLexicon = state.usesPersonalLexicon,
                usesNewNativePartialEdge = state.usesNewNativePartialEdge,
                recoversPrunedChar = state.recoversPrunedChar,
                isWordCharHybrid = state.usedMultiCharEdge && state.usedSingleCharEdge,
                alternativeReadingCount = readings.size,
                maxWordEdgeLen = state.maxWordEdgeLen
            )
            val prev = bestByText[candText]
            if (prev == null || candidate.cost < prev.cost ||
                (candidate.cost == prev.cost && candidate.originalRimeIndex >= 0 && prev.originalRimeIndex < 0)
            ) {
                bestByText[candText] = candidate.copy(
                    originalRimeIndex = if (candidate.originalRimeIndex >= 0) candidate.originalRimeIndex else prev?.originalRimeIndex ?: -1,
                    usesGraphIndex = candidate.usesGraphIndex || (prev?.usesGraphIndex == true),
                    usesPersonalLexicon = candidate.usesPersonalLexicon || (prev?.usesPersonalLexicon == true),
                    usesNewNativePartialEdge = candidate.usesNewNativePartialEdge || (prev?.usesNewNativePartialEdge == true),
                    recoversPrunedChar = candidate.recoversPrunedChar || (prev?.recoversPrunedChar == true),
                    isWordCharHybrid = candidate.isWordCharHybrid || (prev?.isWordCharHybrid == true),
                    alternativeReadingCount = readings.size,
                    maxWordEdgeLen = maxOf(candidate.maxWordEdgeLen, prev?.maxWordEdgeLen ?: 1)
                )
            } else {
                bestByText[candText] = prev.copy(
                    originalRimeIndex = if (prev.originalRimeIndex >= 0) prev.originalRimeIndex else candidate.originalRimeIndex,
                    usesGraphIndex = prev.usesGraphIndex || candidate.usesGraphIndex,
                    usesPersonalLexicon = prev.usesPersonalLexicon || candidate.usesPersonalLexicon,
                    usesNewNativePartialEdge = prev.usesNewNativePartialEdge || candidate.usesNewNativePartialEdge,
                    recoversPrunedChar = prev.recoversPrunedChar || candidate.recoversPrunedChar,
                    isWordCharHybrid = prev.isWordCharHybrid || candidate.isWordCharHybrid,
                    alternativeReadingCount = readings.size,
                    maxWordEdgeLen = maxOf(prev.maxWordEdgeLen, candidate.maxWordEdgeLen)
                )
            }
        }

        return bestByText.values
            .sortedWith(
                compareBy<GraphPath> { it.cost }
                    .thenBy { if (it.originalRimeIndex >= 0) 0 else 1 }
                    .thenBy { if (it.usesPersonalLexicon) 0 else 1 }
                    .thenBy { it.text }
            )
            .take(maxResults)
    }

    /**
     * Partitions validated supplemental paths (`>= 3` syllables) into:
     * - `strong`: up to [maxStrong] high-confidence phrase-backed candidates (prioritizing
     *   3–4 syllable complete phrases, personal lexicon hits, pruned-char recoveries, and
     *   cohesive multi-char word spans) eligible for front-tail insertion within Top-10;
     * - `tail`: up to [maxTail] weaker / long-string fallback paths appended only to the tail.
     */
    fun selectSplitSupplementalCandidates(
        paths: List<GraphPath>,
        existingTexts: Set<String>,
        graph: BuiltGraph,
        referenceBestCost: Int,
        maxStrong: Int = MAX_STRONG_SUPPLEMENTAL_PATHS,
        maxTail: Int = MAX_TAIL_SUPPLEMENTAL_PATHS
    ): SupplementalCandidates {
        val n = graph.syllableCount
        if (n < MIN_SUPPLEMENTAL_SYLLABLES || paths.isEmpty() || (maxStrong <= 0 && maxTail <= 0)) {
            return SupplementalCandidates(emptyList(), emptyList())
        }
        val strongPool = ArrayList<GraphPath>(minOf(paths.size, 8))
        val tailPool = ArrayList<GraphPath>(minOf(paths.size, 8))
        val seen = HashSet<String>(paths.size * 2)
        for (path in paths) {
            if (!path.hasNewEvidence) continue
            val text = path.text
            if (text.length != n || !isPureBmpHanzi(text)) continue
            if (text in existingTexts || text in graph.partialNativeTexts) continue
            if (!seen.add(text)) continue
            val allowedMargin = when {
                path.usesPersonalLexicon -> SUPPLEMENTAL_COST_MARGIN_PERSONAL
                path.recoversPrunedChar -> SUPPLEMENTAL_COST_MARGIN_PRUNED_RECOVERY
                path.usesGraphIndex -> SUPPLEMENTAL_COST_MARGIN_DEFAULT
                else -> SUPPLEMENTAL_COST_MARGIN_NATIVE_ONLY
            }
            if (path.cost > referenceBestCost + allowedMargin) continue

            if (isStrongEvidencePath(path, n, referenceBestCost)) {
                strongPool.add(path)
            } else {
                tailPool.add(path)
            }
        }
        if (strongPool.isEmpty() && tailPool.isEmpty()) {
            return SupplementalCandidates(emptyList(), emptyList())
        }
        strongPool.sortWith(
            compareByDescending<GraphPath> { it.usesPersonalLexicon }
                .thenByDescending { it.isFullPhraseEdge }
                .thenByDescending { it.recoversPrunedChar }
                .thenBy { it.cost }
                .thenBy { it.segmentBoundaries.size }
                .thenByDescending { it.maxWordEdgeLen }
                .thenBy { it.text }
        )
        val strongOut = ArrayList<IndexedCandidate>(minOf(maxStrong, strongPool.size))
        for (i in 0 until minOf(maxStrong, strongPool.size)) {
            val p = strongPool[i]
            val nativeIdx = graph.fullNativeIndexByText[p.text] ?: p.originalRimeIndex
            strongOut.add(IndexedCandidate(FlypyCandidate(p.text, ""), nativeIdx))
        }
        val tailOut = ArrayList<IndexedCandidate>(minOf(maxTail, tailPool.size))
        for (i in 0 until minOf(maxTail, tailPool.size)) {
            val p = tailPool[i]
            val nativeIdx = graph.fullNativeIndexByText[p.text] ?: p.originalRimeIndex
            tailOut.add(IndexedCandidate(FlypyCandidate(p.text, ""), nativeIdx))
        }
        return SupplementalCandidates(strong = strongOut, tail = tailOut)
    }

    private fun isStrongEvidencePath(path: GraphPath, syllableCount: Int, referenceBestCost: Int): Boolean {
        if (path.maxWordEdgeLen < 2) return false
        if (syllableCount <= 4) {
            val strongMargin = when {
                path.usesPersonalLexicon -> STRONG_COST_MARGIN_PERSONAL
                path.recoversPrunedChar -> STRONG_COST_MARGIN_SHORT_PRUNED
                path.usesGraphIndex -> STRONG_COST_MARGIN_SHORT_GRAPH
                else -> STRONG_COST_MARGIN_SHORT_NATIVE
            }
            return path.cost <= referenceBestCost + strongMargin
        }
        // Long strings (>= 5 syllables): require personal, pruned-char recovery, or cohesive >=3-char phrase evidence.
        return when {
            path.usesPersonalLexicon -> path.cost <= referenceBestCost + STRONG_COST_MARGIN_PERSONAL
            path.recoversPrunedChar -> path.cost <= referenceBestCost + STRONG_COST_MARGIN_LONG_PRUNED
            path.usesGraphIndex && (path.maxWordEdgeLen >= 3 || path.segmentBoundaries.size <= 2) ->
                path.cost <= referenceBestCost + STRONG_COST_MARGIN_LONG_GRAPH
            else -> false
        }
    }

    /**
     * Filters [paths] to strictly validated supplemental candidates (for `>= 3` syllables) backed
     * by concrete P4.0 graph evidence, deduplicated against [existingTexts] and excluding any
     * partial-coverage native candidate texts.
     */
    fun selectSupplementalCandidates(
        paths: List<GraphPath>,
        existingTexts: Set<String>,
        graph: BuiltGraph,
        referenceBestCost: Int,
        maxCount: Int = MAX_SUPPLEMENTAL_PATHS
    ): List<IndexedCandidate> {
        if (maxCount <= 0) return emptyList()
        val split = selectSplitSupplementalCandidates(
            paths = paths,
            existingTexts = existingTexts,
            graph = graph,
            referenceBestCost = referenceBestCost,
            maxStrong = minOf(MAX_STRONG_SUPPLEMENTAL_PATHS, maxCount),
            maxTail = maxCount
        )
        if (split.isEmpty) return emptyList()
        val combined = ArrayList<IndexedCandidate>(minOf(maxCount, split.strong.size + split.tail.size))
        for (item in split.strong) {
            if (combined.size >= maxCount) break
            combined.add(item)
        }
        for (item in split.tail) {
            if (combined.size >= maxCount) break
            combined.add(item)
        }
        return combined
    }

    /**
     * Shared validation check used during asynchronous neural fusion to ensure supplemental
     * graph sentences from `localRanked` are pure Hanzi, full-syllable-length, and never collide
     * with partial-coverage native entries.
     */
    fun isValidGraphSupplemental(
        item: IndexedCandidate,
        expectedSyllableCount: Int,
        partialNativeTexts: Set<String>,
        rimeCandidateMeta: List<RimeCandidate>
    ): Boolean {
        if (expectedSyllableCount < MIN_SUPPLEMENTAL_SYLLABLES) return false
        val text = item.candidate.text
        if (text.length != expectedSyllableCount) return false
        if (!LocalHanziPinyinConverter.isPureHanzi(text)) return false
        if (text in partialNativeTexts) return false
        val idx = item.originalRimeIndex
        if (idx >= 0) {
            val meta = rimeCandidateMeta.getOrNull(idx)
            if (meta != null && !meta.isFullCoverage) return false
            if (rimeCandidateMeta.isNotEmpty() && meta == null) return false
        }
        return true
    }

    private fun scoreMultiCharEdge(
        fullText: String,
        historyLen: Int,
        edge: GraphEdge,
        input: ResolvedBeamInputs,
        scorer: LmScorer
    ): Int {
        var lm = 0
        val cap = if (edge.isPersonalSource || edge.source == EdgeSource.PERSONAL_LEXICON) {
            PRUNED_CHAR_EMISSION_CAP_PERSONAL
        } else {
            PRUNED_CHAR_EMISSION_CAP_LEXICON
        }
        for (j in edge.start until edge.end) {
            var chCost = scorer.charEmission(fullText, historyLen, j, input)
            if (edge.recoversPrunedChar && input.slotCharLists[j].indexOf(fullText[historyLen + j]) < 0) {
                if (chCost > cap) chCost = cap
            }
            lm += chCost
        }
        val lengthDiscount = 3 + (edge.length - 2) * 4
        return minOf(lm, (lm + edge.lexiconCost) / 2) - lengthDiscount - edge.sourceBonus
    }

    private fun pruneBeam(
        proposals: List<BeamState>,
        keepDistinctReadings: Boolean,
        beamLimit: Int = BEAM_WIDTH
    ): List<BeamState> {
        if (proposals.isEmpty()) return emptyList()
        val sorted = proposals.sortedWith(
            compareBy<BeamState> { it.cost }
                .thenBy { if (it.originalRimeIndex >= 0) 0 else 1 }
                .thenBy { if (it.hasNewEvidence) 0 else 1 }
                .thenBy { it.text }
        )
        val seenTextAndReading = HashSet<Pair<String, String>>(sorted.size * 2)
        val readingsPerText = HashMap<String, Int>(beamLimit * 2)
        val countByLastEdge = HashMap<String, Int>(beamLimit * 2)
        val selected = ArrayList<BeamState>(beamLimit)
        val overflow = ArrayList<BeamState>(beamLimit)

        val maxReadings = if (keepDistinctReadings) MAX_READINGS_PER_TEXT_IN_BEAM else 1
        for (state in sorted) {
            val dedupKey = state.text to state.exactCode
            if (!seenTextAndReading.add(dedupKey)) continue
            val textCount = readingsPerText[state.text] ?: 0
            if (textCount >= maxReadings) continue
            val lastCount = countByLastEdge[state.lastEdgeText] ?: 0
            if (lastCount >= MAX_SAME_TRAILING_WORD_IN_BEAM) {
                overflow.add(state)
                continue
            }
            readingsPerText[state.text] = textCount + 1
            countByLastEdge[state.lastEdgeText] = lastCount + 1
            selected.add(state)
            if (selected.size >= beamLimit) break
        }
        if (selected.size < beamLimit && overflow.isNotEmpty()) {
            for (state in overflow) {
                val textCount = readingsPerText[state.text] ?: 0
                if (textCount >= maxReadings) continue
                readingsPerText[state.text] = textCount + 1
                selected.add(state)
                if (selected.size >= beamLimit) break
            }
        }
        return selected
    }

    private fun mergeDuplicateEdges(a: GraphEdge, b: GraphEdge): GraphEdge {
        val preferred = if (b.source.priority > a.source.priority ||
            (b.source.priority == a.source.priority && b.lexiconCost < a.lexiconCost)
        ) b else a
        val other = if (preferred === a) b else a
        return preferred.copy(
            lexiconCost = minOf(a.lexiconCost, b.lexiconCost),
            sourceBonus = maxOf(a.sourceBonus, b.sourceBonus),
            originalRimeIndex = if (a.originalRimeIndex >= 0) a.originalRimeIndex else b.originalRimeIndex,
            isFullCoverage = a.isFullCoverage || b.isFullCoverage,
            isNativeSentence = a.isNativeSentence && b.isNativeSentence,
            isNewNativeEdge = a.isNewNativeEdge || b.isNewNativeEdge,
            recoversPrunedChar = a.recoversPrunedChar || b.recoversPrunedChar,
            isPersonalSource = a.isPersonalSource || b.isPersonalSource,
            exactCode = preferred.exactCode.ifEmpty { other.exactCode }
        )
    }

    private val EDGE_RANK_COMPARATOR: Comparator<GraphEdge> =
        compareBy<GraphEdge> { it.lexiconCost - it.sourceBonus }
            .thenByDescending { it.source.priority }
            .thenByDescending { it.length }
            .thenBy { it.text }
            .thenBy { it.exactCode }

    private fun boundMultiEdges(edges: Collection<GraphEdge>): List<GraphEdge> {
        if (edges.size <= MAX_MULTI_EDGES_PER_END) {
            return edges.sortedWith(EDGE_RANK_COMPARATOR)
        }
        val sorted = edges.sortedWith(EDGE_RANK_COMPARATOR)
        val out = ArrayList<GraphEdge>(MAX_MULTI_EDGES_PER_END)
        val used = BooleanArray(sorted.size)
        // Reserve fair representation for high-value non-compact sources so compact words cannot starve them
        val sourceQuotas = intArrayOf(
            EdgeSource.PERSONAL_LEXICON.ordinal, 6,
            EdgeSource.GRAPH_INDEX.ordinal, 8,
            EdgeSource.RIME_NATIVE.ordinal, 8
        )
        var q = 0
        while (q < sourceQuotas.size && out.size < MAX_MULTI_EDGES_PER_END) {
            val targetOrd = sourceQuotas[q]
            var remain = sourceQuotas[q + 1]
            for (i in sorted.indices) {
                if (used[i] || remain <= 0 || out.size >= MAX_MULTI_EDGES_PER_END) continue
                if (sorted[i].source.ordinal == targetOrd) {
                    used[i] = true
                    out.add(sorted[i])
                    remain--
                }
            }
            q += 2
        }
        for (i in sorted.indices) {
            if (out.size >= MAX_MULTI_EDGES_PER_END) break
            if (!used[i]) {
                used[i] = true
                out.add(sorted[i])
            }
        }
        out.sortWith(EDGE_RANK_COMPARATOR)
        return out
    }

    private fun resolveNativeExactCode(
        code: String,
        startSyllable: Int,
        text: String,
        comment: String,
        input: ResolvedBeamInputs,
        slotCharIndex: Flypy14SlotCharIndex?
    ): String? {
        val len = text.length
        val cleanComment = comment.trim()
        if (cleanComment.isNotEmpty()) {
            val syllables = cleanComment.split(' ').filter { it.isNotBlank() }
            if (syllables.size != len) return null
            val sb = StringBuilder(len * 2)
            for (k in 0 until len) {
                val rawSyl = syllables[k].lowercase()
                val syl = SYLLABLE_ALIASES[rawSyl] ?: rawSyl
                val slotTokens = code.substring(2 * (startSyllable + k), 2 * (startSyllable + k) + 2)
                val replacement = Flypy14KeyHelper.resolveReplacementForSlot(syl, slotTokens) ?: return null
                sb.append(replacement)
            }
            return sb.toString()
        }
        val subCode = code.substring(2 * startSyllable, 2 * (startSyllable + len))
        val inferred = resolveUnambiguousExactCode(code, startSyllable, text, slotCharIndex)
        if (inferred != null) return inferred
        // Fallback for unit-test / comment-less Rime candidates whose characters match resolved slots
        for (k in 0 until len) {
            if (input.slotCharLists[startSyllable + k].indexOf(text[k]) < 0) return null
        }
        return if (subCode.all { it in 'a'..'z' }) subCode else ""
    }

    private fun resolveUnambiguousExactCode(
        code: String,
        startSyllable: Int,
        text: String,
        slotCharIndex: Flypy14SlotCharIndex?
    ): String? {
        if (slotCharIndex == null || !slotCharIndex.isLoaded) return null
        val len = text.length
        val subCode = code.substring(2 * startSyllable, 2 * (startSyllable + len))
        val reading = slotCharIndex.readingForCandidate(subCode, text) ?: return null
        val syllables = reading.split(' ')
        if (syllables.size != len) return null
        val sb = StringBuilder(len * 2)
        for (k in 0 until len) {
            val slotTokens = code.substring(2 * (startSyllable + k), 2 * (startSyllable + k) + 2)
            val rep = Flypy14KeyHelper.resolveReplacementForSlot(syllables[k], slotTokens) ?: return null
            sb.append(rep)
        }
        return sb.toString()
    }

    private fun weightToLexiconCost(weight: Int): Int {
        val w = weight.coerceAtLeast(1)
        return (68 - (ln(1.0 + w) * 4.2).roundToInt()).coerceIn(10, 68)
    }

    private fun isPersonalSourceTag(source: String): Boolean {
        val s = source.lowercase()
        return s.contains("personal") || s.contains("contact") || s.contains("gboard")
    }

    private fun sourceTagBonus(source: String): Int {
        val s = source.lowercase()
        return when {
            s.contains("contact") || s.contains("personal") -> 10
            s.contains("gboard") -> 8
            s.contains("user") || s.contains("custom") || s.contains("external") || s.contains("dict") -> 4
            else -> 0
        }
    }

    private fun decodeSegmentBoundaries(mask: Int, n: Int): List<Int> {
        val out = ArrayList<Int>(4)
        for (i in 0 until n) {
            if ((mask and (1 shl i)) != 0) {
                out.add(i)
            }
        }
        return if (out.isEmpty()) listOf(0) else out
    }

    private fun isPureBmpHanzi(text: String): Boolean {
        if (text.isEmpty()) return false
        for (i in text.indices) {
            if (text[i] !in '\u3400'..'\u9fff') return false
        }
        return true
    }
}
