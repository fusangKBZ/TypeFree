package com.typefree.ime.ime.candidates

import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Density- and font-scale-aware chrome metrics for the collapsed 14-key Xiaohe candidate strip.
 */
data class Flypy14StripMetrics(
    val horizontalPaddingDp: Float,
    val primaryHorizontalPaddingDp: Float,
    val itemSpacingDp: Float,
    val hintGapDp: Float,
    val textFontSp: Float,
    val lineHeightSp: Float,
    val hintFontSp: Float,
    val minChipWidthDp: Float,
    val expandButtonWidthDp: Float
)

/**
 * Planned visual representation of one candidate chip in the collapsed 14-key Xiaohe strip.
 * [originalIndex] always maps back to the exact index in the engine's `candidates` list.
 */
data class Flypy14PlannedChip(
    val originalIndex: Int,
    val fullText: String,
    val displayText: String,
    val codeHint: String,
    val isPrimary: Boolean,
    val isTruncated: Boolean,
    val isPromotedShortEntry: Boolean,
    val horizontalPaddingDp: Float,
    val maxWidthPx: Float?,
    val estimatedWidthPx: Float
)

/**
 * Complete layout plan for the collapsed 14-key Xiaohe candidate strip:
 * - [primaryChip] is always fixed to `candidates[0]` (never replaced or shifted).
 * - [tailChips] contains every remaining candidate `1 until candidates.size` exactly once
 *   (no duplicates, no omissions), with first-screen entries first (including an optional
 *   promoted high-score short word / single char when leading items are too long) followed
 *   by all remaining items in their exact original relative order.
 * - [measuredCount] is strictly bounded by [Flypy14WidthPolicy.MAX_MEASURE_WINDOW] so long
 *   candidate lists never trigger full-list text measurement.
 */
data class Flypy14StripPlan(
    val metrics: Flypy14StripMetrics,
    val primaryChip: Flypy14PlannedChip?,
    val tailChips: List<Flypy14PlannedChip>,
    val firstScreenCount: Int,
    val showExpandButton: Boolean,
    val hasTruncatedItem: Boolean,
    val measuredCount: Int,
    val availableCandidatesPx: Float
)

/**
 * Pure Kotlin width-budget, truncation, and quick-short-entry policy for the collapsed
 * 14-key Xiaohe (`RIME_DOUBLE_PINYIN_FLYPY_14`) candidate strip.
 */
object Flypy14WidthPolicy {
    const val MAX_MEASURE_WINDOW = 16
    const val FLAT_ROW_HEIGHT_DP = 40f
    const val FLAT_EXPAND_BUTTON_WIDTH_DP = 40f
    const val FLAT_PRIMARY_MIN_WIDTH_DP = 44f
    const val FLAT_SECONDARY_MIN_WIDTH_DP = 40f
    const val FLAT_PRIMARY_HORIZONTAL_PAD_DP = 10f
    const val FLAT_SECONDARY_HORIZONTAL_PAD_DP = 9f
    const val FLAT_TEXT_FONT_SP = 16f
    const val FLAT_LEGACY_OUTER_MARGIN_DELTA_DP = 12f
    private const val PEER_COMPARE_LIMIT = 6
    private const val CHIP_BORDER_SAFETY_DP = 2.5f
    private const val FLAT_TRUNCATE_SAFETY_DP = 1f
    private const val ELLIPSIS = "…"

    /**
     * Resolves chip padding, spacing, typography bounds, and expand button width from
     * real available strip width, screen density, and system [fontScale].
     */
    fun resolveMetrics(
        totalWidthPx: Float,
        density: Float,
        fontScale: Float,
        compressed: Boolean = false
    ): Flypy14StripMetrics {
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeScale = fontScale.coerceAtLeast(0.75f)
        val widthDp = if (totalWidthPx > 0f) totalWidthPx / safeDensity else 320f

        val expandButtonWidthDp = if (widthDp < 250f) 36f else 42f

        var primaryPadDp: Float
        var secondaryPadDp: Float
        var spacingDp: Float
        var minChipDp: Float

        when {
            widthDp < 210f -> {
                primaryPadDp = 5.5f
                secondaryPadDp = 4.5f
                spacingDp = 3.5f
                minChipDp = 28f
            }
            widthDp < 270f || safeScale >= 1.35f -> {
                primaryPadDp = 7f
                secondaryPadDp = 6f
                spacingDp = 4.5f
                minChipDp = 30f
            }
            widthDp < 340f || safeScale > 1.1f -> {
                primaryPadDp = 8.5f
                secondaryPadDp = 7.5f
                spacingDp = 5.5f
                minChipDp = 32f
            }
            else -> {
                primaryPadDp = 10f
                secondaryPadDp = 9f
                spacingDp = 6f
                minChipDp = 34f
            }
        }

        if (compressed) {
            primaryPadDp = (primaryPadDp - 2f).coerceAtLeast(4.5f)
            secondaryPadDp = (secondaryPadDp - 2f).coerceAtLeast(4f)
            spacingDp = (spacingDp - 1f).coerceAtLeast(3.5f)
            minChipDp = (minChipDp - 2f).coerceAtLeast(28f)
        }

        // Respect system fontScale while preventing vertical clipping inside the 34.dp chip.
        val textFontSp = min(15.5f, 23.5f / safeScale)
        val lineHeightSp = min(textFontSp * 1.16f, 28f / safeScale)
        val hintFontSp = min(10f, 13f / safeScale)

        return Flypy14StripMetrics(
            horizontalPaddingDp = secondaryPadDp,
            primaryHorizontalPaddingDp = primaryPadDp,
            itemSpacingDp = spacingDp,
            hintGapDp = 3f,
            textFontSp = textFontSp,
            lineHeightSp = lineHeightSp,
            hintFontSp = hintFontSp,
            minChipWidthDp = minChipDp,
            expandButtonWidthDp = expandButtonWidthDp
        )
    }

