package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate
import kotlin.math.abs

/**
 * Pure Kotlin reading-order and adjacent-page precomputation policy for 14-key Xiaohe Shuangpin
 * (`InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14`).
 *
 * Responsibilities:
 * - Aggregates distinct candidate evidence across legal readings using context-ranked candidates,
 *   native Rime comments, and full-coverage validation, capping per-reading contribution so one
 *   high-frequency reading cannot monopolize the ranking or starve other legal readings.
 * - Preserves every legal single syllable, every original multi-syllable combination, and all pages,
 *   stably falling back to the base order when evidence is absent or when ineligible (non-14-key,
 *   locked syllable, exact lowercase swipe, incognito, fixed candidate order, T9).
 * - Precomputes adjacent browse pages purely from reused candidate snapshots (pre-resolved lock
 *   code + locked segment plan + legal candidate ordering), never touching a Rime session.
 * - Reconciles precomputed ordering against the authoritative native locked snapshot on page switch.
 */
object Flypy14ReadingPolicy {

    const val MAX_EVIDENCE_SCAN_CANDIDATES = 48
    const val MAX_EVIDENCE_PER_READING = 3
    const val MAX_MULTI_LOCK_FRONT_COMBOS = 5
    const val MAX_MULTI_LOCK_FRONT_WITH_SENTENCE = 6
    const val MAX_MULTI_LOCK_SINGLE_CHARS = 28
    private const val HIGH_FREQ_TWO_CHAR_ANCHOR_WEIGHT = 20_000
    private const val LOW_FREQ_TWO_CHAR_CUTOFF_WEIGHT = 5_000
    private val DIVERSITY_DECAY = doubleArrayOf(1.0, 0.25, 0.10)
    private const val EFFECTIVE_RANK_SLOPE = 0.55
    private const val SCORE_EPSILON = 1e-9

    data class PrecomputedLockedSegment(
        val lockedCode: String,
        val origTokens: String,
        val startIndex: Int,
        val endIndex: Int,
        val lockedSyllable: String
    )

    data class PrecomputedLockPlan(
        val baseCode: String,
        val targetReading: String,
        val rebuiltCode: String,
        val lockedSegments: List<PrecomputedLockedSegment>,
        val requestedSyllables: List<String>,
        val firstSlotSyllableIndex: Int,
        val firstSlotIsSingleToken: Boolean
    )

    data class PrecomputedAdjacentPage(
        val generation: Long,
        val baseCode: String,
        val lockCount: Int,
        val targetReading: String,
        val lockPlan: PrecomputedLockPlan?,
        val preferredCandidates: List<FlypyCandidate>,
        val preferredOrderByText: Map<String, Int>,
        val sourceSnapshotIndices: IntArray,
        val mixedPreedit: String? = null,
        val mixedIndexMap: IntArray? = null,
        val mixedHasMore: Boolean = false
    )

    data class ReconciledPage(
        val candidates: List<FlypyCandidate>,
        val rimeIndexMap: IntArray,
        val matchedPrecomputedCount: Int
    )

    private data class VerifiedReading(
        val r0: String,
        val r1: String?,
        val r2: String?
    )

    fun isReorderEligible(
        isFlypy14Mode: Boolean,
        rawCode: String,
        tailCode: String,
        isIncognito: Boolean,
        isFixedCandidateOrder: Boolean,
        hasLockedSyllables: Boolean,
        hasPendingOrInCompPrefix: Boolean
    ): Boolean {
        if (!isFlypy14Mode ||
            isIncognito ||
            isFixedCandidateOrder ||
            hasLockedSyllables ||
            hasPendingOrInCompPrefix
        ) {
            return false
        }
        if (rawCode.isEmpty() || rawCode.startsWith(";") || tailCode.isEmpty()) return false
        if (rawCode.none { Flypy14KeyHelper.isAmbiguousToken(it) }) return false
        val firstSlot = Flypy14KeyHelper.findFirstAmbiguousSlot(tailCode) ?: return false
        return Flypy14KeyHelper.validSyllablesForSlot(firstSlot.rawTokens).size > 1
    }

