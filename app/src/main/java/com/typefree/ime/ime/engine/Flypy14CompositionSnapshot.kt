package com.typefree.ime.ime.engine

/**
 * In-memory snapshot of an active 14-key Xiaohe Shuangpin (`RIME_DOUBLE_PINYIN_FLYPY_14`)
 * composition captured before clearing code so clear-code undo can safely restore the exact
 * composition state without committing text or recording personalization/user-dict learning.
 */
data class Flypy14CompositionSnapshot(
    val schemaId: String,
    val neuralModelVersion: Long,
    val neuralModelGeneration: Long,
    val neuralAvailable: Boolean,
    val rawCode: String,
    val mergedRawCode: String,
    val remainingCode: String,
    val pendingCommittedPrefix: String,
    val inCompPrefix: String,
    val lockedSegments: List<LockedSegment>,
    val browse: BrowseState? = null,
    val nativeSelectionSteps: List<NativeSelectionStep> = emptyList(),
    val maxCandidates: Int = RimeInputEngine.DEFAULT_PAGE_SIZE,
    val engineInstanceId: Long = 0L,
    val capturedInputRevision: Long = -1L
) {
    data class LockedSegment(
        val lockedCode: String,
        val origTokens: String,
        val startIndex: Int,
        val endIndex: Int,
        val lockedSyllable: String
    )

    data class BrowseState(
        val baseCode: String,
        val options: List<String>,
        val locked: List<String>,
        val lockCount: Int,
        val selected: String
    )

    data class NativeSelectionStep(
        val rawCodeAtSelection: String,
        val rimeCandidateIndex: Int,
        val expectedCandidateText: String,
        val expectedInCompPrefixAfter: String
    )
}
