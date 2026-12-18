package com.typefree.ime.ime

import kotlin.math.abs

/**
 * Pure Kotlin single gesture state machine for the 14-key Xiaohe spacebar.
 *
 * Centralizes long-press timing, cursor-sliding handoff, accidental-touch protection
 * (vertical jitter, multi-touch, system cancel, focus loss), and swipe-up voice cancellation.
 *
 * Default long-press threshold is [DEFAULT_LONG_PRESS_MS] (240ms); [COMPARE_LONG_PRESS_MS] (360ms)
 * is retained as a testable reference threshold.
 */
internal class Flypy14SpaceGesture(
    longPressMs: Long = DEFAULT_LONG_PRESS_MS,
    slideStartPx: Float = DEFAULT_SLIDE_START_PX,
    cursorStepPx: Float = DEFAULT_CURSOR_STEP_PX,
    verticalAbortPx: Float = DEFAULT_VERTICAL_ABORT_PX,
    voiceCancelUpPx: Float = DEFAULT_VOICE_CANCEL_UP_PX
) {
    val longPressMs: Long = longPressMs.coerceAtLeast(0L)
    private val slideStartPx: Float = slideStartPx.coerceAtLeast(1f)
    private val cursorStepPx: Float = cursorStepPx.coerceAtLeast(1f)
    private val verticalAbortPx: Float = verticalAbortPx.coerceAtLeast(1f)
    private val voiceCancelUpPx: Float = voiceCancelUpPx.coerceAtLeast(1f)

    enum class Phase {
        IDLE,
        PRESSING,
        CURSOR_SLIDING,
        VOICE_HOLDING,
        VOICE_CANCEL_ARMED,
        ABORTED
    }

    sealed interface Effect {
        data object None : Effect
        data object TapSpace : Effect
        data class MoveCursor(val steps: Int) : Effect
        data object StartVoice : Effect
        data object StopVoice : Effect
        data object CancelVoice : Effect
    }

    var phase: Phase = Phase.IDLE
        private set

    var activePointerId: Long? = null
        private set

    private var downTimeMs: Long = 0L
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var voiceAnchorY: Float = 0f
    private var accumulatedDx: Float = 0f

    val isPressed: Boolean
        get() = phase != Phase.IDLE && phase != Phase.ABORTED

    val isCursorSliding: Boolean
        get() = phase == Phase.CURSOR_SLIDING

    val isVoiceHolding: Boolean
        get() = phase == Phase.VOICE_HOLDING || phase == Phase.VOICE_CANCEL_ARMED

    val isVoiceCancelArmed: Boolean
        get() = phase == Phase.VOICE_CANCEL_ARMED

    val isLongPressPending: Boolean
        get() = phase == Phase.PRESSING

    fun onDown(
        pointerId: Long = 0L,
        x: Float,
        y: Float,
        nowMs: Long = 0L
    ): Effect {
        if (phase != Phase.IDLE && phase != Phase.ABORTED) {
            return onMultiTouch()
        }
        phase = Phase.PRESSING
        activePointerId = pointerId
        downTimeMs = nowMs
        startX = x
        startY = y
        lastX = x
        lastY = y
        voiceAnchorY = y
        accumulatedDx = 0f
        return Effect.None
    }

    fun onTimeElapsed(nowMs: Long): Effect {
        if (phase != Phase.PRESSING) return Effect.None
        if (nowMs - downTimeMs < longPressMs) return Effect.None
        phase = Phase.VOICE_HOLDING
        voiceAnchorY = lastY
        return Effect.StartVoice
    }

    fun onLongPressTimeout(): Effect = onTimeElapsed(downTimeMs + longPressMs)

    fun onMove(
        pointerId: Long = 0L,
        x: Float,
        y: Float,
        activePointerCount: Int = 1,
        nowMs: Long? = null
    ): Effect {
        if (activePointerCount > 1) {
            return onMultiTouch()
        }
        if (activePointerId != null && pointerId != activePointerId) {
            return onMultiTouch()
        }
        return when (phase) {
            Phase.IDLE,
            Phase.ABORTED -> Effect.None

            Phase.PRESSING -> {
                val totalDx = x - startX
                val totalDy = y - startY
                val absDx = abs(totalDx)
                val absDy = abs(totalDy)
                if (absDy >= verticalAbortPx && absDy > absDx) {
                    lastX = x
                    lastY = y
                    phase = Phase.ABORTED
                    Effect.None
                } else if (absDx >= slideStartPx && absDx >= absDy) {
                    phase = Phase.CURSOR_SLIDING
                    lastX = x
                    lastY = y
                    consumeCursorDelta(totalDx)
                } else {
                    lastX = x
                    lastY = y
                    if (nowMs != null && nowMs - downTimeMs >= longPressMs) {
                        phase = Phase.VOICE_HOLDING
                        voiceAnchorY = y
                        Effect.StartVoice
                    } else {
                        Effect.None
                    }
                }
            }

            Phase.CURSOR_SLIDING -> {
                val deltaX = x - lastX
                lastX = x
                lastY = y
                consumeCursorDelta(deltaX)
            }

            Phase.VOICE_HOLDING -> {
                lastX = x
                lastY = y
                if (y - voiceAnchorY <= -voiceCancelUpPx) {
                    phase = Phase.VOICE_CANCEL_ARMED
                }
                Effect.None
            }

            Phase.VOICE_CANCEL_ARMED -> {
                lastX = x
                lastY = y
                if (y - voiceAnchorY > -voiceCancelUpPx * VOICE_CANCEL_DISARM_RATIO) {
                    phase = Phase.VOICE_HOLDING
                }
                Effect.None
            }
        }
    }

    fun onUp(
        pointerId: Long = 0L,
        x: Float? = null,
        y: Float? = null,
        nowMs: Long? = null
    ): Effect {
        if (activePointerId != null && pointerId != activePointerId) {
            return Effect.None
        }
        var pendingMoveEffect: Effect = Effect.None
        if (x != null && y != null) {
            when (phase) {
                Phase.PRESSING -> {
                    val totalDx = x - startX
                    val totalDy = y - startY
                    val absDx = abs(totalDx)
                    val absDy = abs(totalDy)
                    if (absDy >= verticalAbortPx && absDy > absDx) {
                        phase = Phase.ABORTED
                    } else if (absDx >= slideStartPx && absDx >= absDy) {
                        phase = Phase.CURSOR_SLIDING
                        lastX = x
                        lastY = y
                        pendingMoveEffect = consumeCursorDelta(totalDx)
                    }
                }

                Phase.CURSOR_SLIDING -> {
                    val deltaX = x - lastX
                    lastX = x
                    lastY = y
                    pendingMoveEffect = consumeCursorDelta(deltaX)
                }

                Phase.VOICE_HOLDING -> {
                    lastX = x
                    lastY = y
                    if (y - voiceAnchorY <= -voiceCancelUpPx) {
                        phase = Phase.VOICE_CANCEL_ARMED
                    }
                }

                Phase.VOICE_CANCEL_ARMED -> {
                    lastX = x
                    lastY = y
                    if (y - voiceAnchorY > -voiceCancelUpPx * VOICE_CANCEL_DISARM_RATIO) {
                        phase = Phase.VOICE_HOLDING
                    }
                }

                Phase.ABORTED,
                Phase.IDLE -> Unit
            }
        }

        val effect = when (phase) {
            Phase.PRESSING -> {
                if (nowMs != null && nowMs - downTimeMs >= longPressMs) {
                    Effect.None
                } else {
                    Effect.TapSpace
                }
            }
            Phase.VOICE_HOLDING -> Effect.StopVoice
            Phase.VOICE_CANCEL_ARMED -> Effect.CancelVoice
            Phase.CURSOR_SLIDING -> pendingMoveEffect
            Phase.ABORTED,
            Phase.IDLE -> Effect.None
        }
        resetToIdle()
        return effect
    }

    fun onMultiTouch(): Effect {
        val effect = when (phase) {
            Phase.VOICE_HOLDING,
            Phase.VOICE_CANCEL_ARMED -> Effect.CancelVoice
            Phase.PRESSING,
            Phase.CURSOR_SLIDING,
            Phase.ABORTED,
            Phase.IDLE -> Effect.None
        }
        if (phase != Phase.IDLE) {
            phase = Phase.ABORTED
            accumulatedDx = 0f
        }
        return effect
    }

    fun onSystemCancel(): Effect {
        val effect = when (phase) {
            Phase.VOICE_HOLDING,
            Phase.VOICE_CANCEL_ARMED -> Effect.CancelVoice
            Phase.PRESSING,
            Phase.CURSOR_SLIDING,
            Phase.ABORTED,
            Phase.IDLE -> Effect.None
        }
        resetToIdle()
        return effect
    }

    fun onFocusLost(): Effect {
        val effect = when (phase) {
            Phase.VOICE_HOLDING,
            Phase.VOICE_CANCEL_ARMED -> Effect.CancelVoice
            Phase.PRESSING,
            Phase.CURSOR_SLIDING,
            Phase.ABORTED,
            Phase.IDLE -> Effect.None
        }
        if (phase != Phase.IDLE) {
            phase = Phase.ABORTED
            accumulatedDx = 0f
        }
        return effect
    }

    private fun consumeCursorDelta(deltaX: Float): Effect {
        accumulatedDx += deltaX
        val steps = (accumulatedDx / cursorStepPx).toInt()
        if (steps == 0) return Effect.None
        accumulatedDx -= steps * cursorStepPx
        return Effect.MoveCursor(steps)
    }

    private fun resetToIdle() {
        phase = Phase.IDLE
        activePointerId = null
        accumulatedDx = 0f
    }

    companion object {
        const val DEFAULT_LONG_PRESS_MS: Long = 240L
        const val COMPARE_LONG_PRESS_MS: Long = 360L
        const val DEFAULT_SLIDE_START_PX: Float = 36f
        const val DEFAULT_CURSOR_STEP_PX: Float = 30f
        const val DEFAULT_VERTICAL_ABORT_PX: Float = 54f
        const val DEFAULT_VOICE_CANCEL_UP_PX: Float = 120f
        private const val VOICE_CANCEL_DISARM_RATIO: Float = 0.65f
    }
}