    /**
     * Reorders 14-key reading options using context-ranked candidates, native comments, and full
     * coverage while retaining every legal single syllable and every original combination.
     */
    fun reorderOptions(
        tailCode: String,
        baseOptions: List<String>,
        rankedCandidates: List<FlypyCandidate>,
        rimeIndexMap: IntArray,
        rimeMeta: List<RimeCandidate>,
        rawCode: String = tailCode,
        isFlypy14Mode: Boolean = true,
        isIncognito: Boolean = false,
        isFixedCandidateOrder: Boolean = false,
        hasLockedSyllables: Boolean = false,
        hasPendingOrInCompPrefix: Boolean = false,
        readingResolver: ((rawCode: String, text: String) -> String?)? = null
    ): List<String> {
        if (baseOptions.size <= 1) return baseOptions
        if (!isReorderEligible(
                isFlypy14Mode = isFlypy14Mode,
                rawCode = rawCode,
                tailCode = tailCode,
                isIncognito = isIncognito,
                isFixedCandidateOrder = isFixedCandidateOrder,
                hasLockedSyllables = hasLockedSyllables,
                hasPendingOrInCompPrefix = hasPendingOrInCompPrefix
            )
        ) {
            return baseOptions
        }

        val slots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(tailCode, maxSlots = 3)
        if (slots.isEmpty()) return baseOptions
        val s0 = slots[0]
        val baseIdx = s0.syllableIndex
        val valid0 = Flypy14KeyHelper.validSyllablesForSlot(s0.rawTokens).toHashSet()
        if (valid0.size <= 1) return baseOptions
        val valid1 = slots.getOrNull(1)?.let { Flypy14KeyHelper.validSyllablesForSlot(it.rawTokens).toHashSet() }.orEmpty()
        val valid2 = slots.getOrNull(2)?.let { Flypy14KeyHelper.validSyllablesForSlot(it.rawTokens).toHashSet() }.orEmpty()
        val expectedTotalSyls = expectedCompleteSyllableCount(tailCode)

        val optionSet = baseOptions.toHashSet()
        val singleCounts = HashMap<String, Int>(valid0.size * 2)
        val singleScores = HashMap<String, Double>(valid0.size * 2)
        val comboCounts = HashMap<String, Int>(baseOptions.size * 2)
        val comboScores = HashMap<String, Double>(baseOptions.size * 2)
        val seenTexts = HashSet<String>(MAX_EVIDENCE_SCAN_CANDIDATES)

        var effectiveSingleRank = 0
        var effectiveComboRank = 0
        var leadEvidence: VerifiedReading? = null

        val scanLimit = minOf(rankedCandidates.size, MAX_EVIDENCE_SCAN_CANDIDATES)
        for (rank in 0 until scanLimit) {
            val text = rankedCandidates[rank].text
            if (text.isEmpty() || !LocalHanziPinyinConverter.isPureHanzi(text)) continue
            if (!seenTexts.add(text)) continue

            val rimeIdx = rimeIndexMap.getOrNull(rank) ?: -1
            val reading = extractVerifiedReading(
                text = text,
                rimeIdx = rimeIdx,
                rimeMeta = rimeMeta,
                rawCode = rawCode,
                expectedTotalSyls = expectedTotalSyls,
                baseIdx = baseIdx,
                firstSlotSingleToken = s0.rawTokens.length == 1,
                valid0 = valid0,
                valid1 = valid1,
                valid2 = valid2,
                readingResolver = readingResolver
            ) ?: continue

            if (leadEvidence == null) {
                leadEvidence = reading
            }

            val singleUsed = singleCounts[reading.r0] ?: 0
            if (singleUsed < MAX_EVIDENCE_PER_READING) {
                val weight = DIVERSITY_DECAY[singleUsed] / (1.0 + EFFECTIVE_RANK_SLOPE * effectiveSingleRank)
                singleScores[reading.r0] = (singleScores[reading.r0] ?: 0.0) + weight
                singleCounts[reading.r0] = singleUsed + 1
                effectiveSingleRank++
            }

            if (reading.r1 != null) {
                val pairKey = "${reading.r0} ${reading.r1}"
                if (pairKey in optionSet) {
                    val used = comboCounts[pairKey] ?: 0
                    if (used < MAX_EVIDENCE_PER_READING) {
                        val weight = DIVERSITY_DECAY[used] / (1.0 + EFFECTIVE_RANK_SLOPE * effectiveComboRank)
                        comboScores[pairKey] = (comboScores[pairKey] ?: 0.0) + weight
                        comboCounts[pairKey] = used + 1
                        effectiveComboRank++
                    }
                }
                if (reading.r2 != null) {
                    val tripleKey = "${reading.r0} ${reading.r1} ${reading.r2}"
                    if (tripleKey in optionSet) {
                        val used = comboCounts[tripleKey] ?: 0
                        if (used < MAX_EVIDENCE_PER_READING) {
                            val weight = DIVERSITY_DECAY[used] / (1.0 + EFFECTIVE_RANK_SLOPE * effectiveComboRank)
                            comboScores[tripleKey] = (comboScores[tripleKey] ?: 0.0) + weight
                            comboCounts[tripleKey] = used + 1
                            effectiveComboRank++
                        }
                    }
                }
            }
        }

        if (singleScores.isEmpty() && comboScores.isEmpty()) {
            return baseOptions
        }

        val leadComboOpt: String? = if (baseOptions.firstOrNull()?.contains(' ') == true && leadEvidence != null) {
            val triple = if (leadEvidence.r1 != null && leadEvidence.r2 != null) {
                "${leadEvidence.r0} ${leadEvidence.r1} ${leadEvidence.r2}"
            } else {
                null
            }
            val pair = if (leadEvidence.r1 != null) {
                "${leadEvidence.r0} ${leadEvidence.r1}"
            } else {
                null
            }
            when {
                triple != null && triple in optionSet -> triple
                pair != null && pair in optionSet -> pair
                else -> null
            }
        } else {
            null
        }

        data class ScoredOption(
            val option: String,
            val score: Double,
            val isCombo: Boolean,
            val baseIndex: Int
        )

        val remaining = ArrayList<ScoredOption>(baseOptions.size)
        baseOptions.forEachIndexed { idx, opt ->
            if (opt == leadComboOpt) return@forEachIndexed
            val isCombo = opt.contains(' ')
            val score = if (isCombo) comboScores[opt] ?: 0.0 else singleScores[opt] ?: 0.0
            remaining.add(ScoredOption(opt, score, isCombo, idx))
        }

        remaining.sortWith { a, b ->
            val diff = b.score - a.score
            when {
                abs(diff) > SCORE_EPSILON -> if (diff > 0.0) 1 else -1
                a.score > SCORE_EPSILON && a.isCombo != b.isCombo -> if (a.isCombo) 1 else -1
                else -> a.baseIndex.compareTo(b.baseIndex)
            }
        }

        val out = ArrayList<String>(baseOptions.size)
        if (leadComboOpt != null) {
            out.add(leadComboOpt)
        }
        for (item in remaining) {
            out.add(item.option)
        }
        return out
    }

