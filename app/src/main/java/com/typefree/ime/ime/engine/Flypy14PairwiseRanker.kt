package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate
import kotlin.math.abs
import kotlin.math.ln

/**
 * Local online pairwise preference ranker for 14-key Xiaohe Shuangpin (P4.1).
 *
 * Guarantees:
 * - Zero disk I/O and zero lock acquisition on the hot ranking path (reads lock-free snapshots
 *   from [SelectionHistory]).
 * - Strictly reorders only actual eligible full-coverage pure-Hanzi candidates already present
 *   in the candidate list; never injects off-list candidates or alters native `originalRimeIndex`
 *   mappings, dynamic commands, English/mixed candidates, or partial-coverage entries.
 * - Carefully protects P3 top-1 (and strong pinned picks): only strong explicit evidence or fresh
 *   short-time backspace suppression of the incumbent can change slot 0.
 * - Returns the exact original list reference / pair unchanged when no active pairwise history
 *   or suppression applies (exact fallback).
 */
internal object Flypy14PairwiseRanker {

    const val MAX_RERANK_WINDOW: Int = 24
    const val MAX_EXPLICIT_LOSERS: Int = SelectionHistory.MAX_PAIRWISE_LOSERS_PER_PICK
    const val MAX_SPACE_ACCEPT_LOSERS: Int = 2

    private const val GLOBAL_AGREEMENT_BONUS_WITH_CONTEXT = 0.20
    private const val CTX1_AGREEMENT_BONUS_WITH_CTX2 = 0.15
    private const val CTX1_BACKOFF_WEIGHT = 0.85
    private const val GLOBAL_NOVEL_CONTEXT_BACKOFF_WEIGHT = 0.80
    private const val MIN_ACTIVE_MARGIN = 0.08
    private const val MIN_ACTIVE_SUPPRESSION = 0.05

    private const val TOP1_OVERRIDE_MARGIN = 1.85
    private const val PERSONAL_TOP1_OVERRIDE_MARGIN = 1.70
    private const val PINNED_TOP1_OVERRIDE_MARGIN = 2.20
    private const val SUPPRESSED_TOP1_OVERRIDE_MARGIN = 1.65
    private const val SUPPRESSION_BLOCK_TOP1 = 0.45
    private const val TOP1_SUPPRESSION_DEMOTE_THRESHOLD = 0.70

    private const val RANK_PRIOR_SCALE = 0.35
    private const val MAX_EDGE_CONTRIBUTION = 3.0
    private const val PRIMARY_WIN_WEIGHT = 0.65
    private const val SECONDARY_WIN_WEIGHT = 0.28
    private const val MAX_WIN_BOOST = 2.60
    private const val SPACE_ONLY_SCORE_RATIO = 0.18
    private const val EXPLICIT_LOSS_DECAY_WEIGHT = 0.45
    private const val PERSONAL_WIN_BONUS = 0.25
    private const val SUPPRESSION_SCORE_WEIGHT = 1.15

    private data class ResolvedEdge(
        val winnerIdx: Int,
        val loserIdx: Int,
        val margin: Double,
        val supportingExplicit: Int,
        val isPersonalWin: Boolean
    )

    internal fun isNativeFullCoverageCandidate(
        candidate: RimeCandidate,
        rawCode: String,
        expectedSyllables: Int
    ): Boolean {
        if (!candidate.isFullCoverage) return false
        if (!LocalHanziPinyinConverter.isPureHanzi(candidate.text)) return false
        val textLen = LocalHanziPinyinConverter.hanziLength(candidate.text)
        if (expectedSyllables <= 0 || textLen != expectedSyllables) return false
        if (candidate.comment.isNotBlank()) {
            val commentSyls = candidate.comment.trim().split(' ').count { it.isNotBlank() }
            if (commentSyls != expectedSyllables) return false
        }
        return rawCode.isNotEmpty()
    }

