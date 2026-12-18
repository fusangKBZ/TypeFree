package com.typefree.ime.ime.candidates

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.ImeUiState
import kotlin.math.abs
import kotlin.math.ceil

internal data class CandidateGridScrollPosition(
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
    val anchorText: String? = null
)

internal data class CandidateGridScrollKey(
    val sessionToken: Int,
    val baseCode: String,
    val reading: String,
    val filter: CandidateFilter,
    val strokePrefix: String = ""
)

/**
 * Preserves expanded grid scroll offsets per `(session, baseCode, reading, filter, strokePrefix)`
 * across reading switches and collapse/re-expand cycles, bounded to the most recently accessed
 * entries per input and anchored by full candidate text for safe restoration.
 */
internal class CandidateGridScrollStore(
    maxEntries: Int = MAX_ENTRIES
) {
    companion object {
        const val MAX_ENTRIES: Int = 8
    }

    private val entryLimit: Int = maxEntries.coerceAtLeast(1)
    private var activeSessionToken: Int = Int.MIN_VALUE
    private var activeBaseCode: String = ""
    private val positions = LinkedHashMap<CandidateGridScrollKey, CandidateGridScrollPosition>(16, 0.75f, true)

    var lastFilter: CandidateFilter = CandidateFilter.ALL
        private set
    var lastStrokePrefix: String = ""
        private set

    fun syncInput(sessionToken: Int, baseCode: String, isComposing: Boolean) {
        val normalizedBase = if (isComposing) baseCode else ""
        if (!isComposing || normalizedBase.isEmpty() ||
            sessionToken != activeSessionToken || normalizedBase != activeBaseCode
        ) {
            positions.clear()
            lastFilter = CandidateFilter.ALL
            lastStrokePrefix = ""
            activeSessionToken = sessionToken
            activeBaseCode = normalizedBase
        }
    }

    fun updateFilterState(filter: CandidateFilter, strokePrefix: String) {
        lastFilter = filter
        lastStrokePrefix = strokePrefix
    }

    fun get(key: CandidateGridScrollKey): CandidateGridScrollPosition {
        if (key.sessionToken != activeSessionToken || key.baseCode != activeBaseCode) {
            return CandidateGridScrollPosition()
        }
        return positions[key] ?: CandidateGridScrollPosition()
    }

    fun resolve(
        key: CandidateGridScrollKey,
        visibleCount: Int,
        textAtVisibleIndex: (Int) -> String?
    ): CandidateGridScrollPosition {
        if (visibleCount <= 0) return CandidateGridScrollPosition()
        val saved = get(key)
        val anchor = saved.anchorText ?: return CandidateGridScrollPosition()
        val savedIndex = saved.firstVisibleItemIndex
        val savedOffset = saved.firstVisibleItemScrollOffset.coerceAtLeast(0)
        if (savedIndex in 0 until visibleCount && textAtVisibleIndex(savedIndex) == anchor) {
            return CandidateGridScrollPosition(
                firstVisibleItemIndex = savedIndex,
                firstVisibleItemScrollOffset = savedOffset,
                anchorText = anchor
            )
        }
        var matchedIndex = -1
        for (index in 0 until visibleCount) {
            if (textAtVisibleIndex(index) == anchor) {
                if (matchedIndex != -1) {
                    return CandidateGridScrollPosition()
                }
                matchedIndex = index
            }
        }
        return if (matchedIndex >= 0) {
            CandidateGridScrollPosition(
                firstVisibleItemIndex = matchedIndex,
                firstVisibleItemScrollOffset = savedOffset,
                anchorText = anchor
            )
        } else {
            CandidateGridScrollPosition()
        }
    }

    fun save(key: CandidateGridScrollKey, position: CandidateGridScrollPosition) {
        if (key.sessionToken != activeSessionToken || key.baseCode != activeBaseCode || activeBaseCode.isEmpty()) {
            return
        }
        positions[key] = position.copy(
            firstVisibleItemIndex = position.firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffset = position.firstVisibleItemScrollOffset.coerceAtLeast(0)
        )
        while (positions.size > entryLimit) {
            val eldest = positions.entries.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            } else {
                break
            }
        }
    }

    fun clear() {
        positions.clear()
        lastFilter = CandidateFilter.ALL
        lastStrokePrefix = ""
        activeBaseCode = ""
    }
}