    /**
     * Returns immediate adjacent browse targets (next page, previous page) for [active]
     * over the page sequence `["", options[0], ..., options[last]]`.
     */
    fun adjacentTargets(options: List<String>, active: String): List<String> {
        if (options.isEmpty()) return emptyList()
        val index = if (active.isEmpty()) -1 else options.indexOf(active).takeIf { it >= 0 } ?: return emptyList()
        val out = ArrayList<String>(2)
        val next = index + 1
        if (next in options.indices) {
            out.add(options[next])
        }
        val prev = index - 1
        if (prev == -1) {
            out.add("")
        } else if (prev in options.indices) {
            out.add(options[prev])
        }
        return out
    }

    /**
     * Purely resolves the exact 14-key Xiaohe locked code and segment boundaries for locking
     * [targetReading] against [workCode], without touching any Rime session.
     */
    fun resolveLockPlan(workCode: String, targetReading: String): PrecomputedLockPlan? {
        if (workCode.isEmpty() || targetReading.isEmpty()) return null
        val requestedSyllables = targetReading.trim().lowercase()
            .split(' ', '\'')
            .map { part -> part.filter { it in 'a'..'z' } }
            .filter { it.isNotEmpty() }
        if (requestedSyllables.isEmpty()) return null

        val slots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(
            workCode = workCode,
            maxSlots = requestedSyllables.size
        )
        if (slots.size < requestedSyllables.size) return null

        val replacements = ArrayList<String>(requestedSyllables.size)
        for (i in requestedSyllables.indices) {
            val rep = Flypy14KeyHelper.resolveReplacementForSlot(requestedSyllables[i], slots[i].rawTokens)
                ?: return null
            replacements.add(rep)
        }

        val firstSlot = slots.first()
        val lastSlot = slots[requestedSyllables.lastIndex]
        val rawPrefix = workCode.substring(0, firstSlot.startIndex)
        val normalizedPrefix = if (rawPrefix.isNotEmpty() && !rawPrefix.endsWith('\'')) {
            "$rawPrefix'"
        } else {
            rawPrefix
        }
        val rawSuffix = workCode.substring(lastSlot.endIndexExclusive).trimStart('\'')
        val newSegments = ArrayList<PrecomputedLockedSegment>(requestedSyllables.size)
        val rebuilt = buildString {
            append(normalizedPrefix)
            for (i in requestedSyllables.indices) {
                if (i > 0) append('\'')
                val segStart = length
                append(replacements[i])
                val segEnd = length
                newSegments.add(
                    PrecomputedLockedSegment(
                        lockedCode = replacements[i],
                        origTokens = slots[i].rawTokens,
                        startIndex = segStart,
                        endIndex = segEnd,
                        lockedSyllable = requestedSyllables[i]
                    )
                )
            }
            if (rawSuffix.isNotEmpty()) {
                append('\'')
                append(rawSuffix)
            }
        }

        return PrecomputedLockPlan(
            baseCode = workCode,
            targetReading = targetReading,
            rebuiltCode = rebuilt,
            lockedSegments = newSegments,
            requestedSyllables = requestedSyllables,
            firstSlotSyllableIndex = firstSlot.syllableIndex,
            firstSlotIsSingleToken = firstSlot.rawTokens.length == 1
        )
    }