    /**
     * Computes a deterministic, pixel-accurate collapsed strip plan for 14-key Xiaohe.
     */
    fun plan(
        candidates: List<FlypyCandidate>,
        totalWidthPx: Float,
        density: Float,
        fontScale: Float,
        orqControlsWidthPx: Float = 0f,
        alwaysShowExpandButton: Boolean = false,
        measureTextPx: (text: String, isPrimary: Boolean, metrics: Flypy14StripMetrics) -> Float,
        measureHintPx: (hintText: String, metrics: Flypy14StripMetrics) -> Float = { hint, m ->
            hint.length * m.hintFontSp * 0.6f * fontScale.coerceAtLeast(0.75f) * density.coerceAtLeast(0.5f)
        }
    ): Flypy14StripPlan {
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeScale = fontScale.coerceAtLeast(0.75f)
        val effectiveTotalPx = if (totalWidthPx > 0f) totalWidthPx else 320f * safeDensity
        val baseMetrics = resolveMetrics(effectiveTotalPx, safeDensity, safeScale, compressed = false)

        if (candidates.isEmpty()) {
            val avail = computeAvailableCandidatesPx(
                totalWidthPx = effectiveTotalPx,
                orqControlsWidthPx = orqControlsWidthPx,
                showExpandButton = alwaysShowExpandButton,
                metrics = baseMetrics,
                density = safeDensity
            )
            return Flypy14StripPlan(
                metrics = baseMetrics,
                primaryChip = null,
                tailChips = emptyList(),
                firstScreenCount = 0,
                showExpandButton = alwaysShowExpandButton,
                hasTruncatedItem = false,
                measuredCount = 0,
                availableCandidatesPx = avail
            )
        }

        // Memoize text measurements within this plan call (text+isPrimary+fontSp) to avoid redundant work.
        val textCache = HashMap<String, Float>(32)
        val hintCache = HashMap<String, Float>(8)

        fun cachedMeasureText(text: String, isPrimary: Boolean, m: Flypy14StripMetrics): Float {
            val key = "${if (isPrimary) '1' else '0'}_${m.textFontSp}_$text"
            return textCache.getOrPut(key) {
                ceil(measureTextPx(text, isPrimary, m).coerceAtLeast(0f))
            }
        }

        fun cachedMeasureHint(hint: String, m: Flypy14StripMetrics): Float {
            if (hint.isEmpty()) return 0f
            val formatted = "〔$hint〕"
            val key = "${m.hintFontSp}_$formatted"
            return hintCache.getOrPut(key) {
                ceil(measureHintPx(formatted, m).coerceAtLeast(0f))
            }
        }

        val windowSize = min(candidates.size, MAX_MEASURE_WINDOW)
        val baseMeasured = ArrayList<MeasuredCandidate>(windowSize)
        for (i in 0 until windowSize) {
            val cand = candidates[i]
            val fullText = normalizeDisplayText(cand)
            val cps = toCodePoints(fullText)
            val isPrimary = i == 0
            val textPx = cachedMeasureText(fullText, isPrimary, baseMetrics)
            val hintPx = cachedMeasureHint(cand.codeHint, baseMetrics)
            val padDp = if (isPrimary) baseMetrics.primaryHorizontalPaddingDp else baseMetrics.horizontalPaddingDp
            val overheadPx = chipOverheadPx(padDp, hintPx, baseMetrics, safeDensity)
            val naturalPx = max(baseMetrics.minChipWidthDp * safeDensity, textPx + overheadPx)
            baseMeasured.add(
                MeasuredCandidate(
                    index = i,
                    fullText = fullText,
                    codePoints = cps,
                    codeHint = cand.codeHint,
                    textPx = textPx,
                    hintPx = hintPx,
                    overheadPx = overheadPx,
                    naturalWidthPx = naturalPx
                )
            )
        }
        val measuredCount = baseMeasured.size

        // Fast-path check when expand button is not forced (candidates.size <= 2 and no more pages / syllables).
        var showExpandButton = alwaysShowExpandButton
        if (!showExpandButton) {
            val noExpandAvailPx = computeAvailableCandidatesPx(
                totalWidthPx = effectiveTotalPx,
                orqControlsWidthPx = orqControlsWidthPx,
                showExpandButton = false,
                metrics = baseMetrics,
                density = safeDensity
            )
            val spacingPx = baseMetrics.itemSpacingDp * safeDensity
            val sumNatural = baseMeasured.fold(0f) { acc, it -> acc + it.naturalWidthPx } +
                spacingPx * (baseMeasured.size - 1).coerceAtLeast(0)
            if (sumNatural <= noExpandAvailPx) {
                val primary = baseMeasured[0].toNaturalChip(
                    isPrimary = true,
                    isPromotedShortEntry = false,
                    padDp = baseMetrics.primaryHorizontalPaddingDp
                )
                val tail = if (baseMeasured.size > 1) {
                    listOf(
                        baseMeasured[1].toNaturalChip(
                            isPrimary = false,
                            isPromotedShortEntry = false,
                            padDp = baseMetrics.horizontalPaddingDp
                        )
                    )
                } else {
                    emptyList()
                }
                return Flypy14StripPlan(
                    metrics = baseMetrics,
                    primaryChip = primary,
                    tailChips = tail,
                    firstScreenCount = baseMeasured.size,
                    showExpandButton = false,
                    hasTruncatedItem = false,
                    measuredCount = measuredCount,
                    availableCandidatesPx = noExpandAvailPx
                )
            }
            // At least one item overflows -> reserve expand button so user can inspect full text.
            showExpandButton = true
        }

        // Compute the P3 legacy baseline complete-prefix count as a global hard protection floor:
        // P3 deducted (42 + 8)dp for expand button, 8dp between items, and 24dp horizontal padding + 15.5sp text per item.
        val legacyP3PrefixCount = computeLegacyP3CompletePrefixCount(
            measured = baseMeasured,
            totalWidthPx = effectiveTotalPx,
            orqControlsWidthPx = orqControlsWidthPx,
            showExpandButton = showExpandButton,
            density = safeDensity
        )

        // Determine if padding compression helps under horizontal contention (reuses measured textPx!).
        val baseAvailPx = computeAvailableCandidatesPx(
            totalWidthPx = effectiveTotalPx,
            orqControlsWidthPx = orqControlsWidthPx,
            showExpandButton = showExpandButton,
            metrics = baseMetrics,
            density = safeDensity
        )
        val legacyPrefixFitsBase = prefixFitsInWidth(
            measured = baseMeasured,
            prefixCount = legacyP3PrefixCount,
            spacingPx = baseMetrics.itemSpacingDp * safeDensity,
            availablePx = baseAvailPx
        )
        val needsCompression = !legacyPrefixFitsBase || when {
            baseMeasured.size == 1 -> baseMeasured[0].naturalWidthPx > baseAvailPx
            else -> {
                val pairWidth = baseMeasured[0].naturalWidthPx +
                    baseMetrics.itemSpacingDp * safeDensity +
                    baseMeasured[1].naturalWidthPx
                pairWidth > baseAvailPx
            }
        }

        val activeMetrics = if (needsCompression) {
            resolveMetrics(effectiveTotalPx, safeDensity, safeScale, compressed = true)
        } else {
            baseMetrics
        }
        val availablePx = computeAvailableCandidatesPx(
            totalWidthPx = effectiveTotalPx,
            orqControlsWidthPx = orqControlsWidthPx,
            showExpandButton = showExpandButton,
            metrics = activeMetrics,
            density = safeDensity
        )
        val spacingPx = activeMetrics.itemSpacingDp * safeDensity
        val minChipPx = activeMetrics.minChipWidthDp * safeDensity

        // Recompute chip overheads & natural widths with activeMetrics (0 extra font measurements!).
        val activeMeasured = if (needsCompression) {
            baseMeasured.map { item ->
                val padDp = if (item.index == 0) activeMetrics.primaryHorizontalPaddingDp else activeMetrics.horizontalPaddingDp
                val overheadPx = chipOverheadPx(padDp, item.hintPx, activeMetrics, safeDensity)
                val naturalPx = max(minChipPx, item.textPx + overheadPx)
                item.copy(overheadPx = overheadPx, naturalWidthPx = naturalPx)
            }
        } else {
            baseMeasured
        }
        // Global hard guard: if narrow-glyph minChipPx ever caused the P3-visible prefix to exceed
        // availablePx, cap those prefix items' effective floor to their P3 width so they never get dropped.
        val measured = if (legacyP3PrefixCount > 0 &&
            !prefixFitsInWidth(activeMeasured, legacyP3PrefixCount, spacingPx, availablePx)
        ) {
            activeMeasured.map { item ->
                if (item.index < legacyP3PrefixCount) {
                    val legacyItemPx = legacyP3ItemWidthPx(item, safeDensity)
                    val contentPx = item.textPx + item.overheadPx
                    item.copy(naturalWidthPx = max(contentPx, min(item.naturalWidthPx, legacyItemPx)))
                } else {
                    item
                }
            }
        } else {
            activeMeasured
        }

        val sampleCharPx = cachedMeasureText("汉", false, activeMetrics).coerceAtLeast(10f * safeDensity)
        val secondaryOverheadBasePx = chipOverheadPx(activeMetrics.horizontalPaddingDp, 0f, activeMetrics, safeDensity)

        val peerCpsLimit = min(measured.size, PEER_COMPARE_LIMIT)
        fun peersFor(index: Int): List<IntArray> {
            if (peerCpsLimit <= 1) return emptyList()
            val peers = ArrayList<IntArray>(peerCpsLimit - 1)
            for (j in 0 until peerCpsLimit) {
                if (j != index) peers.add(measured[j].codePoints)
            }
            return peers
        }

        fun buildTruncatedChip(
            item: MeasuredCandidate,
            isPrimary: Boolean,
            budgetPx: Float
        ): Flypy14PlannedChip {
            val padDp = if (isPrimary) activeMetrics.primaryHorizontalPaddingDp else activeMetrics.horizontalPaddingDp
            val clampedBudget = budgetPx.coerceAtLeast(minChipPx)
            val maxTextPx = (clampedBudget - item.overheadPx).coerceAtLeast(sampleCharPx)
            val abbreviated = abbreviateToFit(
                selfCps = item.codePoints,
                peerCpsList = peersFor(item.index),
                maxTextPx = maxTextPx,
                measurePx = { candidateText -> cachedMeasureText(candidateText, isPrimary, activeMetrics) }
            )
            val abbrTextPx = cachedMeasureText(abbreviated, isPrimary, activeMetrics)
            val actualWidthPx = min(
                clampedBudget,
                max(minChipPx, abbrTextPx + item.overheadPx)
            )
            val truncated = abbreviated != item.fullText
            return Flypy14PlannedChip(
                originalIndex = item.index,
                fullText = item.fullText,
                displayText = abbreviated,
                codeHint = item.codeHint,
                isPrimary = isPrimary,
                isTruncated = truncated,
                isPromotedShortEntry = false,
                horizontalPaddingDp = padDp,
                maxWidthPx = clampedBudget,
                estimatedWidthPx = actualWidthPx
            )
        }

        // Single candidate that overflowed availablePx.
        if (measured.size == 1) {
            val primary = if (measured[0].naturalWidthPx <= availablePx) {
                measured[0].toNaturalChip(true, false, activeMetrics.primaryHorizontalPaddingDp)
            } else {
                buildTruncatedChip(measured[0], isPrimary = true, budgetPx = availablePx)
            }
            return Flypy14StripPlan(
                metrics = activeMetrics,
                primaryChip = primary,
                tailChips = emptyList(),
                firstScreenCount = 1,
                showExpandButton = showExpandButton || primary.isTruncated,
                hasTruncatedItem = primary.isTruncated,
                measuredCount = measuredCount,
                availableCandidatesPx = availablePx
            )
        }

        val minDistinguishableSecondaryPx = max(minChipPx * 1.8f, sampleCharPx * 3.2f + secondaryOverheadBasePx)
        val primaryItem = measured[0]
        val secondItem = measured[1]

        // Step 1: Allocate Primary chip (always fixed at originalIndex = 0).
        // Hard protection: if primary fits completely in availablePx, NEVER abbreviate it.
        // Only when primary itself exceeds availablePx may we abbreviate it (preserving distinguishing part
        // and reserving room for a fitting short entry / runner-up).
        val primaryChip: Flypy14PlannedChip = if (primaryItem.naturalWidthPx <= availablePx) {
            primaryItem.toNaturalChip(true, false, activeMetrics.primaryHorizontalPaddingDp)
        } else if (availablePx < minChipPx * 2f + spacingPx) {
            buildTruncatedChip(primaryItem, isPrimary = true, budgetPx = availablePx)
        } else {
            val bestShortIdx = findBestShortEntryIndex(measured, availablePx)
            val bestShortWidthPx = bestShortIdx?.let { measured[it].naturalWidthPx } ?: 0f
            val reserveForRestPx = if (bestShortIdx != null && bestShortWidthPx + spacingPx <= availablePx * 0.45f) {
                spacingPx + bestShortWidthPx
            } else {
                min(spacingPx + secondItem.naturalWidthPx, availablePx * 0.42f)
            }
            val minPrimaryFloor = min(availablePx, max(minChipPx, availablePx * 0.48f))
            val primaryMaxPx = (availablePx - reserveForRestPx)
                .coerceAtLeast(minPrimaryFloor)
                .coerceAtMost(availablePx)
            buildTruncatedChip(primaryItem, isPrimary = true, budgetPx = primaryMaxPx)
        }

        // Step 2: Greedily place all consecutive original-order candidates that fit completely.
        // Never displace or abbreviate any candidate that can fit naturally in original order;
        // only at the FIRST item that cannot fit completely may we fill the leftover gap with
        // a fitting high-score short entry or a distinguishing abbreviation.
        val firstScreenTail = ArrayList<Flypy14PlannedChip>()
        val placedIndices = HashSet<Int>(windowSize).apply { add(0) }
        var remainingPx = (availablePx - primaryChip.estimatedWidthPx).coerceAtLeast(0f)

        fun placeNatural(idx: Int, promoted: Boolean) {
            val item = measured[idx]
            firstScreenTail.add(
                item.toNaturalChip(
                    isPrimary = false,
                    isPromotedShortEntry = promoted,
                    padDp = activeMetrics.horizontalPaddingDp
                )
            )
            placedIndices.add(idx)
            remainingPx = (remainingPx - spacingPx - item.naturalWidthPx).coerceAtLeast(0f)
        }

        fun findFittingShortAfter(afterIdx: Int, maxSlotPx: Float): Int? {
            var tier2Candidate: Int? = null
            for (j in (afterIdx + 1) until measured.size) {
                if (j in placedIndices) continue
                val cand = measured[j]
                if (cand.naturalWidthPx > maxSlotPx) continue
                val len = cand.codePoints.size
                if (len in 1..2) return j
                if (len == 3 && tier2Candidate == null) tier2Candidate = j
            }
            return tier2Candidate
        }

        var i = 1
        while (i < measured.size) {
            val slotAvailPx = remainingPx - spacingPx
            val item = measured[i]
            if (item.naturalWidthPx <= slotAvailPx) {
                placeNatural(i, promoted = false)
                i++
                continue
            }
            if (slotAvailPx < minChipPx) break

            // `i` is the FIRST candidate that cannot fit completely in `slotAvailPx`.
            // Prefer promoting 1 fitting high-score short entry into the leftover gap; otherwise
            // abbreviate `item` if the leftover gap is wide enough to remain distinguishable.
            val promotableShort = findFittingShortAfter(i, slotAvailPx)
            if (promotableShort != null) {
                placeNatural(promotableShort, promoted = true)
            } else if (slotAvailPx >= minDistinguishableSecondaryPx) {
                val chip = buildTruncatedChip(item, isPrimary = false, budgetPx = slotAvailPx)
                firstScreenTail.add(chip)
                placedIndices.add(i)
                remainingPx = (remainingPx - spacingPx - chip.estimatedWidthPx).coerceAtLeast(0f)
            }
            break
        }

        // Step 3: Append ALL remaining candidates (1 until candidates.size) in exact original order.
        // Zero duplicates, zero omissions, zero measurement for indices >= MAX_MEASURE_WINDOW.
        val tailChips = ArrayList<Flypy14PlannedChip>(candidates.size - 1)
        tailChips.addAll(firstScreenTail)

        val scrollMaxChipPx = max(availablePx, minChipPx * 2f)
        for (idx in 1 until candidates.size) {
            if (idx in placedIndices) continue
            if (idx < measured.size) {
                val item = measured[idx]
                if (item.naturalWidthPx > scrollMaxChipPx) {
                    tailChips.add(buildTruncatedChip(item, isPrimary = false, budgetPx = scrollMaxChipPx))
                } else {
                    tailChips.add(
                        item.toNaturalChip(
                            isPrimary = false,
                            isPromotedShortEntry = false,
                            padDp = activeMetrics.horizontalPaddingDp
                        )
                    )
                }
            } else {
                // Unmeasured lazy tail item beyond MAX_MEASURE_WINDOW.
                val cand = candidates[idx]
                val fullText = normalizeDisplayText(cand)
                val cpsCount = fullText.codePointCount(0, fullText.length)
                val clampMaxPx = if (cpsCount > 12) scrollMaxChipPx else null
                tailChips.add(
                    Flypy14PlannedChip(
                        originalIndex = idx,
                        fullText = fullText,
                        displayText = fullText,
                        codeHint = cand.codeHint,
                        isPrimary = false,
                        isTruncated = false,
                        isPromotedShortEntry = false,
                        horizontalPaddingDp = activeMetrics.horizontalPaddingDp,
                        maxWidthPx = clampMaxPx,
                        estimatedWidthPx = 0f
                    )
                )
            }
        }

        val hasTruncated = primaryChip.isTruncated || tailChips.any { it.isTruncated }
        val firstScreenCount = 1 + firstScreenTail.size

        return Flypy14StripPlan(
            metrics = activeMetrics,
            primaryChip = primaryChip,
            tailChips = tailChips,
            firstScreenCount = firstScreenCount,
            showExpandButton = showExpandButton || hasTruncated,
            hasTruncatedItem = hasTruncated,
            measuredCount = measuredCount,
            availableCandidatesPx = availablePx
        )
    }

