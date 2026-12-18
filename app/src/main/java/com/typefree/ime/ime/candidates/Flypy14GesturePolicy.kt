package com.typefree.ime.ime.candidates

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.typefree.ime.ime.ImeUiAction
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlin.math.abs
import kotlin.math.hypot

internal enum class Flypy14DragAxis {
    UNDECIDED,
    HORIZONTAL,
    VERTICAL,
    DIAGONAL
}

internal data class Flypy14CandidateSnapshotKey(
    val sessionToken: Int,
    val inputRevision: Long,
    val baseCode: String,
    val lockedSyllables: List<String>,
    val activeSyllable: String,
    val candidates: List<FlypyCandidate>
)

internal data class Flypy14ReadingSnapshotKey(
    val sessionToken: Int,
    val inputRevision: Long,
    val baseCode: String,
    val lockedSyllables: List<String>,
    val activeSyllable: String,
    val options: List<String>
)

internal object Flypy14GesturePolicy {
    const val SWIPE_THRESHOLD_DP: Float = 36f
    const val HORIZONTAL_DOMINANCE_RATIO: Float = 1.4f
    const val PAGE_TRANSITION_DURATION_MS: Int = 100
    const val PAGE_TRANSITION_SHIFT_DP: Float = 10f
    const val UNDO_CLEAR_VISIBLE_MS: Long = 3_000L

    fun classifyDragAxis(dx: Float, dy: Float, touchSlop: Float): Flypy14DragAxis {
        if (hypot(dx.toDouble(), dy.toDouble()) < touchSlop) return Flypy14DragAxis.UNDECIDED
        val absX = abs(dx)
        val absY = abs(dy)
        return when {
            absX > absY * HORIZONTAL_DOMINANCE_RATIO -> Flypy14DragAxis.HORIZONTAL
            absY > absX * HORIZONTAL_DOMINANCE_RATIO -> Flypy14DragAxis.VERTICAL
            else -> Flypy14DragAxis.DIAGONAL
        }
    }

    fun resolveSwipeTarget(
        options: List<String>,
        active: String,
        dx: Float,
        dy: Float,
        thresholdPx: Float
    ): String? {
        if (options.isEmpty() || abs(dx) < thresholdPx) return null
        if (abs(dx) <= abs(dy) * HORIZONTAL_DOMINANCE_RATIO) return null
        return CandidatePanelPolicy.adjacent(options, active, dx, dy, thresholdPx)
    }

    fun readingPageIndex(options: List<String>, active: String): Int {
        if (active.isEmpty()) return 0
        val idx = options.indexOf(active)
        return if (idx >= 0) idx + 1 else 0
    }

    fun pageTransitionDirection(
        options: List<String>,
        previousActive: String,
        currentActive: String
    ): Int {
        if (previousActive == currentActive) return 0
        val prevIdx = readingPageIndex(options, previousActive)
        val currIdx = readingPageIndex(options, currentActive)
        return when {
            currIdx > prevIdx -> 1
            currIdx < prevIdx -> -1
            else -> 0
        }
    }

    fun candidateSnapshotKey(state: ImeUiState): Flypy14CandidateSnapshotKey {
        return Flypy14CandidateSnapshotKey(
            sessionToken = state.inputSessionToken,
            inputRevision = state.flypy14InputRevision,
            baseCode = CandidatePanelPolicy.baseCodeKey(state),
            lockedSyllables = state.lockedSyllables,
            activeSyllable = state.activeSyllable,
            candidates = state.flypyCandidates
        )
    }

    fun isGestureStale(
        downKey: Flypy14CandidateSnapshotKey?,
        currentKey: Flypy14CandidateSnapshotKey
    ): Boolean {
        return downKey != null && downKey != currentKey
    }

    internal fun shouldCancelCandidateRelease(
        elapsedMillis: Long,
        timeoutMillis: Long,
        hadMultiplePointers: Boolean
    ): Boolean {
        if (hadMultiplePointers) return true
        if (timeoutMillis <= 0L) return false
        return elapsedMillis >= timeoutMillis
    }

    fun readingSnapshotKey(state: ImeUiState): Flypy14ReadingSnapshotKey {
        return Flypy14ReadingSnapshotKey(
            sessionToken = state.inputSessionToken,
            inputRevision = state.flypy14InputRevision,
            baseCode = CandidatePanelPolicy.baseCodeKey(state),
            lockedSyllables = state.lockedSyllables,
            activeSyllable = state.activeSyllable,
            options = state.t9Syllables
        )
    }

