package com.typefree.ime.ime.candidates

import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlinx.coroutines.flow.MutableStateFlow

internal enum class CandidateFilter(val label: String) {
    ALL("全部"), CHAR("单字"), WORD("词语"), STROKE("笔画");

    fun matches(text: String, prefix: String, strokes: Map<String, String>): Boolean {
        if (this == ALL) return true
        if (text.isEmpty() || !Character.isIdeographic(text.codePointAt(0))) return false
        val single = Character.charCount(text.codePointAt(0)) == text.length
        return when (this) {
            WORD -> !single
            CHAR -> single
            STROKE -> single && (prefix.isEmpty() || strokes[text]?.startsWith(prefix) == true)
            else -> true
        }
    }

    fun indices(items: List<FlypyCandidate>, prefix: String, strokes: Map<String, String>) =
        items.indices.filter { matches(items[it].text, prefix, strokes) }
}

internal object StrokeIndex {
    val entries = MutableStateFlow<Map<String, String>>(emptyMap())
    fun load(lines: Sequence<String>) {
        entries.value = lines.filter { it.contains('\t') && !it.startsWith('#') }
            .associate { it.substringBefore('\t') to it.substringAfter('\t') }
    }
}

internal data class Flypy14FilterState(
    val filter: CandidateFilter = CandidateFilter.ALL,
    val strokePrefix: String = ""
)

internal data class Flypy14EmptyPageKey(
    val sessionToken: Int,
    val baseCodeKey: String,
    val composingCode: String,
    val activeSyllable: String,
    val filter: CandidateFilter,
    val strokePrefix: String
)

internal enum class Flypy14EmptyLoadPhase {
    IDLE,
    LOADING,
    STALLED
}

internal data class Flypy14EmptyLoadState(
    val pageKey: Flypy14EmptyPageKey,
    val phase: Flypy14EmptyLoadPhase = Flypy14EmptyLoadPhase.IDLE,
    val lastRequestedCandidateCount: Int = -1,
    val autoRequestCount: Int = 0,
    val manualRetryCount: Int = 0,
    val requestToken: Int = 0
) {
    val canManualRetry: Boolean
        get() = phase == Flypy14EmptyLoadPhase.STALLED &&
            manualRetryCount < Flypy14FilterPolicy.MAX_MANUAL_RETRIES
}

internal enum class Flypy14EmptyActionType {
    UNDO_STROKE,
    SHOW_ALL,
    RETRY_LOAD
}

internal data class Flypy14EmptyActionSpec(
    val type: Flypy14EmptyActionType,
    val label: String,
    val contentDescription: String,
    val isPrimary: Boolean
)

internal data class Flypy14EmptyStateSpec(
    val title: String,
    val subtitle: String?,
    val isLoading: Boolean,
    val actions: List<Flypy14EmptyActionSpec>,
    val semanticsDescription: String
)

internal object Flypy14FilterPolicy {
    const val MAX_STROKE_PREFIX_LENGTH: Int = 32
    const val STALL_TIMEOUT_MS: Long = 1_800L
    const val MAX_EMPTY_AUTO_REQUESTS: Int = 12
    const val MAX_MANUAL_RETRIES: Int = 1

    private const val STROKE_SYMBOLS: String = "一丨丿丶乛"

    /** Only original candidate index 0 carries primary/default-commit styling. */
    fun isPrimaryCandidate(originalIndex: Int): Boolean = originalIndex == 0

    fun selectFilter(target: CandidateFilter): Flypy14FilterState =
        Flypy14FilterState(filter = target, strokePrefix = "")

    fun updateStrokePrefix(
        current: Flypy14FilterState,
        nextPrefix: String
    ): Flypy14FilterState = current.copy(
        strokePrefix = nextPrefix.take(MAX_STROKE_PREFIX_LENGTH)
    )

    /** Removes only the last stroke while keeping STROKE filter, active reading, and composing code. */
    fun undoLastStroke(current: Flypy14FilterState): Flypy14FilterState {
        if (current.filter != CandidateFilter.STROKE || current.strokePrefix.isEmpty()) {
            return current
        }
        return current.copy(strokePrefix = current.strokePrefix.dropLast(1))
    }

    /** Clears filter type and stroke prefix while preserving active reading and locked/composing syllables. */
    fun showAll(current: Flypy14FilterState): Flypy14FilterState =
        Flypy14FilterState(filter = CandidateFilter.ALL, strokePrefix = "")

    /** 14-key never auto-clears the active filter or stroke prefix when filtered results are empty. */
    fun onEmptyResult(current: Flypy14FilterState): Flypy14FilterState = current

    fun formatStrokePrefix(prefix: String): String = buildString(prefix.length) {
        for (ch in prefix) {
            val index = ch - '1'
            if (index in STROKE_SYMBOLS.indices) {
                append(STROKE_SYMBOLS[index])
            }
        }
    }