internal object CandidatePanelPolicy {
    // The first page is the existing unfiltered ranking. It must remain reachable.
    fun adjacent(options: List<String>, active: String, dx: Float, dy: Float, threshold: Float): String? {
        if (options.isEmpty() || abs(dx) < threshold || abs(dx) <= 1.4f * abs(dy)) return null
        val index = if (active.isEmpty()) -1 else options.indexOf(active).takeIf { it >= 0 } ?: return null
        val next = index + if (dx < 0f) 1 else -1
        return if (next == -1) "" else options.getOrNull(next)
    }

    /**
     * Formats 14-key reading labels for display using middle dots for multi-syllable combos
     * (`"ni hao"` -> `"ni·hao"`), while keeping the underlying option string untouched for actions.
     */
    fun formatFlypy14ReadingLabel(option: String): String {
        if (option.isEmpty()) return "综合"
        if (!option.contains(' ')) return option
        val parts = option.trim().split(' ').filter { it.isNotEmpty() }
        return if (parts.size <= 1) parts.firstOrNull().orEmpty() else parts.joinToString("·")
    }

    fun baseCodeKey(state: ImeUiState): String {
        if (!state.isFlypyComposing) return ""
        val code = if (state.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
            state.flypy14BrowseBaseCode.ifEmpty { state.flypyComposingCode }
        } else {
            state.flypyComposingCode
        }
        if (code.isEmpty() && state.lockedSyllables.isEmpty()) return ""
        return buildString {
            append(state.activeInputScheme.name)
            append('|')
            append(code)
            if (state.lockedSyllables.isNotEmpty()) {
                append('|')
                append(state.lockedSyllables.joinToString("\u001F"))
            }
        }
    }

    fun columns(widthDp: Float, scale: Float) =
        (widthDp / maxOf(43f, 27f * scale)).toInt().coerceIn(1, 16)

    fun rows(heightDp: Float, scale: Float) =
        (heightDp / maxOf(39f, 27f * scale)).toInt().coerceIn(1, 8)

    // Half-column units allow three two-character words to share the width of 4.5 single keys.
    fun span(text: String, unitDp: Float, scale: Float, max: Int): Int {
        val count = text.codePointCount(0, text.length)
        if (count == 1) return minOf(2, max)
        return ceil((count * 18f * scale + 18f) / unitDp).toInt().coerceIn(2, max)
    }

    internal data class ExpandedTextStyleSpec(
        val fontSizeSp: Float,
        val lineHeightSp: Float,
        val maxLines: Int
    )

    /**
     * Preserves 1-line 20sp/18sp rendering for normal entries while allowing super-long sentences
     * (exceeding a full grid row at 18sp) to wrap cleanly inside the fixed P3 equal-height cell.
     */
    internal fun expandedTextStyle(
        text: String,
        rowWidthDp: Float,
        rowHeightDp: Float,
        scale: Float
    ): ExpandedTextStyleSpec {
        val safeScale = scale.coerceAtLeast(0.75f)
        val count = text.codePointCount(0, text.length)
        if (count <= 1) {
            return ExpandedTextStyleSpec(fontSizeSp = 20f, lineHeightSp = 24f, maxLines = 1)
        }
        val singleLineNeededDp = count * 18f * safeScale + 18f
        if (singleLineNeededDp <= rowWidthDp || rowWidthDp <= 0f) {
            return ExpandedTextStyleSpec(fontSizeSp = 18f, lineHeightSp = 22f, maxLines = 1)
        }
        val usableWidthDp = (rowWidthDp - 14f).coerceAtLeast(32f)
        val maxTwoLineFontSp = ((rowHeightDp - 6f) / (2f * 1.15f * safeScale)).coerceIn(11f, 15f)
        val twoLineCapacity = (usableWidthDp / (maxTwoLineFontSp * safeScale)).coerceAtLeast(1f) * 2f
        if (count <= twoLineCapacity) {
            return ExpandedTextStyleSpec(
                fontSizeSp = maxTwoLineFontSp,
                lineHeightSp = maxTwoLineFontSp * 1.12f,
                maxLines = 2
            )
        }
        val maxThreeLineFontSp = ((rowHeightDp - 4f) / (3f * 1.12f * safeScale)).coerceIn(10f, 12.5f)
        return ExpandedTextStyleSpec(
            fontSizeSp = maxThreeLineFontSp,
            lineHeightSp = maxThreeLineFontSp * 1.10f,
            maxLines = 3
        )
    }
}