    /**
     * Collects the small bounded set of same-code full-coverage competing candidates for online
     * pairwise learning:
     * - When [selectedIndex] > 0 (explicit behind-pick): collects up to [MAX_EXPLICIT_LOSERS]
     *   full-coverage candidates ranked ahead of the selected candidate.
     * - When [selectedIndex] == 0 (top-1 / space acceptance): collects up to [MAX_SPACE_ACCEPT_LOSERS]
     *   immediate full-coverage runners-up behind slot 0.
     */
    fun collectLosersForSelection(
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        rimeMeta: List<RimeCandidate>,
        rawCode: String,
        expectedSyllables: Int,
        selectedIndex: Int,
        selectedWord: String
    ): List<String> {
        if (candidates.size <= 1 || expectedSyllables !in 1..SelectionHistory.MAX_WORD_LENGTH) {
            return emptyList()
        }
        if (selectedIndex !in candidates.indices) return emptyList()

        val partialNativeTexts = collectPartialNativeTexts(rimeMeta)
        val losers = ArrayList<String>(MAX_EXPLICIT_LOSERS)
        val seen = HashSet<String>(8)
        seen.add(selectedWord)

        fun tryAdd(pos: Int): Boolean {
            val text = candidates[pos].text
            if (!seen.add(text)) return false
            val rimeIdx = indices.getOrNull(pos) ?: -1
            if (!isEligibleFullCoverageText(text, rimeIdx, rimeMeta, partialNativeTexts, rawCode, expectedSyllables)) {
                return false
            }
            losers.add(text)
            return true
        }

        if (selectedIndex > 0) {
            for (pos in 0 until selectedIndex) {
                if (tryAdd(pos) && losers.size >= MAX_EXPLICIT_LOSERS) break
            }
        } else {
            val limit = minOf(candidates.size, 10)
            for (pos in 1 until limit) {
                if (tryAdd(pos) && losers.size >= MAX_SPACE_ACCEPT_LOSERS) break
            }
        }
        return losers
    }

    /**
     * Reranks actual eligible full-coverage candidates in [ranked], preserving every
     * [CandidateContextReranker.IndexedCandidate.originalRimeIndex] and non-eligible slot.
     */
    fun rerankIndexed(
        ranked: List<CandidateContextReranker.IndexedCandidate>,
        history: SelectionHistory?,
        key: String?,
        context: String?,
        rawCode: String,
        expectedSyllables: Int,
        rimeMeta: List<RimeCandidate>,
        personalWords: Set<String> = emptySet(),
        pinnedTopWord: String? = null
    ): List<CandidateContextReranker.IndexedCandidate> {
        if (ranked.size <= 1 || history == null || key.isNullOrEmpty()) return ranked
        val plan = computeReorderPlan(
            size = ranked.size,
            textAt = { ranked[it].candidate.text },
            rimeIndexAt = { ranked[it].originalRimeIndex },
            history = history,
            key = key,
            context = context,
            rawCode = rawCode,
            expectedSyllables = expectedSyllables,
            rimeMeta = rimeMeta,
            personalWords = personalWords,
            pinnedTopWord = pinnedTopWord
        ) ?: return ranked

        val out = ArrayList(ranked)
        for (i in plan.eligiblePositions.indices) {
            out[plan.eligiblePositions[i]] = ranked[plan.eligiblePositions[plan.orderedLocal[i]]]
        }
        return out
    }

    /**
     * Reranks actual eligible full-coverage candidates in a `(candidates, indices)` pair
     * (used by async single-char and short-phrase refinement passes), strictly moving each
     * candidate together with its native [RimeCandidate] index.
     */
    fun rerankCandidates(
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        history: SelectionHistory?,
        key: String?,
        context: String?,
        rawCode: String,
        expectedSyllables: Int,
        rimeMeta: List<RimeCandidate>,
        personalWords: Set<String> = emptySet(),
        pinnedTopWord: String? = null
    ): Pair<List<FlypyCandidate>, IntArray> {
        if (candidates.size <= 1 || candidates.size != indices.size || history == null || key.isNullOrEmpty()) {
            return candidates to indices
        }
        val plan = computeReorderPlan(
            size = candidates.size,
            textAt = { candidates[it].text },
            rimeIndexAt = { indices[it] },
            history = history,
            key = key,
            context = context,
            rawCode = rawCode,
            expectedSyllables = expectedSyllables,
            rimeMeta = rimeMeta,
            personalWords = personalWords,
            pinnedTopWord = pinnedTopWord
        ) ?: return candidates to indices

        val outCands = ArrayList(candidates)
        val outIndices = indices.copyOf()
        for (i in plan.eligiblePositions.indices) {
            val destPos = plan.eligiblePositions[i]
            val srcPos = plan.eligiblePositions[plan.orderedLocal[i]]
            outCands[destPos] = candidates[srcPos]
            outIndices[destPos] = indices[srcPos]
        }
        return outCands to outIndices
    }

