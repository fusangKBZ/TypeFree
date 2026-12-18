package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme

/**
 * Pure Kotlin state machine and commit guard for Flypy-14 spacebar long-press voice dictation.
 *
 * Keeps all turn metadata strictly in memory (never persisted to disk) and validates that
 * a protected composing turn only commits when the session, editor field, input revision,
 * raw code, locked syllables, active syllable, input connection, and non-empty result all match.
 */
class Flypy14VoiceGuard {

    data class ComposingState(
        val isFlypy14Active: Boolean,
        val isComposing: Boolean,
        val inputRevision: Long,
        val rawCode: String,
        val lockedSyllables: List<String>,
        val activeSyllable: String
    ) {
        val hasProtectedComposing: Boolean
            get() = isFlypy14Active && isComposing && rawCode.isNotEmpty()

        companion object {
            fun fromUiState(state: ImeUiState): ComposingState {
                val isFlypy14 = state.tabMode == KeyboardTabMode.QWERTY &&
                    state.isFlypyChineseMode &&
                    state.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
                val rawCode = state.flypyComposingCode
                return ComposingState(
                    isFlypy14Active = isFlypy14,
                    isComposing = state.isFlypyComposing && rawCode.isNotEmpty(),
                    inputRevision = state.flypy14InputRevision,
                    rawCode = rawCode,
                    lockedSyllables = state.lockedSyllables,
                    activeSyllable = state.activeSyllable
                )
            }
        }
    }

    data class Snapshot(
        val sessionToken: Int,
        val editorFieldId: Int,
        val composing: ComposingState
    )

    enum class Phase {
        STARTING,
        RECORDING,
        PROCESSING,
        COMMITTED,
        CANCELLED,
        FAILED
    }

    data class Turn(
        val turnId: Long,
        val snapshot: Snapshot,
        val protectComposing: Boolean,
        val phase: Phase = Phase.STARTING
    )

    data class CommitCheckContext(
        val sessionToken: Int,
        val editorFieldId: Int,
        val composing: ComposingState,
        val hasInputConnection: Boolean
    )

    enum class AbortReason {
        NO_ACTIVE_TURN,
        STALE_TURN,
        NOT_PROCESSING,
        CANCELLED,
        ALREADY_COMMITTED,
        EMPTY_RESULT,
        NO_INPUT_CONNECTION,
        SESSION_MISMATCH,
        EDITOR_FIELD_MISMATCH,
        COMPOSING_STATE_CHANGED;

        val isOwnedCurrentTurnFailure: Boolean
            get() = when (this) {
                EMPTY_RESULT,
                NO_INPUT_CONNECTION,
                SESSION_MISMATCH,
                EDITOR_FIELD_MISMATCH,
                COMPOSING_STATE_CHANGED -> true
                NO_ACTIVE_TURN,
                STALE_TURN,
                NOT_PROCESSING,
                CANCELLED,
                ALREADY_COMMITTED -> false
            }
    }

    sealed interface CommitDecision {
        data class Commit(val turn: Turn, val flushComposingFirst: Boolean) : CommitDecision
        data class Abort(val reason: AbortReason) : CommitDecision
    }

    private var nextTurnId: Long = 0L
    private var activeTurn: Turn? = null

    @Synchronized
    fun currentTurn(): Turn? = activeTurn

    @Synchronized
    fun beginPress(
        sessionToken: Int,
        editorFieldId: Int,
        composing: ComposingState
    ): Turn {
        val turn = Turn(
            turnId = ++nextTurnId,
            snapshot = Snapshot(
                sessionToken = sessionToken,
                editorFieldId = editorFieldId,
                composing = composing.copy(lockedSyllables = composing.lockedSyllables.toList())
            ),
            protectComposing = composing.hasProtectedComposing,
            phase = Phase.STARTING
        )
        activeTurn = turn
        return turn
    }