    fun syncEmptyLoadState(
        current: Flypy14EmptyLoadState,
        pageKey: Flypy14EmptyPageKey,
        visibleCount: Int,
        candidateCount: Int,
        hasMoreCandidates: Boolean
    ): Flypy14EmptyLoadState {
        val base = if (current.pageKey == pageKey) current else Flypy14EmptyLoadState(pageKey = pageKey)
        if (visibleCount > 0 || !hasMoreCandidates) {
            return if (base.phase == Flypy14EmptyLoadPhase.IDLE) {
                base
            } else {
                base.copy(phase = Flypy14EmptyLoadPhase.IDLE)
            }
        }
        val madeProgress = candidateCount > base.lastRequestedCandidateCount
        return when {
            madeProgress && base.autoRequestCount < MAX_EMPTY_AUTO_REQUESTS -> base.copy(
                phase = Flypy14EmptyLoadPhase.LOADING,
                lastRequestedCandidateCount = candidateCount,
                autoRequestCount = base.autoRequestCount + 1,
                requestToken = base.requestToken + 1
            )
            madeProgress -> base.copy(
                phase = Flypy14EmptyLoadPhase.STALLED,
                lastRequestedCandidateCount = candidateCount
            )
            else -> base
        }
    }

    fun onLoadTimeout(
        current: Flypy14EmptyLoadState,
        expectedPageKey: Flypy14EmptyPageKey,
        expectedToken: Int
    ): Flypy14EmptyLoadState {
        if (current.pageKey != expectedPageKey ||
            current.requestToken != expectedToken ||
            current.phase != Flypy14EmptyLoadPhase.LOADING
        ) {
            return current
        }
        return current.copy(phase = Flypy14EmptyLoadPhase.STALLED)
    }

    fun requestManualRetry(
        current: Flypy14EmptyLoadState,
        pageKey: Flypy14EmptyPageKey,
        visibleCount: Int,
        candidateCount: Int,
        hasMoreCandidates: Boolean
    ): Flypy14EmptyLoadState {
        if (current.pageKey != pageKey ||
            visibleCount > 0 ||
            !hasMoreCandidates ||
            !current.canManualRetry
        ) {
            return current
        }
        return current.copy(
            phase = Flypy14EmptyLoadPhase.LOADING,
            lastRequestedCandidateCount = candidateCount,
            manualRetryCount = current.manualRetryCount + 1,
            requestToken = current.requestToken + 1
        )
    }

    fun resolveEmptyState(
        filter: CandidateFilter,
        strokePrefix: String,
        hasMoreCandidates: Boolean,
        loadState: Flypy14EmptyLoadState
    ): Flypy14EmptyStateSpec {
        val hasStrokePrefix = filter == CandidateFilter.STROKE && strokePrefix.isNotEmpty()
        val canShowAll = filter != CandidateFilter.ALL || strokePrefix.isNotEmpty()
        val isLoading = hasMoreCandidates && loadState.phase == Flypy14EmptyLoadPhase.LOADING
        val isStalled = hasMoreCandidates && loadState.phase == Flypy14EmptyLoadPhase.STALLED
        val canRetry = hasMoreCandidates && loadState.canManualRetry
        val formattedStrokes = if (hasStrokePrefix) formatStrokePrefix(strokePrefix) else ""

        val actions = buildList {
            if (hasStrokePrefix) {
                add(
                    Flypy14EmptyActionSpec(
                        type = Flypy14EmptyActionType.UNDO_STROKE,
                        label = "撤回一笔",
                        contentDescription = "撤回最后一笔",
                        isPrimary = true
                    )
                )
            }
            if (canShowAll) {
                add(
                    Flypy14EmptyActionSpec(
                        type = Flypy14EmptyActionType.SHOW_ALL,
                        label = "查看全部",
                        contentDescription = "查看全部候选，保留当前读音和组词",
                        isPrimary = !hasStrokePrefix
                    )
                )
            }
            if (canRetry) {
                add(
                    Flypy14EmptyActionSpec(
                        type = Flypy14EmptyActionType.RETRY_LOAD,
                        label = "重试",
                        contentDescription = "重试加载更多候选",
                        isPrimary = !hasStrokePrefix && !canShowAll
                    )
                )
            }
        }

        val title = when {
            isLoading -> "继续查找…"
            isStalled && canRetry -> "加载暂无进展"
            isStalled -> "未找到更多匹配"
            hasStrokePrefix -> "无「$formattedStrokes」笔画候选"
            filter == CandidateFilter.CHAR -> "暂无单字候选"
            filter == CandidateFilter.WORD -> "暂无词语候选"
            filter == CandidateFilter.STROKE -> "暂无笔画候选"
            else -> "暂无匹配候选"
        }

        val subtitle = when {
            isLoading && hasStrokePrefix -> "正在查找笔画「$formattedStrokes」"
            isLoading && filter != CandidateFilter.ALL -> "正在查找${filter.label}候选"
            isLoading -> null
            isStalled && hasStrokePrefix -> "可撤回一笔、查看全部或重试"
            isStalled && canShowAll && canRetry -> "可查看全部或重试一次"
            isStalled && canRetry -> "可手动重试一次"
            hasStrokePrefix -> "可撤回一笔或查看全部"
            canShowAll -> "可查看全部，保留当前读音和组词"
            else -> null
        }

        val semanticsDescription = if (subtitle != null) "$title，$subtitle" else title
        return Flypy14EmptyStateSpec(
            title = title,
            subtitle = subtitle,
            isLoading = isLoading,
            actions = actions,
            semanticsDescription = semanticsDescription
        )
    }
}