    /**
     * Resolves single-layer borderless flat strip metrics for P5.1 14-key Xiaohe:
     * - 40.dp strip height & permanent 40.dp expand button slot,
     * - 16.sp candidate text (with [fontScale] vertical-clip protection inside 40.dp),
     * - primary horizontal padding sum = 20.dp (10.dp each side) & min width >= 44.dp,
     * - secondary horizontal padding sum = 18.dp (9.dp each side) & min width >= 40.dp.
     */
    fun resolveFlatMetrics(
        totalWidthPx: Float,
        density: Float,
        fontScale: Float
    ): Flypy14StripMetrics {
        val safeScale = fontScale.coerceAtLeast(0.75f)
        // Respect system fontScale while preventing vertical clipping inside the 40.dp flat row.
        val textFontSp = min(FLAT_TEXT_FONT_SP, 27f / safeScale)
        val lineHeightSp = min(textFontSp * 1.18f, 32f / safeScale)
        val hintFontSp = min(10f, 14f / safeScale)

        return Flypy14StripMetrics(
            horizontalPaddingDp = FLAT_SECONDARY_HORIZONTAL_PAD_DP,
            primaryHorizontalPaddingDp = FLAT_PRIMARY_HORIZONTAL_PAD_DP,
            itemSpacingDp = 0f,
            hintGapDp = 3f,
            textFontSp = textFontSp,
            lineHeightSp = lineHeightSp,
            hintFontSp = hintFontSp,
            minChipWidthDp = FLAT_SECONDARY_MIN_WIDTH_DP,
            expandButtonWidthDp = FLAT_EXPAND_BUTTON_WIDTH_DP
        )
    }