    fun isReadingGestureStale(
        downKey: Flypy14ReadingSnapshotKey?,
        currentKey: Flypy14ReadingSnapshotKey
    ): Boolean {
        return downKey != null && downKey != currentKey
    }

    fun shouldReduceMotion(context: Context): Boolean {
        return try {
            if (!ValueAnimator.areAnimatorsEnabled()) return true
            val scale = Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
            scale <= 0f
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Tracks active touch-down candidate state so gestures whose underlying candidate list or
 * composing code shifted before release are cancelled instead of mis-picking a candidate.
 */
internal class Flypy14CandidateTouchGuard {
    private var downState: ImeUiState? = null
    private var downKey: Flypy14CandidateSnapshotKey? = null
    private var activeGesture: Boolean = false
    private var markedStale: Boolean = false

    fun beginGesture(
        state: ImeUiState,
        key: Flypy14CandidateSnapshotKey = Flypy14GesturePolicy.candidateSnapshotKey(state)
    ) {
        downState = state
        downKey = key
        activeGesture = true
        markedStale = false
    }

    fun markStale() {
        markedStale = true
    }

    fun endGesture() {
        activeGesture = false
        markedStale = false
        downKey = null
        downState = null
    }

    fun isStaleFor(currentKey: Flypy14CandidateSnapshotKey): Boolean {
        if (!activeGesture) return false
        return markedStale || Flypy14GesturePolicy.isGestureStale(downKey, currentKey)
    }

    fun pickCandidate(
        index: Int,
        state: ImeUiState,
        onAction: (ImeUiAction) -> Unit
    ) {
        if (activeGesture) {
            val capturedState = downState
            val capturedKey = downKey
            val currentKey = if (capturedState === state && capturedKey != null) {
                capturedKey
            } else {
                Flypy14GesturePolicy.candidateSnapshotKey(state)
            }
            val stale = markedStale ||
                capturedState == null ||
                capturedKey == null ||
                Flypy14GesturePolicy.isGestureStale(capturedKey, currentKey)
            endGesture()
            if (stale) return
            capturedState.flypyCandidates.getOrNull(index)?.let { candidate ->
                onAction(
                    ImeUiAction.PickFlypy14Candidate(
                        index = index,
                        text = candidate.text,
                        snapshot = capturedState
                    )
                )
            }
            return
        }

        // Accessibility / semantics click without a preceding pointer-down gesture.
        state.flypyCandidates.getOrNull(index)?.let { candidate ->
            onAction(
                ImeUiAction.PickFlypy14Candidate(
                    index = index,
                    text = candidate.text,
                    snapshot = state
                )
            )
        }
    }
}

/**
 * Emits `FreezeCandidates` immediately on finger-down and cancels stale, long-pressed, or
 * multi-touch candidate taps before finger-up without intercepting move/scroll/swipe gestures.
 */
@Composable
internal fun Modifier.flypy14CandidateTouchGuard(
    uiState: ImeUiState,
    enabled: Boolean,
    guard: Flypy14CandidateTouchGuard,
    onFreeze: () -> Unit
): Modifier {
    if (!enabled) return this
    val latestState by rememberUpdatedState(uiState)
    val latestOnFreeze by rememberUpdatedState(onFreeze)
    return pointerInput(guard, enabled) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val startState = latestState
            val startKey = Flypy14GesturePolicy.candidateSnapshotKey(startState)
            guard.beginGesture(startState, startKey)
            latestOnFreeze()
            var stale = false
            var hadMultiplePointers = currentEvent.changes.size > 1
            var dragConsumed = false
            if (hadMultiplePointers) {
                stale = true
                guard.markStale()
            }
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size > 1 || event.changes.any { it.id != down.id }) {
                        hadMultiplePointers = true
                        if (!stale) {
                            stale = true
                            guard.markStale()
                        }
                    }
                    val currentState = latestState
                    if (!stale && currentState !== startState) {
                        val currentKey = Flypy14GesturePolicy.candidateSnapshotKey(currentState)
                        if (Flypy14GesturePolicy.isGestureStale(startKey, currentKey)) {
                            stale = true
                            guard.markStale()
                        }
                    }
                    val downChange = event.changes.firstOrNull { it.id == down.id }
                    val allReleased = event.changes.none { it.pressed }
                    val anyReleased = event.changes.any { !it.pressed }
                    if (!stale && (allReleased || (downChange != null && !downChange.pressed))) {
                        val releaseUptimeMillis = downChange?.uptimeMillis
                            ?: event.changes.maxOfOrNull { it.uptimeMillis }
                            ?: down.uptimeMillis
                        val elapsedMillis = releaseUptimeMillis - down.uptimeMillis
                        if (
                            Flypy14GesturePolicy.shouldCancelCandidateRelease(
                                elapsedMillis = elapsedMillis,
                                timeoutMillis = viewConfiguration.longPressTimeoutMillis,
                                hadMultiplePointers = hadMultiplePointers
                            )
                        ) {
                            stale = true
                            guard.markStale()
                        }
                    }
                    if (stale && anyReleased && !dragConsumed) {
                        event.changes.forEach { change ->
                            if (!change.pressed) change.consume()
                        }
                    }
                    val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                    if (allReleased) {
                        break
                    }
                    if (!dragConsumed && finalEvent.changes.any { it.pressed && it.isConsumed }) {
                        dragConsumed = true
                    }
                }
            } finally {
                guard.endGesture()
            }
        }
    }
}