    /**
     * Precomputes adjacent pages for [active] strictly from the reused base snapshot (no Rime calls).
     */
    fun precomputeAdjacentPages(
        generation: Long,
        baseCode: String,
        lockCount: Int,
        options: List<String>,
        active: String,
        baseRankedCandidates: List<FlypyCandidate>,
        baseRimeIndexMap: IntArray,
        baseRimeMeta: List<RimeCandidate>,
        mixedPreedit: String,
        mixedHasMore: Boolean,
        allowContextOrder: Boolean,
        readingResolver: ((rawCode: String, text: String) -> String?)? = null
    ): Map<String, PrecomputedAdjacentPage> {
        val targets = adjacentTargets(options, active)
        if (targets.isEmpty() || baseCode.isEmpty()) return emptyMap()

        val result = LinkedHashMap<String, PrecomputedAdjacentPage>(targets.size * 2)
        val expectedTotalSyls = expectedCompleteSyllableCount(baseCode)

        for (target in targets) {
            if (target.isEmpty()) {
                val orderMap = LinkedHashMap<String, Int>(baseRankedCandidates.size)
                baseRankedCandidates.forEachIndexed { idx, cand ->
                    orderMap.putIfAbsent(cand.text, idx)
                }
                result[""] = PrecomputedAdjacentPage(
                    generation = generation,
                    baseCode = baseCode,
                    lockCount = lockCount,
                    targetReading = "",
                    lockPlan = null,
                    preferredCandidates = baseRankedCandidates.toList(),
                    preferredOrderByText = orderMap,
                    sourceSnapshotIndices = baseRimeIndexMap.copyOf(),
                    mixedPreedit = mixedPreedit,
                    mixedIndexMap = baseRimeIndexMap.copyOf(),
                    mixedHasMore = mixedHasMore
                )
                continue
            }

            val lockPlan = resolveLockPlan(baseCode, target) ?: continue
            val fullMatches = ArrayList<Pair<FlypyCandidate, Int>>()
            val partialMatches = ArrayList<Pair<FlypyCandidate, Int>>()
            val seen = HashSet<String>()

            val sourceSize = if (allowContextOrder) baseRankedCandidates.size else baseRimeMeta.size
            for (i in 0 until sourceSize) {
                val text: String
                val rimeIdx: Int
                val candidate: FlypyCandidate
                if (allowContextOrder) {
                    candidate = baseRankedCandidates[i]
                    text = candidate.text
                    rimeIdx = baseRimeIndexMap.getOrNull(i) ?: -1
                } else {
                    val rc = baseRimeMeta[i]
                    text = rc.text
                    rimeIdx = i
                    candidate = FlypyCandidate(text = text, codeHint = "")
                }
                if (text.isEmpty() || !LocalHanziPinyinConverter.isPureHanzi(text)) continue
                if (!seen.add(text)) continue

                val match = matchCandidateToLockPlan(
                    text = text,
                    rimeIdx = rimeIdx,
                    rimeMeta = baseRimeMeta,
                    baseCode = baseCode,
                    expectedTotalSyls = expectedTotalSyls,
                    lockPlan = lockPlan,
                    readingResolver = readingResolver
                ) ?: continue

                if (match.isFullCoverage) {
                    fullMatches.add(candidate to rimeIdx)
                } else {
                    partialMatches.add(candidate to rimeIdx)
                }
            }

            val mergedCount = fullMatches.size + partialMatches.size
            val preferred = ArrayList<FlypyCandidate>(mergedCount)
            val orderMap = LinkedHashMap<String, Int>(mergedCount)
            val snapshotIndices = IntArray(mergedCount)
            var pos = 0
            for ((cand, snapIdx) in fullMatches) {
                preferred.add(cand)
                orderMap[cand.text] = pos
                snapshotIndices[pos] = snapIdx
                pos++
            }
            for ((cand, snapIdx) in partialMatches) {
                preferred.add(cand)
                orderMap[cand.text] = pos
                snapshotIndices[pos] = snapIdx
                pos++
            }

            result[target] = PrecomputedAdjacentPage(
                generation = generation,
                baseCode = baseCode,
                lockCount = lockCount,
                targetReading = target,
                lockPlan = lockPlan,
                preferredCandidates = preferred,
                preferredOrderByText = orderMap,
                sourceSnapshotIndices = snapshotIndices
            )
        }
        return result
    }