    /**
     * Computes a deterministic P5.1 single-layer borderless flat strip plan for 14-key Xiaohe,
     * independent of the legacy P4 [plan] method:
     * - Reserves a permanent 40.dp expand slot from [totalWidthPx].
     * - Measures at most [MAX_MEASURE_WINDOW] (16) leading candidates at 16.sp (fontScale-guarded).
     * - Evaluates the P4 legacy baseline on `(totalWidthPx - legacyOuterMarginDeltaDp)` (matching
     *   the old 12.dp outer padding vs new 6.dp outer padding). If natural sequential flat layout
     *   would lose any complete (untruncated) P4 first-screen candidate by original index, preserves
     *   the P4 widths, promoted-short-entry order, first screen, and matching typography so font
     *   sizing never causes mid-character clipping.
     */
    fun planFlat(
        candidates: List<FlypyCandidate>,
        totalWidthPx: Float,
        density: Float,
        fontScale: Float,
        orqControlsWidthPx: Float = 0f,
        alwaysShowExpandButton: Boolean = true,
        legacyOuterMarginDeltaDp: Float = FLAT_LEGACY_OUTER_MARGIN_DELTA_DP,
        measureTextPx: (text: String, isPrimary: Boolean, metrics: Flypy14StripMetrics) -> Float,
        measureHintPx: (hintText: String, metrics: Flypy14StripMetrics) -> Float = { hint, m ->
            hint.length * m.hintFontSp * 0.6f * fontScale.coerceAtLeast(0.75f) * density.coerceAtLeast(0.5f)
        }
    ): Flypy14StripPlan {
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeScale = fontScale.coerceAtLeast(0.75f)
        val effectiveTotalPx = if (totalWidthPx > 0f) totalWidthPx else 320f * safeDensity
        val flatMetrics = resolveFlatMetrics(effectiveTotalPx, safeDensity, safeScale)

        val showExpand = alwaysShowExpandButton || candidates.isNotEmpty()
        val orqReservedPx = if (orqControlsWidthPx > 0f) ceil(orqControlsWidthPx + 4f * safeDensity) else 0f
        val expandReservedPx = if (showExpand) ceil(FLAT_EXPAND_BUTTON_WIDTH_DP * safeDensity) else 0f
        val flatAvailablePx = floor((effectiveTotalPx - expandReservedPx - orqReservedPx).coerceAtLeast(0f))

        if (candidates.isEmpty()) {
            return Flypy14StripPlan(
                metrics = flatMetrics,
                primaryChip = null,
                tailChips = emptyList(),
                firstScreenCount = 0,
                showExpandButton = showExpand,
                hasTruncatedItem = false,
                measuredCount = 0,
                availableCandidatesPx = flatAvailablePx
            )
        }

        // Compute legacy P4 baseline under old 12.dp outer margins (12.dp narrower than new 6.dp outer margins).
        val legacyDeltaPx = legacyOuterMarginDeltaDp.coerceAtLeast(0f) * safeDensity
        val legacyTotalWidthPx = (effectiveTotalPx - legacyDeltaPx).coerceAtLeast(0f)
        val legacyPlan = plan(
            candidates = candidates,
            totalWidthPx = legacyTotalWidthPx,
            density = safeDensity,
            fontScale = safeScale,
            orqControlsWidthPx = orqControlsWidthPx,
            alwaysShowExpandButton = alwaysShowExpandButton,
            measureTextPx = measureTextPx,
            measureHintPx = measureHintPx
        )

        val legacyFirstScreen = ArrayList<Flypy14PlannedChip>(legacyPlan.firstScreenCount.coerceAtLeast(0))
        legacyPlan.primaryChip?.let { legacyFirstScreen.add(it) }
        val legacyTailFirstCount = (legacyPlan.firstScreenCount - if (legacyPlan.primaryChip != null) 1 else 0)
            .coerceAtLeast(0)
        for (idx in 0 until min(legacyTailFirstCount, legacyPlan.tailChips.size)) {
            legacyFirstScreen.add(legacyPlan.tailChips[idx])
        }
        val legacyCompleteIndices = HashSet<Int>(legacyFirstScreen.size)
        for (chip in legacyFirstScreen) {
            if (!chip.isTruncated) {
                legacyCompleteIndices.add(chip.originalIndex)
            }
        }

        // Measure only the leading MAX_MEASURE_WINDOW (16) items with 16.sp flat metrics.
        val textCache = HashMap<String, Float>(32)
        val hintCache = HashMap<String, Float>(8)

        fun cachedMeasureText(text: String, isPrimary: Boolean, m: Flypy14StripMetrics): Float {
            val key = "${if (isPrimary) '1' else '0'}_${m.textFontSp}_$text"
            return textCache.getOrPut(key) {
                ceil(measureTextPx(text, isPrimary, m).coerceAtLeast(0f))
            }
        }

        fun cachedMeasureHint(hint: String, m: Flypy14StripMetrics): Float {
            if (hint.isEmpty()) return 0f
            val formatted = "〔$hint〕"
            val key = "${m.hintFontSp}_$formatted"
            return hintCache.getOrPut(key) {
                ceil(measureHintPx(formatted, m).coerceAtLeast(0f))
            }
        }

        val windowSize = min(candidates.size, MAX_MEASURE_WINDOW)
        val flatMeasured = ArrayList<MeasuredCandidate>(windowSize)
        val primaryMinPx = FLAT_PRIMARY_MIN_WIDTH_DP * safeDensity
        val secondaryMinPx = FLAT_SECONDARY_MIN_WIDTH_DP * safeDensity

        for (i in 0 until windowSize) {
            val cand = candidates[i]
            val fullText = normalizeDisplayText(cand)
            val cps = toCodePoints(fullText)
            val isPrimary = i == 0
            val textPx = cachedMeasureText(fullText, isPrimary, flatMetrics)
            val hintPx = cachedMeasureHint(cand.codeHint, flatMetrics)
            val padDp = if (isPrimary) flatMetrics.primaryHorizontalPaddingDp else flatMetrics.horizontalPaddingDp
            val overheadPx = flatOverheadPx(padDp, hintPx, flatMetrics, safeDensity)
            val minWidthPx = if (isPrimary) primaryMinPx else secondaryMinPx
            val naturalPx = ceil(max(minWidthPx, textPx + overheadPx))
            flatMeasured.add(
                MeasuredCandidate(
                    index = i,
                    fullText = fullText,
                    codePoints = cps,
                    codeHint = cand.codeHint,
                    textPx = textPx,
                    hintPx = hintPx,
                    overheadPx = overheadPx,
                    naturalWidthPx = naturalPx
                )
            )
        }
        val measuredCount = flatMeasured.size

        // Natural sequential flat placement in flatAvailablePx (no reordering, no half-cut glyphs).
        var naturalCount = 0
        var naturalUsedPx = 0f
        for (idx in 0 until flatMeasured.size) {
            val item = flatMeasured[idx]
            if (naturalUsedPx + item.naturalWidthPx <= flatAvailablePx) {
                naturalUsedPx += item.naturalWidthPx
                naturalCount++
            } else {
                break
            }
        }

        val preservesAllLegacyComplete = legacyCompleteIndices.all { it < naturalCount }
        val preservesLegacy = preservesAllLegacyComplete && (naturalCount > 0 || legacyPlan.firstScreenCount <= 1)

        if (!preservesLegacy) {
            // Preserve P4 widths, promoted-short-entry order, first screen, and matching font metrics
            // (never swapping only the font to 16.sp which would clip glyphs inside P4 widths).
            val legacySpacingPx = legacyPlan.metrics.itemSpacingDp * safeDensity
            val legacyFirstScreenWidthPx = legacyFirstScreen.foldIndexed(0f) { idx, acc, chip ->
                acc + (if (idx == 0) 0f else legacySpacingPx) + chip.estimatedWidthPx
            }
            val fallbackShowExpand = showExpand && (legacyPlan.showExpandButton || legacyFirstScreenWidthPx <= flatAvailablePx)
            val fallbackExpandWidthDp = if (fallbackShowExpand) {
                FLAT_EXPAND_BUTTON_WIDTH_DP
            } else {
                legacyPlan.metrics.expandButtonWidthDp
            }
            val fallbackAvailPx = if (fallbackShowExpand) {
                flatAvailablePx
            } else {
                (effectiveTotalPx - orqReservedPx).coerceAtLeast(0f)
            }
            return legacyPlan.copy(
                metrics = legacyPlan.metrics.copy(expandButtonWidthDp = fallbackExpandWidthDp),
                showExpandButton = fallbackShowExpand,
                availableCandidatesPx = fallbackAvailPx
            )
        }

        val sampleCharPx = cachedMeasureText("汉", false, flatMetrics).coerceAtLeast(10f * safeDensity)
        val peerCpsLimit = min(flatMeasured.size, PEER_COMPARE_LIMIT)
        fun peersFor(index: Int): List<IntArray> {
            if (peerCpsLimit <= 1) return emptyList()
            val peers = ArrayList<IntArray>(peerCpsLimit - 1)
            for (j in 0 until peerCpsLimit) {
                if (j != index) peers.add(flatMeasured[j].codePoints)
            }
            return peers
        }

        fun buildFlatTruncatedChip(
            item: MeasuredCandidate,
            isPrimary: Boolean,
            budgetPx: Float
        ): Flypy14PlannedChip {
            val padDp = if (isPrimary) flatMetrics.primaryHorizontalPaddingDp else flatMetrics.horizontalPaddingDp
            val minWidthPx = if (isPrimary) primaryMinPx else secondaryMinPx
            val clampedBudget = budgetPx.coerceAtLeast(minWidthPx)
            val safetyPx = FLAT_TRUNCATE_SAFETY_DP * safeDensity
            val maxTextPx = (clampedBudget - item.overheadPx - safetyPx).coerceAtLeast(sampleCharPx)
            val abbreviated = abbreviateToFit(
                selfCps = item.codePoints,
                peerCpsList = peersFor(item.index),
                maxTextPx = maxTextPx,
                measurePx = { candidateText -> cachedMeasureText(candidateText, isPrimary, flatMetrics) }
            )
            val abbrTextPx = cachedMeasureText(abbreviated, isPrimary, flatMetrics)
            val actualWidthPx = min(
                clampedBudget,
                max(minWidthPx, abbrTextPx + item.overheadPx)
            )
            val truncated = abbreviated != item.fullText
            return Flypy14PlannedChip(
                originalIndex = item.index,
                fullText = item.fullText,
                displayText = abbreviated,
                codeHint = item.codeHint,
                isPrimary = isPrimary,
                isTruncated = truncated,
                isPromotedShortEntry = false,
                horizontalPaddingDp = padDp,
                maxWidthPx = clampedBudget,
                estimatedWidthPx = actualWidthPx
            )
        }

        val primaryChip: Flypy14PlannedChip = if (naturalCount >= 1) {
            flatMeasured[0].toNaturalChip(
                isPrimary = true,
                isPromotedShortEntry = false,
                padDp = flatMetrics.primaryHorizontalPaddingDp
            )
        } else {
            buildFlatTruncatedChip(flatMeasured[0], isPrimary = true, budgetPx = flatAvailablePx)
        }

        val tailChips = ArrayList<Flypy14PlannedChip>((candidates.size - 1).coerceAtLeast(0))
        val scrollMaxChipPx = max(flatAvailablePx, primaryMinPx * 2f)

        for (idx in 1 until candidates.size) {
            if (idx < flatMeasured.size) {
                val item = flatMeasured[idx]
                if (idx < naturalCount) {
                    tailChips.add(
                        item.toNaturalChip(
                            isPrimary = false,
                            isPromotedShortEntry = false,
                            padDp = flatMetrics.horizontalPaddingDp
                        )
                    )
                } else if (item.naturalWidthPx > scrollMaxChipPx) {
                    tailChips.add(buildFlatTruncatedChip(item, isPrimary = false, budgetPx = scrollMaxChipPx))
                } else {
                    tailChips.add(
                        item.toNaturalChip(
                            isPrimary = false,
                            isPromotedShortEntry = false,
                            padDp = flatMetrics.horizontalPaddingDp
                        )
                    )
                }
            } else {
                // Unmeasured lazy tail item beyond MAX_MEASURE_WINDOW (16).
                val cand = candidates[idx]
                val fullText = normalizeDisplayText(cand)
                val cpsCount = fullText.codePointCount(0, fullText.length)
                val clampMaxPx = if (cpsCount > 12) scrollMaxChipPx else null
                tailChips.add(
                    Flypy14PlannedChip(
                        originalIndex = idx,
                        fullText = fullText,
                        displayText = fullText,
                        codeHint = cand.codeHint,
                        isPrimary = false,
                        isTruncated = false,
                        isPromotedShortEntry = false,
                        horizontalPaddingDp = flatMetrics.horizontalPaddingDp,
                        maxWidthPx = clampMaxPx,
                        estimatedWidthPx = 0f
                    )
                )
            }
        }

        val hasTruncated = primaryChip.isTruncated || tailChips.any { it.isTruncated }
        val firstScreenCount = naturalCount.coerceAtLeast(1)

        return Flypy14StripPlan(
            metrics = flatMetrics,
            primaryChip = primaryChip,
            tailChips = tailChips,
            firstScreenCount = firstScreenCount,
            showExpandButton = showExpand || hasTruncated,
            hasTruncatedItem = hasTruncated,
            measuredCount = measuredCount,
            availableCandidatesPx = flatAvailablePx
        )
    }