    private data class ReorderPlan(
        val eligiblePositions: IntArray,
        val orderedLocal: IntArray
    )

    private fun computeReorderPlan(
        size: Int,
        textAt: (Int) -> String,
        rimeIndexAt: (Int) -> Int,
        history: SelectionHistory,
        key: String,
        context: String?,
        rawCode: String,
        expectedSyllables: Int,
        rimeMeta: List<RimeCandidate>,
        personalWords: Set<String>,
        pinnedTopWord: String?
    ): ReorderPlan? {
        if (expectedSyllables !in 1..SelectionHistory.MAX_WORD_LENGTH || rawCode.isEmpty()) {
            return null
        }

        val hasContextDigest = SelectionHistory.pairwiseContextDigest(context) != null
        val backoff = history.pairwiseBackoffBuckets(key, context)
        if (backoff.isEmpty) return null

        val partialNativeTexts = collectPartialNativeTexts(rimeMeta)
        val windowLimit = minOf(size, MAX_RERANK_WINDOW)
        val eligiblePosList = ArrayList<Int>(windowLimit)
        val eligibleWords = ArrayList<String>(windowLimit)
        val wordToLocal = HashMap<String, Int>(windowLimit * 2)

        for (pos in 0 until windowLimit) {
            val text = textAt(pos)
            if (text in wordToLocal) continue
            val rimeIdx = rimeIndexAt(pos)
            if (!isEligibleFullCoverageText(text, rimeIdx, rimeMeta, partialNativeTexts, rawCode, expectedSyllables)) {
                continue
            }
            val localIdx = eligibleWords.size
            wordToLocal[text] = localIdx
            eligiblePosList.add(pos)
            eligibleWords.add(text)
        }
        val m = eligibleWords.size
        if (m <= 1) return null

        val now = history.currentTimeMillis()

        // 1. Collect unordered pairs present in actual eligible candidates across all 3 backoff tiers
        //    (2-char Hanzi tail -> 1-char Hanzi tail -> global), so novel contexts gracefully back off
        //    to global pairwise wins instead of returning null.
        val pairKeys = LinkedHashSet<Long>(16)
        fun collectBucketPairs(bucket: SelectionHistory.PairwiseBucketView?) {
            if (bucket == null || bucket.edges.isEmpty()) return
            for (edgeKey in bucket.edges.keys) {
                val u = wordToLocal[edgeKey.winner] ?: continue
                val v = wordToLocal[edgeKey.loser] ?: continue
                if (u == v) continue
                val lo = minOf(u, v)
                val hi = maxOf(u, v)
                pairKeys.add((lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL))
            }
        }
        collectBucketPairs(backoff.ctx2)
        collectBucketPairs(backoff.ctx1)
        collectBucketPairs(backoff.global)

        val resolvedEdges = ArrayList<ResolvedEdge>(pairKeys.size)
        for (packed in pairKeys) {
            val a = (packed ushr 32).toInt()
            val b = (packed and 0xFFFFFFFFL).toInt()
            val wordA = eligibleWords[a]
            val wordB = eligibleWords[b]
            val edge = resolvePairEdge(
                idxA = a,
                idxB = b,
                wordA = wordA,
                wordB = wordB,
                backoff = backoff,
                hasContextDigest = hasContextDigest,
                personalWords = personalWords,
                now = now
            )
            if (edge != null) {
                resolvedEdges.add(edge)
            }
        }

        // 2. Compute active suppressions via 3-tier hierarchical backoff (ctx2 -> ctx1 -> global).
        val suppressions = DoubleArray(m)
        var anySuppression = false
        for (i in 0 until m) {
            val w = eligibleWords[i]
            val sup2 = backoff.ctx2?.suppressions?.get(w)?.decayedAmount(now) ?: 0.0
            val sup1 = backoff.ctx1?.suppressions?.get(w)?.decayedAmount(now) ?: 0.0
            val supG = backoff.global?.suppressions?.get(w)?.decayedAmount(now) ?: 0.0
            val combinedSup = when {
                sup2 >= MIN_ACTIVE_SUPPRESSION -> sup2
                sup1 >= MIN_ACTIVE_SUPPRESSION -> sup1 * CTX1_BACKOFF_WEIGHT
                supG >= MIN_ACTIVE_SUPPRESSION -> supG * (if (hasContextDigest) GLOBAL_NOVEL_CONTEXT_BACKOFF_WEIGHT else 1.0)
                else -> 0.0
            }
            if (combinedSup >= MIN_ACTIVE_SUPPRESSION) {
                suppressions[i] = combinedSup
                anySuppression = true
            }
        }

        if (resolvedEdges.isEmpty() && !anySuppression) return null

        // 3. Phase 1: Careful P3 top-1 & pin protection.
        val incumbentWord = eligibleWords[0]
        val isPinnedTop = pinnedTopWord != null && incumbentWord == pinnedTopWord
        val incumbentSup = suppressions[0]

        val qualifyingChallengers = ArrayList<Pair<Int, Double>>(4)
        for (edge in resolvedEdges) {
            if (edge.loserIdx != 0) continue
            val challenger = edge.winnerIdx
            if (suppressions[challenger] >= SUPPRESSION_BLOCK_TOP1) continue
            val qualifies = if (isPinnedTop) {
                (edge.supportingExplicit >= 2 && edge.margin >= PINNED_TOP1_OVERRIDE_MARGIN) ||
                    (incumbentSup >= TOP1_SUPPRESSION_DEMOTE_THRESHOLD &&
                        edge.supportingExplicit >= 1 &&
                        edge.margin + incumbentSup >= SUPPRESSED_TOP1_OVERRIDE_MARGIN)
            } else {
                val standardThreshold = if (edge.isPersonalWin) {
                    PERSONAL_TOP1_OVERRIDE_MARGIN
                } else {
                    TOP1_OVERRIDE_MARGIN
                }
                (edge.supportingExplicit >= 2 && edge.margin >= standardThreshold) ||
                    (incumbentSup >= SUPPRESSION_BLOCK_TOP1 &&
                        edge.supportingExplicit >= 1 &&
                        edge.margin + incumbentSup >= SUPPRESSED_TOP1_OVERRIDE_MARGIN)
            }
            if (qualifies) {
                val rankScore = edge.margin + (if (edge.isPersonalWin) 0.15 else 0.0)
                qualifyingChallengers.add(challenger to rankScore)
            }
        }
        var bestTopChallenger = -1
        var bestTopScore = Double.NEGATIVE_INFINITY
        for ((challenger, rankScore) in qualifyingChallengers) {
            if (bestTopChallenger < 0) {
                bestTopChallenger = challenger
                bestTopScore = rankScore
                continue
            }
            // Prefer a direct explicit head-to-head winner between competing top-1 challengers
            // (e.g. a specific context choosing B over both incumbent A and global winner C).
            val h2h = resolvedEdges.firstOrNull { e ->
                e.supportingExplicit >= 1 &&
                    ((e.winnerIdx == challenger && e.loserIdx == bestTopChallenger) ||
                        (e.winnerIdx == bestTopChallenger && e.loserIdx == challenger))
            }
            val challengerWins = when {
                h2h != null -> h2h.winnerIdx == challenger
                rankScore != bestTopScore -> rankScore > bestTopScore
                else -> challenger < bestTopChallenger
            }
            if (challengerWins) {
                bestTopChallenger = challenger
                bestTopScore = rankScore
            }
        }

        val hasCleanAlternative = (1 until m).any { suppressions[it] < 0.25 }
        val lockedLead: Int? = when {
            bestTopChallenger >= 0 -> bestTopChallenger
            incumbentSup >= TOP1_SUPPRESSION_DEMOTE_THRESHOLD && hasCleanAlternative -> null
            else -> 0
        }

        // 4. Phase 2: Stable pairwise utility scoring for remaining eligible candidates.
        val winEdgesByLocal = Array(m) { ArrayList<Double>(4) }
        val explicitLossByLocal = DoubleArray(m)
        val hasExplicitPersonalWin = BooleanArray(m)

        for (edge in resolvedEdges) {
            val contrib = edge.margin.coerceAtMost(MAX_EDGE_CONTRIBUTION)
            val weighted = if (edge.supportingExplicit > 0) {
                contrib
            } else {
                contrib * SPACE_ONLY_SCORE_RATIO
            }
            winEdgesByLocal[edge.winnerIdx].add(weighted)
            if (edge.supportingExplicit > 0) {
                if (edge.isPersonalWin) {
                    hasExplicitPersonalWin[edge.winnerIdx] = true
                }
                explicitLossByLocal[edge.loserIdx] += contrib * EXPLICIT_LOSS_DECAY_WEIGHT
            }
        }

        val scores = DoubleArray(m)
        for (i in 0 until m) {
            val wins = winEdgesByLocal[i]
            val rawWinBoost = if (wins.isEmpty()) {
                0.0
            } else {
                wins.sortDescending()
                var total = wins[0] * PRIMARY_WIN_WEIGHT
                for (k in 1 until wins.size) {
                    total += wins[k] * SECONDARY_WIN_WEIGHT
                }
                total.coerceAtMost(MAX_WIN_BOOST)
            }
            val netBoost = if (suppressions[i] >= SUPPRESSION_BLOCK_TOP1) {
                0.0
            } else {
                (rawWinBoost - explicitLossByLocal[i]).coerceAtLeast(0.0)
            }
            val personalBonus = if (hasExplicitPersonalWin[i] && netBoost > 0.0) {
                PERSONAL_WIN_BONUS
            } else {
                0.0
            }
            val prior = -RANK_PRIOR_SCALE * ln(1.0 + i.toDouble())
            scores[i] = prior + netBoost + personalBonus - suppressions[i] * SUPPRESSION_SCORE_WEIGHT
        }

        val orderedList = ArrayList<Int>(m)
        if (lockedLead != null) {
            orderedList.add(lockedLead)
            val rest = (0 until m)
                .filter { it != lockedLead }
                .sortedWith(compareByDescending<Int> { scores[it] }.thenBy { it })
            orderedList.addAll(rest)
        } else {
            val all = (0 until m).sortedWith(compareByDescending<Int> { scores[it] }.thenBy { it })
            orderedList.addAll(all)
        }

        var changed = false
        for (i in 0 until m) {
            if (orderedList[i] != i) {
                changed = true
                break
            }
        }
        if (!changed) return null

        val posArr = IntArray(m) { eligiblePosList[it] }
        val ordArr = IntArray(m) { orderedList[it] }
        return ReorderPlan(eligiblePositions = posArr, orderedLocal = ordArr)
    }