    /**
     * Reconciles a precomputed reading page against the authoritative native locked Rime snapshot.
     * Every emitted candidate exists in [nativeCandidates] and carries its exact native index.
     */
    fun reconcileWithNativeLockedSnapshot(
        precomputed: PrecomputedAdjacentPage?,
        nativeCandidates: List<RimeCandidate>,
        applyPrecomputedOrder: Boolean
    ): ReconciledPage {
        val nativeByText = LinkedHashMap<String, Int>(nativeCandidates.size)
        nativeCandidates.forEachIndexed { idx, rc ->
            if (rc.text.isNotEmpty()) {
                nativeByText.putIfAbsent(rc.text, idx)
            }
        }
        if (nativeByText.isEmpty()) {
            return ReconciledPage(emptyList(), IntArray(0), 0)
        }

        if (!applyPrecomputedOrder || precomputed == null || precomputed.preferredCandidates.isEmpty()) {
            val outCands = ArrayList<FlypyCandidate>(nativeByText.size)
            val outIdx = IntArray(nativeByText.size)
            var pos = 0
            for ((text, nativeIdx) in nativeByText) {
                outCands.add(FlypyCandidate(text = text, codeHint = ""))
                outIdx[pos++] = nativeIdx
            }
            return ReconciledPage(outCands, outIdx, 0)
        }

        val outCands = ArrayList<FlypyCandidate>(nativeByText.size)
        val outIdx = IntArray(nativeByText.size)
        val used = HashSet<String>(nativeByText.size)
        var pos = 0
        var matched = 0

        for (cand in precomputed.preferredCandidates) {
            val nativeIdx = nativeByText[cand.text] ?: continue
            if (!used.add(cand.text)) continue
            outCands.add(FlypyCandidate(text = cand.text, codeHint = ""))
            outIdx[pos++] = nativeIdx
            matched++
        }
        for ((text, nativeIdx) in nativeByText) {
            if (!used.add(text)) continue
            outCands.add(FlypyCandidate(text = text, codeHint = ""))
            outIdx[pos++] = nativeIdx
        }
        return ReconciledPage(outCands, outIdx, matched)
    }