    /**
     * Abbreviates [text] to fit within [maxTextPx], prioritizing the distinguishing segment
     * relative to [peerTexts] when similar prefixes/suffixes exist, and otherwise using
     * head-tail (`首…尾`) ellipsis. Exposed as a pure function for direct unit testing.
     */
    fun abbreviateCandidateText(
        text: String,
        peerTexts: List<String>,
        maxTextPx: Float,
        measurePx: (String) -> Float
    ): String {
        val selfCps = toCodePoints(text)
        if (selfCps.isEmpty() || measurePx(text) <= maxTextPx) return text
        val peers = peerTexts.map { toCodePoints(it) }
        return abbreviateToFit(selfCps, peers, maxTextPx, measurePx)
    }

    private fun abbreviateToFit(
        selfCps: IntArray,
        peerCpsList: List<IntArray>,
        maxTextPx: Float,
        measurePx: (String) -> Float
    ): String {
        val len = selfCps.size
        if (len <= 1) return sliceCodePoints(selfCps, 0, len)

        // 1. Find the most similar peer (prioritizing shared prefix, then shared prefix + suffix).
        var bestPeer: IntArray? = null
        var bestPrefix = 0
        var bestSuffix = 0
        var bestScore = 0
        for (peer in peerCpsList) {
            if (peer.isEmpty()) continue
            val p = commonPrefixLength(selfCps, peer)
            val s = commonSuffixLength(selfCps, peer, p)
            val score = p * 2 + s
            val isSimilar = p >= 2 || (p >= 1 && s >= 2) || s >= 3
            if (isSimilar && score > bestScore) {
                bestScore = score
                bestPeer = peer
                bestPrefix = p
                bestSuffix = s
            }
        }

        if (bestPeer != null) {
            val diffStart: Int
            val diffEnd: Int
            if (bestPrefix < len - bestSuffix) {
                diffStart = bestPrefix
                diffEnd = len - bestSuffix
            } else {
                diffStart = (len - 1).coerceAtLeast(0)
                diffEnd = len
            }

            // Case A: Distinguishing part is near the END (common long prefix).
            if (diffStart >= len / 2 && len - diffStart <= max(4, len / 2)) {
                val minTailForDiff = (len - diffStart).coerceAtLeast(1)
                // First try head + "…" + tail (preserves both start anchor and distinguishing end).
                val anchorCandidate = sliceCodePoints(selfCps, 0, 1) + ELLIPSIS +
                    sliceCodePoints(selfCps, len - minTailForDiff, len)
                if (1 + minTailForDiff < len && measurePx(anchorCandidate) <= maxTextPx) {
                    var headLen = 1
                    var tailLen = minTailForDiff
                    var best = anchorCandidate
                    var growTailNext = true
                    while (headLen + tailLen + 1 < len) {
                        val nextHead = if (!growTailNext) headLen + 1 else headLen
                        val nextTail = if (growTailNext) tailLen + 1 else tailLen
                        val candidate = sliceCodePoints(selfCps, 0, nextHead) + ELLIPSIS +
                            sliceCodePoints(selfCps, len - nextTail, len)
                        if (measurePx(candidate) <= maxTextPx) {
                            headLen = nextHead
                            tailLen = nextTail
                            best = candidate
                            growTailNext = !growTailNext
                        } else {
                            // Try growing the other side once before stopping.
                            val altHead = if (growTailNext) headLen + 1 else headLen
                            val altTail = if (!growTailNext) tailLen + 1 else tailLen
                            if (altHead + altTail < len) {
                                val alt = sliceCodePoints(selfCps, 0, altHead) + ELLIPSIS +
                                    sliceCodePoints(selfCps, len - altTail, len)
                                if (measurePx(alt) <= maxTextPx) {
                                    headLen = altHead
                                    tailLen = altTail
                                    best = alt
                                    continue
                                }
                            }
                            break
                        }
                    }
                    return best
                }

                // Tight budget: elide the shared prefix ("…区分后缀") so the distinguishing end fits.
                var tailLen = 1
                var best = ELLIPSIS + sliceCodePoints(selfCps, len - 1, len)
                while (tailLen + 1 < len) {
                    val candidate = ELLIPSIS + sliceCodePoints(selfCps, len - (tailLen + 1), len)
                    if (measurePx(candidate) <= maxTextPx) {
                        tailLen++
                        best = candidate
                    } else {
                        break
                    }
                }
                return best
            }

            // Case B: Distinguishing part is in the MIDDLE (shared prefix AND shared suffix).
            if (diffStart > 1 && diffEnd < len - 1) {
                var wStart = diffStart
                var wEnd = min(len, diffStart + 1)
                fun formatWindow(s: Int, e: Int): String {
                    val lead = if (s > 0) ELLIPSIS else ""
                    val trail = if (e < len) ELLIPSIS else ""
                    return lead + sliceCodePoints(selfCps, s, e) + trail
                }

                var best = formatWindow(wStart, wEnd)
                // First expand rightward through the entire distinguishing span.
                while (wEnd < diffEnd) {
                    val candidate = formatWindow(wStart, wEnd + 1)
                    if (measurePx(candidate) <= maxTextPx) {
                        wEnd++
                        best = candidate
                    } else {
                        break
                    }
                }
                // Then expand context symmetrically around [wStart, wEnd).
                var expandLeft = true
                while (wStart > 0 || wEnd < len) {
                    val grew = if (expandLeft && wStart > 0) {
                        val candidate = formatWindow(wStart - 1, wEnd)
                        if (measurePx(candidate) <= maxTextPx) {
                            wStart--
                            best = candidate
                            true
                        } else false
                    } else if (!expandLeft && wEnd < len) {
                        val candidate = formatWindow(wStart, wEnd + 1)
                        if (measurePx(candidate) <= maxTextPx) {
                            wEnd++
                            best = candidate
                            true
                        } else false
                    } else {
                        false
                    }
                    if (!grew) {
                        val altGrew = if (expandLeft && wEnd < len) {
                            val candidate = formatWindow(wStart, wEnd + 1)
                            if (measurePx(candidate) <= maxTextPx) {
                                wEnd++
                                best = candidate
                                true
                            } else false
                        } else if (!expandLeft && wStart > 0) {
                            val candidate = formatWindow(wStart - 1, wEnd)
                            if (measurePx(candidate) <= maxTextPx) {
                                wStart--
                                best = candidate
                                true
                            } else false
                        } else {
                            false
                        }
                        if (!altGrew) break
                    }
                    expandLeft = !expandLeft
                }
                if (wStart == 0 && wEnd == len) return sliceCodePoints(selfCps, 0, len)
                return best
            }
        }

        // 2. Default: Head-tail ("首…尾") ellipsis for long sentences (>= 5 code points).
        if (len >= 5) {
            val baseHeadTail = sliceCodePoints(selfCps, 0, 2) + ELLIPSIS +
                sliceCodePoints(selfCps, len - 1, len)
            if (measurePx(baseHeadTail) <= maxTextPx) {
                var headLen = 2
                var tailLen = 1
                var best = baseHeadTail
                var step = 0
                while (headLen + tailLen + 1 < len) {
                    // ~60% head, ~40% tail.
                    val preferHead = (step % 3) != 1
                    val nextHead = if (preferHead) headLen + 1 else headLen
                    val nextTail = if (preferHead) tailLen else tailLen + 1
                    val candidate = sliceCodePoints(selfCps, 0, nextHead) + ELLIPSIS +
                        sliceCodePoints(selfCps, len - nextTail, len)
                    if (measurePx(candidate) <= maxTextPx) {
                        headLen = nextHead
                        tailLen = nextTail
                        best = candidate
                        step++
                    } else {
                        val altHead = if (preferHead) headLen else headLen + 1
                        val altTail = if (preferHead) tailLen + 1 else tailLen
                        if (altHead + altTail < len) {
                            val alt = sliceCodePoints(selfCps, 0, altHead) + ELLIPSIS +
                                sliceCodePoints(selfCps, len - altTail, len)
                            if (measurePx(alt) <= maxTextPx) {
                                headLen = altHead
                                tailLen = altTail
                                best = alt
                                step++
                                continue
                            }
                        }
                        break
                    }
                }
                return best
            }
        }

        // 3. Fallback: Prefix + "…" (for shorter overflow or ultra-narrow screens).
        var best = sliceCodePoints(selfCps, 0, 1) + ELLIPSIS
        var headLen = 1
        while (headLen + 1 < len) {
            val candidate = sliceCodePoints(selfCps, 0, headLen + 1) + ELLIPSIS
            if (measurePx(candidate) <= maxTextPx) {
                headLen++
                best = candidate
            } else {
                break
            }
        }
        return best
    }