/**
 * Horizontal 36dp / 1.4-ratio reading-page swipe with:
 * - Strictly 1 page switch per gesture;
 * - Vertical drag pass-through for candidate grid scrolling;
 * - Cancellation of long-press drags, diagonal drags, multi-touch, and stale gestures without mis-selection.
 */
@Composable
internal fun Modifier.flypy14ReadingSwipe(
    state: ImeUiState,
    enabled: Boolean,
    allowVerticalPassThrough: Boolean,
    onSwitch: (String) -> Unit
): Modifier {
    if (!enabled || state.t9Syllables.isEmpty()) return this
    val latestState by rememberUpdatedState(state)
    val latestOnSwitch by rememberUpdatedState(onSwitch)
    return pointerInput(enabled, allowVerticalPassThrough) {
        val thresholdPx = Flypy14GesturePolicy.SWIPE_THRESHOLD_DP.dp.toPx()
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val startState = latestState
            val startKey = Flypy14GesturePolicy.readingSnapshotKey(startState)
            val frozenOptions = startState.t9Syllables
            val frozenActive = startState.activeSyllable
            var axis = Flypy14DragAxis.UNDECIDED
            var heldBeforeDrag = false
            var cancelled = false
            var switched = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val changes = event.changes
                if (changes.size > 1) {
                    cancelled = true
                }
                val change = changes.firstOrNull { it.id == first.id } ?: break
                val currentState = latestState
                if (!cancelled && currentState !== startState) {
                    val currentKey = Flypy14GesturePolicy.readingSnapshotKey(currentState)
                    if (Flypy14GesturePolicy.isReadingGestureStale(startKey, currentKey)) {
                        cancelled = true
                    }
                }
                if (change.isConsumed && axis == Flypy14DragAxis.UNDECIDED) break
                val delta = change.position - first.position
                val elapsedMs = change.uptimeMillis - first.uptimeMillis

                if (axis == Flypy14DragAxis.UNDECIDED) {
                    if (elapsedMs >= viewConfiguration.longPressTimeoutMillis && change.pressed) {
                        heldBeforeDrag = true
                    }
                    val classified = Flypy14GesturePolicy.classifyDragAxis(
                        dx = delta.x,
                        dy = delta.y,
                        touchSlop = viewConfiguration.touchSlop
                    )
                    if (classified == Flypy14DragAxis.UNDECIDED) {
                        if (!change.pressed) {
                            if (cancelled) change.consume()
                            break
                        }
                        continue
                    }
                    axis = classified
                    if (axis == Flypy14DragAxis.VERTICAL && allowVerticalPassThrough && !cancelled) {
                        // A busy first layout can deliver a drag as down + up; never let that become a tap.
                        if (!change.pressed) change.consume()
                        break
                    }
                }

                // Consume horizontal, diagonal, cancelled, or non-vertical-passthrough drags so
                // underlying candidate chips / reading tabs cannot fire tap or long-press.
                change.consume()

                if (!change.pressed) {
                    if (axis == Flypy14DragAxis.HORIZONTAL && !heldBeforeDrag && !cancelled && !switched) {
                        switched = true
                        Flypy14GesturePolicy.resolveSwipeTarget(
                            options = frozenOptions,
                            active = frozenActive,
                            dx = delta.x,
                            dy = delta.y,
                            thresholdPx = thresholdPx
                        )?.let(latestOnSwitch)
                    }
                    break
                }
            }
        }
    }
}