    /**
     * Shapes candidate order after confirming a multi-syllable Pinyin combo (`lockedSyllables.size >= 2`):
     * - Front slice: keeps ONLY high-frequency multi-character combinations (capped at 5 words, or
     *   6 when a longer full-span sentence leads), pruning low-frequency stitched `isSentence`
     *   clutter and rare tail phrases that waste candidate strip / panel space.
     * - Trailing slice: places algorithm-ranked single-character candidates for the leading locked
     *   syllable immediately after the high-frequency multi-char combos, preserving native Rime
     *   indices where available and supplementing from [fallbackSingleChars] when Rime's page had
     *   few or zero single characters.
     */
    fun shapeMultiSyllableLockedCandidates(
        candidates: List<FlypyCandidate>,
        rimeIndexMap: IntArray,
        rimeMeta: List<RimeCandidate>,
        lockedSyllables: List<String>,
        fallbackSingleChars: List<String> = emptyList(),
        singleCharScoreProvider: ((String) -> Double)? = null,
        twoCharWeightProvider: ((String) -> Int)? = null,
        allowContextualReorder: Boolean = true,
        maxFrontCombos: Int = MAX_MULTI_LOCK_FRONT_COMBOS,
        maxSingleChars: Int = MAX_MULTI_LOCK_SINGLE_CHARS
    ): ReconciledPage {
        if (lockedSyllables.size < 2 || candidates.isEmpty()) {
            return ReconciledPage(candidates, rimeIndexMap, 0)
        }

        val multiItems = ArrayList<Pair<FlypyCandidate, Int>>(candidates.size)
        val singleItems = ArrayList<Pair<FlypyCandidate, Int>>(maxSingleChars)
        val seenSingleTexts = HashSet<String>(maxSingleChars * 2)

        for (i in candidates.indices) {
            val cand = candidates[i]
            val rimeIdx = rimeIndexMap.getOrNull(i) ?: -1
            val text = cand.text
            if (text.isEmpty()) continue
            val isSingleHanzi = text.codePointCount(0, text.length) == 1 &&
                LocalHanziPinyinConverter.isPureHanzi(text)
            if (isSingleHanzi) {
                if (seenSingleTexts.add(text)) {
                    singleItems.add(cand to rimeIdx)
                }
            } else {
                multiItems.add(cand to rimeIdx)
            }
        }

        // Supplement single chars from slot index when Rime's page had none or too few
        if (singleItems.size < maxSingleChars && fallbackSingleChars.isNotEmpty()) {
            for (ch in fallbackSingleChars) {
                if (singleItems.size >= maxSingleChars) break
                if (ch.isNotEmpty() && seenSingleTexts.add(ch)) {
                    singleItems.add(FlypyCandidate(text = ch, codeHint = "") to -1)
                }
            }
        }

        // If neither multi-char pruning nor single-char surfacing can improve the page, keep as-is
        if (singleItems.isEmpty() && multiItems.size <= maxFrontCombos) {
            return ReconciledPage(candidates, rimeIndexMap, 0)
        }

        // 1. Build compact high-frequency multi-char front slice
        val frontMulti = ArrayList<Pair<FlypyCandidate, Int>>(MAX_MULTI_LOCK_FRONT_WITH_SENTENCE)
        if (multiItems.isNotEmpty()) {
            val first = multiItems[0]
            val firstText = first.first.text
            val firstLen = firstText.codePointCount(0, firstText.length)
            val firstMeta = first.second.takeIf { it in rimeMeta.indices }?.let { rimeMeta[it] }
            val firstIsLongerSentence = firstLen > lockedSyllables.size &&
                (firstMeta == null || firstMeta.isFullCoverage)
            val frontLimit = if (firstIsLongerSentence) {
                maxOf(maxFrontCombos, MAX_MULTI_LOCK_FRONT_WITH_SENTENCE)
            } else {
                maxFrontCombos
            }
            val firstTwoCharWt = if (twoCharWeightProvider != null && lockedSyllables.size == 2 && firstLen == 2) {
                twoCharWeightProvider(firstText)
            } else {
                0
            }
            frontMulti.add(first)

            for (idx in 1 until multiItems.size) {
                if (frontMulti.size >= frontLimit) break
                val item = multiItems[idx]
                val text = item.first.text
                val rimeIdx = item.second
                val meta = rimeIdx.takeIf { it in rimeMeta.indices }?.let { rimeMeta[it] }
                // Drop extra assembled/stitched non-dictionary sentences so low-frequency combos don't crowd the bar
                if (meta != null && meta.isSentence) continue
                if (twoCharWeightProvider != null && lockedSyllables.size == 2 && text.codePointCount(0, text.length) == 2) {
                    val wt = twoCharWeightProvider(text)
                    if (firstTwoCharWt >= HIGH_FREQ_TWO_CHAR_ANCHOR_WEIGHT) {
                        if (wt == 0 && frontMulti.size >= 2) continue
                        if (wt in 1 until LOW_FREQ_TWO_CHAR_CUTOFF_WEIGHT && frontMulti.size >= 3) continue
                    }
                }
                frontMulti.add(item)
            }
        }

        // 2. Algorithmically rank single-char candidates (context affinity + frequency prior)
        val cappedSingles = if (singleItems.size > maxSingleChars) {
            singleItems.subList(0, maxSingleChars)
        } else {
            singleItems
        }
        val rankedSingles = if (allowContextualReorder && singleCharScoreProvider != null && cappedSingles.size > 1) {
            val scored = cappedSingles.mapIndexed { idx, pair ->
                val bonus = singleCharScoreProvider(pair.first.text)
                Triple(pair, bonus, idx)
            }
            if (scored.any { it.second > 0.0 }) {
                scored.sortedWith { a, b ->
                    val diff = b.second - a.second
                    when {
                        abs(diff) > SCORE_EPSILON -> if (diff > 0.0) 1 else -1
                        else -> a.third.compareTo(b.third)
                    }
                }.map { it.first }
            } else {
                cappedSingles
            }
        } else {
            cappedSingles
        }

        val total = frontMulti.size + rankedSingles.size
        val outCands = ArrayList<FlypyCandidate>(total)
        val outIdx = IntArray(total)
        var pos = 0
        for ((cand, idx) in frontMulti) {
            outCands.add(cand)
            outIdx[pos++] = idx
        }
        for ((cand, idx) in rankedSingles) {
            outCands.add(cand)
            outIdx[pos++] = idx
        }
        return ReconciledPage(outCands, outIdx, frontMulti.size)
    }