    private fun computeLegacyP3CompletePrefixCount(
        measured: List<MeasuredCandidate>,
        totalWidthPx: Float,
        orqControlsWidthPx: Float,
        showExpandButton: Boolean,
        density: Float
    ): Int {
        val legacyGapPx = 8f * density
        val legacyOrqReserved = if (orqControlsWidthPx > 0f) orqControlsWidthPx + legacyGapPx else 0f
        val legacyExpandReserved = if (showExpandButton) (42f + 8f) * density else 0f
        val legacyAvailPx = (totalWidthPx - legacyOrqReserved - legacyExpandReserved).coerceAtLeast(0f)

        var usedPx = 0f
        var count = 0
        for (item in measured) {
            val itemPx = legacyP3ItemWidthPx(item, density)
            val neededPx = if (count == 0) itemPx else legacyGapPx + itemPx
            if (usedPx + neededPx <= legacyAvailPx) {
                usedPx += neededPx
                count++
            } else {
                break
            }
        }
        return count
    }

    private fun legacyP3ItemWidthPx(item: MeasuredCandidate, density: Float): Float {
        val hintExtra = if (item.hintPx > 0f) 4f * density + item.hintPx else 0f
        return 24f * density + item.textPx + hintExtra
    }

    private fun prefixFitsInWidth(
        measured: List<MeasuredCandidate>,
        prefixCount: Int,
        spacingPx: Float,
        availablePx: Float
    ): Boolean {
        if (prefixCount <= 0) return true
        val limit = min(prefixCount, measured.size)
        var usedPx = 0f
        for (idx in 0 until limit) {
            usedPx += if (idx == 0) measured[idx].naturalWidthPx else spacingPx + measured[idx].naturalWidthPx
            if (usedPx > availablePx) return false
        }
        return true
    }