    private fun resolvePairEdge(
        idxA: Int,
        idxB: Int,
        wordA: String,
        wordB: String,
        backoff: SelectionHistory.PairwiseBackoffBuckets,
        hasContextDigest: Boolean,
        personalWords: Set<String>,
        now: Long
    ): ResolvedEdge? {
        val abKey = SelectionHistory.PairEdgeKey(wordA, wordB)
        val baKey = SelectionHistory.PairEdgeKey(wordB, wordA)

        val c2AB = backoff.ctx2?.edges?.get(abKey)
        val c2BA = backoff.ctx2?.edges?.get(baKey)
        val c1AB = backoff.ctx1?.edges?.get(abKey)
        val c1BA = backoff.ctx1?.edges?.get(baKey)
        val gAB = backoff.global?.edges?.get(abKey)
        val gBA = backoff.global?.edges?.get(baKey)

        val c2Net = (c2AB?.decayedMargin(now) ?: 0.0) - (c2BA?.decayedMargin(now) ?: 0.0)
        val c1Net = (c1AB?.decayedMargin(now) ?: 0.0) - (c1BA?.decayedMargin(now) ?: 0.0)
        val gNet = (gAB?.decayedMargin(now) ?: 0.0) - (gBA?.decayedMargin(now) ?: 0.0)

        fun sameSignBonus(primary: Double, support: Double, weight: Double): Double = when {
            primary > 0.0 && support > 0.0 -> support * weight
            primary < 0.0 && support < 0.0 -> support * weight
            else -> 0.0
        }

        fun buildResolved(
            combined: Double,
            edgeAB: SelectionHistory.PairwiseEdge?,
            edgeBA: SelectionHistory.PairwiseEdge?
        ): ResolvedEdge? {
            val absMargin = abs(combined)
            if (absMargin < MIN_ACTIVE_MARGIN) return null
            val aWins = combined > 0.0
            val winIdx = if (aWins) idxA else idxB
            val loseIdx = if (aWins) idxB else idxA
            val winWord = if (aWins) wordA else wordB
            val winEdge = if (aWins) edgeAB else edgeBA
            val supportingExplicit = if (winEdge != null && winEdge.decayedMargin(now) >= MIN_ACTIVE_MARGIN) {
                winEdge.explicitCount
            } else {
                0
            }
            val isPersonalWin = (winWord in personalWords) || (winEdge?.isPersonal == true)
            return ResolvedEdge(
                winnerIdx = winIdx,
                loserIdx = loseIdx,
                margin = absMargin,
                supportingExplicit = supportingExplicit,
                isPersonalWin = isPersonalWin
            )
        }

        // Tier 1: Exact 2-char Hanzi tail match (highest specificity).
        if (abs(c2Net) >= MIN_ACTIVE_MARGIN) {
            val combined = c2Net +
                sameSignBonus(c2Net, c1Net, CTX1_AGREEMENT_BONUS_WITH_CTX2) +
                sameSignBonus(c2Net, gNet, GLOBAL_AGREEMENT_BONUS_WITH_CONTEXT)
            return buildResolved(combined, c2AB, c2BA)
        }

        // Tier 2: 1-char Hanzi tail backoff.
        if (abs(c1Net) >= MIN_ACTIVE_MARGIN) {
            val combined = c1Net * CTX1_BACKOFF_WEIGHT +
                sameSignBonus(c1Net, gNet, GLOBAL_AGREEMENT_BONUS_WITH_CONTEXT)
            return buildResolved(combined, c1AB, c1BA)
        }

        // Tier 3: Global pairwise backoff (applies both when context is empty and in novel contexts).
        if (abs(gNet) >= MIN_ACTIVE_MARGIN) {
            val scale = if (hasContextDigest) GLOBAL_NOVEL_CONTEXT_BACKOFF_WEIGHT else 1.0
            return buildResolved(gNet * scale, gAB, gBA)
        }

        return null
    }

    private fun collectPartialNativeTexts(rimeMeta: List<RimeCandidate>): Set<String> {
        if (rimeMeta.isEmpty()) return emptySet()
        var partial: HashSet<String>? = null
        for (rc in rimeMeta) {
            if (!rc.isFullCoverage) {
                if (partial == null) partial = HashSet()
                partial.add(rc.text)
            }
        }
        return partial ?: emptySet()
    }

    private fun isEligibleFullCoverageText(
        text: String,
        rimeIdx: Int,
        rimeMeta: List<RimeCandidate>,
        partialNativeTexts: Set<String>,
        rawCode: String,
        expectedSyllables: Int
    ): Boolean {
        if (!LocalHanziPinyinConverter.isPureHanzi(text)) return false
        if (LocalHanziPinyinConverter.hanziLength(text) != expectedSyllables) return false
        if (rimeIdx >= 0) {
            val meta = rimeMeta.getOrNull(rimeIdx) ?: return false
            if (meta.text != text) return false
            return isNativeFullCoverageCandidate(meta, rawCode, expectedSyllables)
        }
        return text !in partialNativeTexts
    }
}