    /**
     * Verifies that every native-backed entry in a cached mixed page still matches the current
     * native snapshot at `baseCode` so commit indices remain exact on round-trip return.
     */
    fun verifyMixedSnapshotAgainstNative(
        precomputedMixed: PrecomputedAdjacentPage,
        nativeCandidates: List<RimeCandidate>
    ): Boolean {
        val idxMap = precomputedMixed.mixedIndexMap ?: return false
        val cands = precomputedMixed.preferredCandidates
        if (idxMap.size != cands.size) return false
        for (i in cands.indices) {
            val rimeIdx = idxMap[i]
            if (rimeIdx >= 0) {
                val native = nativeCandidates.getOrNull(rimeIdx) ?: return false
                if (native.text != cands[i].text) return false
            }
        }
        return true
    }

    private data class CandidatePlanMatch(val isFullCoverage: Boolean)

    private fun matchCandidateToLockPlan(
        text: String,
        rimeIdx: Int,
        rimeMeta: List<RimeCandidate>,
        baseCode: String,
        expectedTotalSyls: Int,
        lockPlan: PrecomputedLockPlan,
        readingResolver: ((rawCode: String, text: String) -> String?)?
    ): CandidatePlanMatch? {
        val commentSyls: List<String>
        val fullCoverage: Boolean
        if (rimeIdx in rimeMeta.indices) {
            val meta = rimeMeta[rimeIdx]
            if (meta.text != text) return null
            commentSyls = splitCommentSyllables(meta.comment)
            if (commentSyls.isEmpty()) return null
            fullCoverage = meta.isFullCoverage &&
                (expectedTotalSyls <= 0 ||
                    (LocalHanziPinyinConverter.hanziLength(text) == expectedTotalSyls &&
                        commentSyls.size == expectedTotalSyls))
        } else {
            if (readingResolver == null || expectedTotalSyls <= 0) return null
            if (LocalHanziPinyinConverter.hanziLength(text) != expectedTotalSyls) return null
            commentSyls = splitCommentSyllables(readingResolver(baseCode, text).orEmpty())
            if (commentSyls.size != expectedTotalSyls) return null
            fullCoverage = true
        }

        val startIdx = lockPlan.firstSlotSyllableIndex
        val req = lockPlan.requestedSyllables
        if (commentSyls.size < startIdx + req.size) return null

        if (req.size == 1 && lockPlan.firstSlotIsSingleToken) {
            val initial = extractInitialForSingleToken(commentSyls[startIdx], setOf(req[0])) ?: return null
            return if (initial == req[0]) CandidatePlanMatch(fullCoverage) else null
        }

        for (i in req.indices) {
            if (commentSyls[startIdx + i] != req[i]) return null
        }
        return CandidatePlanMatch(fullCoverage)
    }