    private fun findBestShortEntryIndex(
        measured: List<MeasuredCandidate>,
        availablePx: Float
    ): Int? {
        var tier2Idx: Int? = null
        for (i in 1 until measured.size) {
            val item = measured[i]
            val cpLen = item.codePoints.size
            if (cpLen in 1..2 && item.naturalWidthPx <= availablePx * 0.48f) {
                return i
            }
            if (tier2Idx == null && cpLen == 3 && item.naturalWidthPx <= availablePx * 0.38f) {
                tier2Idx = i
            }
        }
        return tier2Idx
    }

    private fun computeAvailableCandidatesPx(
        totalWidthPx: Float,
        orqControlsWidthPx: Float,
        showExpandButton: Boolean,
        metrics: Flypy14StripMetrics,
        density: Float
    ): Float {
        val spacingPx = metrics.itemSpacingDp * density
        val orqReserved = if (orqControlsWidthPx > 0f) orqControlsWidthPx + spacingPx else 0f
        val expandReserved = if (showExpandButton) metrics.expandButtonWidthDp * density + spacingPx else 0f
        return (totalWidthPx - orqReserved - expandReserved).coerceAtLeast(0f)
    }

    private fun chipOverheadPx(
        horizontalPaddingDp: Float,
        hintPx: Float,
        metrics: Flypy14StripMetrics,
        density: Float
    ): Float {
        val padAndBorder = (horizontalPaddingDp * 2f + CHIP_BORDER_SAFETY_DP) * density
        val hintExtra = if (hintPx > 0f) metrics.hintGapDp * density + hintPx else 0f
        return padAndBorder + hintExtra
    }