    @Synchronized
    fun markRecordingStarted(turnId: Long): Turn? {
        val current = activeTurn ?: return null
        if (current.turnId != turnId || current.phase != Phase.STARTING) return null
        val updated = current.copy(phase = Phase.RECORDING)
        activeTurn = updated
        return updated
    }

    @Synchronized
    fun consumeRecordingForStop(): Turn? {
        val current = activeTurn ?: return null
        if (current.phase != Phase.RECORDING) return null
        val updated = current.copy(phase = Phase.PROCESSING)
        activeTurn = updated
        return updated
    }

    @Synchronized
    fun isTurnActive(turnId: Long): Boolean {
        val current = activeTurn ?: return false
        return current.turnId == turnId &&
            (current.phase == Phase.STARTING ||
                current.phase == Phase.RECORDING ||
                current.phase == Phase.PROCESSING)
    }

    @Synchronized
    fun cancelActiveTurn(): Turn? {
        val current = activeTurn ?: return null
        activeTurn = null
        return if (current.phase == Phase.STARTING ||
            current.phase == Phase.RECORDING ||
            current.phase == Phase.PROCESSING
        ) {
            current.copy(phase = Phase.CANCELLED)
        } else {
            null
        }
    }

    @Synchronized
    fun markFailed(turnId: Long): Boolean {
        val current = activeTurn ?: return false
        if (current.turnId != turnId) return false
        activeTurn = null
        return current.phase == Phase.STARTING ||
            current.phase == Phase.RECORDING ||
            current.phase == Phase.PROCESSING
    }

    @Synchronized
    fun invalidateAll() {
        activeTurn = null
    }

    @Synchronized
    fun evaluateCommit(
        turnId: Long,
        current: CommitCheckContext,
        finalText: String
    ): CommitDecision {
        val turn = activeTurn
            ?: return CommitDecision.Abort(AbortReason.NO_ACTIVE_TURN)
        if (turn.turnId != turnId) {
            return CommitDecision.Abort(AbortReason.STALE_TURN)
        }
        when (turn.phase) {
            Phase.STARTING, Phase.RECORDING -> {
                return CommitDecision.Abort(AbortReason.NOT_PROCESSING)
            }
            Phase.CANCELLED -> {
                activeTurn = null
                return CommitDecision.Abort(AbortReason.CANCELLED)
            }
            Phase.COMMITTED -> {
                activeTurn = null
                return CommitDecision.Abort(AbortReason.ALREADY_COMMITTED)
            }
            Phase.FAILED -> {
                activeTurn = null
                return CommitDecision.Abort(AbortReason.NO_ACTIVE_TURN)
            }
            Phase.PROCESSING -> Unit
        }
        if (finalText.isBlank()) {
            activeTurn = null
            return CommitDecision.Abort(AbortReason.EMPTY_RESULT)
        }
        if (!current.hasInputConnection) {
            activeTurn = null
            return CommitDecision.Abort(AbortReason.NO_INPUT_CONNECTION)
        }
        if (current.sessionToken != turn.snapshot.sessionToken) {
            activeTurn = null
            return CommitDecision.Abort(AbortReason.SESSION_MISMATCH)
        }
        if (current.editorFieldId != turn.snapshot.editorFieldId) {
            activeTurn = null
            return CommitDecision.Abort(AbortReason.EDITOR_FIELD_MISMATCH)
        }
        if (turn.protectComposing) {
            val expected = turn.snapshot.composing
            val actual = current.composing
            val composingMatches = actual.hasProtectedComposing &&
                actual.inputRevision == expected.inputRevision &&
                actual.rawCode == expected.rawCode &&
                actual.lockedSyllables == expected.lockedSyllables &&
                actual.activeSyllable == expected.activeSyllable
            if (!composingMatches) {
                activeTurn = null
                return CommitDecision.Abort(AbortReason.COMPOSING_STATE_CHANGED)
            }
        }
        val committedTurn = turn.copy(phase = Phase.COMMITTED)
        activeTurn = null
        return CommitDecision.Commit(
            turn = committedTurn,
            flushComposingFirst = turn.protectComposing
        )
    }
}