    private fun extractVerifiedReading(
        text: String,
        rimeIdx: Int,
        rimeMeta: List<RimeCandidate>,
        rawCode: String,
        expectedTotalSyls: Int,
        baseIdx: Int,
        firstSlotSingleToken: Boolean,
        valid0: Set<String>,
        valid1: Set<String>,
        valid2: Set<String>,
        readingResolver: ((rawCode: String, text: String) -> String?)?
    ): VerifiedReading? {
        val commentSyls: List<String>
        if (rimeIdx in rimeMeta.indices) {
            val meta = rimeMeta[rimeIdx]
            if (meta.text != text) return null
            if (!meta.isFullCoverage) return null
            commentSyls = splitCommentSyllables(meta.comment)
            if (commentSyls.isEmpty()) return null
            if (expectedTotalSyls > 0) {
                if (LocalHanziPinyinConverter.hanziLength(text) != expectedTotalSyls) return null
                if (commentSyls.size != expectedTotalSyls) return null
            } else if (commentSyls.size <= baseIdx) {
                return null
            }
        } else {
            if (readingResolver == null || expectedTotalSyls <= 0) return null
            if (LocalHanziPinyinConverter.hanziLength(text) != expectedTotalSyls) return null
            commentSyls = splitCommentSyllables(readingResolver(rawCode, text).orEmpty())
            if (commentSyls.size != expectedTotalSyls) return null
        }

        if (commentSyls.size <= baseIdx) return null
        val rawS0 = commentSyls[baseIdx]
        val r0 = if (firstSlotSingleToken) {
            extractInitialForSingleToken(rawS0, valid0)
        } else {
            rawS0.takeIf { it in valid0 }
        } ?: return null

        val r1 = if (valid1.isNotEmpty() && commentSyls.size > baseIdx + 1) {
            commentSyls[baseIdx + 1].takeIf { it in valid1 }
        } else {
            null
        }
        val r2 = if (r1 != null && valid2.isNotEmpty() && commentSyls.size > baseIdx + 2) {
            commentSyls[baseIdx + 2].takeIf { it in valid2 }
        } else {
            null
        }
        return VerifiedReading(r0 = r0, r1 = r1, r2 = r2)
    }

    private fun extractInitialForSingleToken(syllable: String, validInitials: Set<String>): String? {
        if (syllable.isEmpty()) return null
        if (syllable in validInitials) return syllable
        val initial = when {
            syllable.startsWith("zh") -> "zh"
            syllable.startsWith("ch") -> "ch"
            syllable.startsWith("sh") -> "sh"
            else -> syllable.substring(0, 1)
        }
        return if (initial in validInitials) initial else null
    }

    private fun splitCommentSyllables(comment: String): List<String> {
        if (comment.isBlank()) return emptyList()
        return comment.trim().lowercase().split(' ').filter { it.isNotBlank() }
    }

    private fun expectedCompleteSyllableCount(code: String): Int {
        if (code.isEmpty()) return -1
        val first = code[0]
        if (first == ';' || first == '/' || first == '\'' || code[code.lastIndex] == '\'') return -1
        var segLen = 0
        var totalLen = 0
        for (i in code.indices) {
            val ch = code[i]
            if (ch == '\'') {
                if (segLen == 0 || (segLen and 1) != 0) return -1
                segLen = 0
                continue
            }
            if (!Flypy14KeyHelper.isFlypy14InputChar(ch)) return -1
            segLen++
            totalLen++
        }
        if (segLen == 0 || (segLen and 1) != 0) return -1
        return totalLen / 2
    }
}