    private fun flatOverheadPx(
        horizontalPaddingDp: Float,
        hintPx: Float,
        metrics: Flypy14StripMetrics,
        density: Float
    ): Float {
        val padPx = (horizontalPaddingDp * 2f) * density
        val hintExtra = if (hintPx > 0f) metrics.hintGapDp * density + hintPx else 0f
        return padPx + hintExtra
    }

    private fun normalizeDisplayText(cand: FlypyCandidate): String =
        cand.displayText.ifEmpty { cand.text }.replace('\n', '↵')

    private fun toCodePoints(text: String): IntArray {
        val count = text.codePointCount(0, text.length)
        val result = IntArray(count)
        var offset = 0
        for (i in 0 until count) {
            val cp = text.codePointAt(offset)
            result[i] = cp
            offset += Character.charCount(cp)
        }
        return result
    }

    private fun sliceCodePoints(cps: IntArray, start: Int, endExclusive: Int): String {
        val s = start.coerceIn(0, cps.size)
        val e = endExclusive.coerceIn(s, cps.size)
        if (s >= e) return ""
        val sb = StringBuilder(e - s)
        for (i in s until e) {
            sb.appendCodePoint(cps[i])
        }
        return sb.toString()
    }

    private fun commonPrefixLength(a: IntArray, b: IntArray): Int {
        val limit = min(a.size, b.size)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private fun commonSuffixLength(a: IntArray, b: IntArray, afterPrefix: Int): Int {
        val maxSuffix = min(a.size, b.size) - afterPrefix
        var i = 0
        while (i < maxSuffix && a[a.size - 1 - i] == b[b.size - 1 - i]) i++
        return i
    }

    private data class MeasuredCandidate(
        val index: Int,
        val fullText: String,
        val codePoints: IntArray,
        val codeHint: String,
        val textPx: Float,
        val hintPx: Float,
        val overheadPx: Float,
        val naturalWidthPx: Float
    ) {
        fun toNaturalChip(
            isPrimary: Boolean,
            isPromotedShortEntry: Boolean,
            padDp: Float
        ): Flypy14PlannedChip = Flypy14PlannedChip(
            originalIndex = index,
            fullText = fullText,
            displayText = fullText,
            codeHint = codeHint,
            isPrimary = isPrimary,
            isTruncated = false,
            isPromotedShortEntry = isPromotedShortEntry,
            horizontalPaddingDp = padDp,
            maxWidthPx = null,
            estimatedWidthPx = naturalWidthPx
        )
    }
}
