package com.typefree.ime.ime

import android.Manifest
import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import com.typefree.ime.ime.engine.Flypy14KeySpec
import com.typefree.ime.ime.engine.Flypy14Timing
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight zero-allocation relay for normalized `[0, 1] x [0, 1]` keycap tap coordinates
 * emitted by [BuiltInFlypy14Keyboard] into Engine v2's `TouchSpatialCalibrator` without requiring
 * UI call-site churn in `KeyboardScreen.kt`.
 */
object Flypy14TapTelemetryRelay {
    @Volatile
    var listener: ((keyId: Char, normX: Float, normY: Float) -> Unit)? = null
}

private enum class Flypy14Layer {
    MAIN,
    NUMBER,
    SYMBOL
}

internal const val FLYPY14_KEY_CANCEL_SLOP_DP = 28f
internal const val FLYPY14_SWIPE_CANCEL_SLOP_DP = 72f

internal enum class Flypy14Gesture {
    NONE,
    TAP,
    LEFT,
    RIGHT,
    UP,
    CANCELLED
}

/**
 * Pure gesture classifier for [Flypy14LetterKey] (ADR-008):
 * - Preserves tap, dual-key left/right swipe, and top-symbol up swipe.
 * - Cancels a press instead of committing a stray tap when the pointer drifts outside
 *   the key bounds + [cancelSlopPx] in a non-swipe direction (or beyond [swipeCancelSlopPx]
 *   on any axis).
 */
internal fun resolveFlypy14LetterKeyGesture(
    positionX: Float,
    positionY: Float,
    startX: Float,
    startY: Float,
    keyWidthPx: Float,
    keyHeightPx: Float,
    swipeThresholdPx: Float,
    cancelSlopPx: Float,
    isDual: Boolean,
    hasTopSymbol: Boolean,
    swipeCancelSlopPx: Float = cancelSlopPx * 2.5f
): Flypy14Gesture {
    val dx = positionX - startX
    val dy = positionY - startY
    val hasBounds = keyWidthPx > 0f && keyHeightPx > 0f

    val outsideTapBounds = if (hasBounds) {
        positionX < -cancelSlopPx ||
            positionX > keyWidthPx + cancelSlopPx ||
            positionY < -cancelSlopPx ||
            positionY > keyHeightPx + cancelSlopPx
    } else {
        abs(dx) > cancelSlopPx || abs(dy) > cancelSlopPx
    }

    val farOutsideSwipeBounds = if (hasBounds) {
        positionX < -swipeCancelSlopPx ||
            positionX > keyWidthPx + swipeCancelSlopPx ||
            positionY < -swipeCancelSlopPx ||
            positionY > keyHeightPx + swipeCancelSlopPx
    } else {
        abs(dx) > swipeCancelSlopPx || abs(dy) > swipeCancelSlopPx
    }

    if (farOutsideSwipeBounds) {
        return Flypy14Gesture.CANCELLED
    }

    val candidateSwipe = when {
        hasTopSymbol &&
            dy <= -swipeThresholdPx &&
            abs(dy) > abs(dx) * 1.1f -> Flypy14Gesture.UP
        isDual &&
            dx <= -swipeThresholdPx &&
            abs(dx) >= abs(dy) * 0.85f -> Flypy14Gesture.LEFT
        isDual &&
            dx >= swipeThresholdPx &&
            abs(dx) >= abs(dy) * 0.85f -> Flypy14Gesture.RIGHT
        else -> null
    }

    if (candidateSwipe != null) {
        val offPerpAxis = if (hasBounds) {
            when (candidateSwipe) {
                Flypy14Gesture.UP ->
                    positionX < -cancelSlopPx || positionX > keyWidthPx + cancelSlopPx
                Flypy14Gesture.LEFT, Flypy14Gesture.RIGHT ->
                    positionY < -cancelSlopPx || positionY > keyHeightPx + cancelSlopPx
                else -> false
            }
        } else {
            false
        }
        return if (offPerpAxis) Flypy14Gesture.CANCELLED else candidateSwipe
    }

    return if (outsideTapBounds) Flypy14Gesture.CANCELLED else Flypy14Gesture.TAP
}

private data class Flypy14PopupPreview(
    val token: Long,
    val primaryLabel: String,
    val hintLabel: String?,
    val isHighlighted: Boolean,
    val centerXInRootPx: Float,
    val keyTopInRootPx: Float
)

private val FLYPY14_NUM_ROW_1 = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
private val FLYPY14_NUM_ROW_2 = listOf("@", "#", "$", "%", "*", "-", "+", "(", ")", "/")
private val FLYPY14_NUM_ROW_3 = listOf(";", "=", "？", "！", ":", "\"", "'")

private val FLYPY14_CN_SYM_ROW_1 = listOf("，", "。", "？", "！", "、", "：", "；", "“", "”", "…")
private val FLYPY14_CN_SYM_ROW_2 = listOf("（", "）", "【", "】", "《", "》", "「", "」", "—", "～")
private val FLYPY14_CN_SYM_ROW_3 = listOf("¥", "·", "‘", "’", "•", "°", "`")

private val FLYPY14_EN_SYM_ROW_1 = listOf("[", "]", "{", "}", "<", ">", "^", "&", "=", "~")
private val FLYPY14_EN_SYM_ROW_2 = listOf("_", "\\", "|", "~", "!", "@", "#", "$", "%", "*")
private val FLYPY14_EN_SYM_ROW_3 = listOf("€", "£", "+", "-", "/", ":", "?")

private val FLYPY14_CELL_HPAD = 2.1.dp
private val FLYPY14_CELL_VPAD = 2.4.dp
private val FLYPY14_KEY_CORNER = 6.5.dp
private val FLYPY14_BOTTOM_RIM = 1.2.dp

private val FLYPY14_TEXT_STYLE = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None
    )
)

private data class Flypy14LetterKeyMetrics(
    val topSymbolSize: TextUnit,
    val topSymbolLineHeight: TextUnit,
    val letterSize: TextUnit,
    val letterLineHeight: TextUnit,
    val hintSize: TextUnit,
    val hintLineHeight: TextUnit,
    val contentTopPadding: Dp,
    val contentBottomPadding: Dp
)

private fun resolveFlypy14LetterKeyMetrics(
    faceHeightDp: Float,
    fontScale: Float,
    isDual: Boolean,
    hasTopSymbol: Boolean,
    compactLandscape: Boolean,
    flatVisual: Boolean
): Flypy14LetterKeyMetrics {
    val safeFontScale = fontScale.coerceAtLeast(0.85f)
    if (compactLandscape) {
        val rawTopSp = if (flatVisual) 8f else 8.5f
        val maxTopDp = (faceHeightDp * 0.28f).coerceAtLeast(6.5f)
        val topSp = minOf(rawTopSp, maxTopDp / safeFontScale)
        val contentVertPad = 1.dp
        val availableDp = (faceHeightDp - contentVertPad.value * 2f).coerceAtLeast(16f)

        val rawLetterSp = if (flatVisual) 16f else 15.5f
        val letterLineFactor = 1.15f
        val letterSp = minOf(rawLetterSp, availableDp / (safeFontScale * letterLineFactor))

        val rawHintSp = if (flatVisual) 8f else 8.5f
        val hintLineFactor = 1.48f
        val hintSp = minOf(rawHintSp, availableDp / (safeFontScale * hintLineFactor))

        return Flypy14LetterKeyMetrics(
            topSymbolSize = topSp.sp,
            topSymbolLineHeight = (topSp * 1.15f).sp,
            letterSize = letterSp.sp,
            letterLineHeight = (letterSp * letterLineFactor).sp,
            hintSize = hintSp.sp,
            hintLineHeight = (hintSp * hintLineFactor).sp,
            contentTopPadding = contentVertPad,
            contentBottomPadding = contentVertPad
        )
    }

    val rawTopSp = if (flatVisual) 8.5f else 9f
    val maxTopDp = (faceHeightDp * 0.21f).coerceAtLeast(7f)
    val topSp = minOf(rawTopSp, maxTopDp / safeFontScale)
    val topRenderedDp = topSp * safeFontScale

    val topPadDp = when {
        !hasTopSymbol -> 1.5f
        isDual -> (topRenderedDp * 0.70f).coerceIn(4.5f, 7.2f)
        else -> (topRenderedDp * 0.92f + 1.0f).coerceIn(6.5f, 9.2f)
    }
    val bottomPadDp = 1.5f
    val availableDp = (faceHeightDp - topPadDp - bottomPadDp).coerceAtLeast(18f)

    val rawLetterSp = if (flatVisual) 18.5f else 17.5f
    val rawHintSp = if (flatVisual) 7f else 7.5f
    val letterLineFactor = 1.10f
    val hintLineFactor = 1.48f

    val naturalLetterLineDp = rawLetterSp * safeFontScale * letterLineFactor
    val naturalHintLineDp = rawHintSp * safeFontScale * hintLineFactor
    val naturalTotalDp = naturalLetterLineDp + naturalHintLineDp

    val (finalLetterSp, finalHintSp) = if (naturalTotalDp <= availableDp) {
        rawLetterSp to rawHintSp
    } else {
        val minHintDp = minOf(rawHintSp * safeFontScale, 6.4f)
        val fitScale = (availableDp / naturalTotalDp).coerceIn(0.60f, 1.0f)
        val scaledHintDp = (rawHintSp * safeFontScale * fitScale).coerceAtLeast(minHintDp)
        val finalHintLineDp = scaledHintDp * hintLineFactor
        val remainingForLetterDp = (availableDp - finalHintLineDp).coerceAtLeast(availableDp * 0.55f)
        val finalLetterDp = minOf(
            rawLetterSp * safeFontScale,
            remainingForLetterDp / letterLineFactor
        )
        val clampedHintDp = minOf(
            scaledHintDp,
            ((availableDp - finalLetterDp * letterLineFactor) / hintLineFactor).coerceAtLeast(4.5f)
        )
        (finalLetterDp / safeFontScale) to (clampedHintDp / safeFontScale)
    }

    return Flypy14LetterKeyMetrics(
        topSymbolSize = topSp.sp,
        topSymbolLineHeight = (topSp * 1.15f).sp,
        letterSize = finalLetterSp.sp,
        letterLineHeight = (finalLetterSp * letterLineFactor).sp,
        hintSize = finalHintSp.sp,
        hintLineHeight = (finalHintSp * hintLineFactor).sp,
        contentTopPadding = topPadDp.dp,
        contentBottomPadding = bottomPadDp.dp
    )
}

/**
 * Pixel-proportioned iFlytek-style 14-key Xiaohe Shuangpin keyboard (`double_pinyin_flypy_14`):
 * - Row 1 (`1.00f`): `QW(1)` `ER(2)` `TY(3)` `UI(4)` `OP(5)` (5 × 2.00f white)
 * - Row 2 (`1.00f`): `AS(6)` `DF(7)` `GH(8)` `JK(9)` `L(0)`  (5 × 2.00f white)
 * - Row 3 (`1.03f`): `'` (0.99f grey) · `ZX(~)` (2.03f) · `CV(!)` (2.03f) · `BN(@)` (2.03f) · `M(?)` (1.66f) · `⌫` (1.26f grey)
 * - Row 4 (`1.04f`): `123` (1.37f) · `符` (1.38f) · `，` (1.09f) · Space+Mic (2.31f) · `。` (1.09f) · `中/英` (1.39f) · `清除/回车` (1.37f)
 * - Displays compact Xiaohe final/initial hints underneath each letter; supports tap (ambiguous),
 *   swipe-left/right (exact single letter), and swipe-up (top symbol `1-0`, `~`, `!`, `@`, `?`).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BuiltInFlypy14Keyboard(
    enterActionInfo: EnterActionInfo,
    isFlypyChineseMode: Boolean,
    flypyComposingCode: String,
    flypyCandidateCount: Int,
    commaPeriodQuickSelect: Boolean,
    onCommitChar: (String) -> Unit,
    onCommitSecondarySymbol: (String) -> Unit = onCommitChar,
    onMoveCursorByStep: (Int) -> Unit = {},
    onCommaOrPeriodKey: (Boolean) -> Unit,
    onInsertSpace: () -> Unit,
    onToggleFlypyLanguageMode: () -> Unit,
    onClearComposing: () -> Unit = {},
    onFlushComposingBeforeLayerSwitch: () -> Unit,
    onBackspace: () -> Unit,
    onSwipeUpBackspaceUndo: () -> Unit,
    backspaceSwipeUpClearEnabled: Boolean = false,
    onSwipeUpBackspaceClear: () -> Unit = {},
    onEnterOrNewline: () -> Unit,
    onSwitchToVoice: () -> Unit = {},
    isVoiceRecording: Boolean = false,
    onStartVoiceDictation: () -> Unit = {},
    onStopVoiceDictation: () -> Unit = {},
    onSwitchSystemIme: () -> Unit,
    inputSessionToken: Int = 0,
    showKeyPopupPreview: Boolean = false,
    onSwipeUpPeriodSlash: (() -> Unit)? = null,
    onCancelVoiceDictation: () -> Unit = {},
    onLetterTapNormalized: ((Char, Float, Float) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    var currentLayer by remember { mutableStateOf(Flypy14Layer.MAIN) }
    var isMoreSymbols by remember { mutableStateOf(false) }

    val rootLayout = remember { Flypy14RootLayoutRef() }
    val previewState = remember { mutableStateOf<Flypy14PopupPreview?>(null) }

    val hasActiveComposing = flypyComposingCode.isNotEmpty()
    val isInSubLayer = currentLayer != Flypy14Layer.MAIN

    LaunchedEffect(inputSessionToken) {
        currentLayer = Flypy14Layer.MAIN
        isMoreSymbols = false
        previewState.value = null
    }

    val currentShowPopup by rememberUpdatedState(showKeyPopupPreview)
    fun showPreviewForKey(
        primaryLabel: String,
        hintLabel: String?,
        isHighlighted: Boolean,
        keyPosInWindow: Offset,
        keySize: IntSize
    ): Long {
        if (!currentShowPopup && !isHighlighted) return 0L
        val token = ++rootLayout.previewSeq
        val centerXInRoot = (keyPosInWindow.x - rootLayout.posInWindow.x) + keySize.width / 2f
        val keyTopInRoot = keyPosInWindow.y - rootLayout.posInWindow.y
        previewState.value = Flypy14PopupPreview(
            token = token,
            primaryLabel = primaryLabel,
            hintLabel = hintLabel,
            isHighlighted = isHighlighted,
            centerXInRootPx = centerXInRoot,
            keyTopInRootPx = keyTopInRoot
        )
        return token
    }

    fun clearPreviewToken(token: Long) {
        if (previewState.value?.token == token) {
            previewState.value = null
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                rootLayout.posInWindow = coords.positionInWindow()
                rootLayout.sizePx = coords.size
            }
            .padding(horizontal = 3.dp)
    ) {
        val isCompactLandscape = LocalKeyboardMetrics.current.isLandscape || (maxHeight > 0.dp && maxHeight < 175.dp)
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                if (currentLayer == Flypy14Layer.MAIN) {
                    val rows = Flypy14KeyHelper.KEY_ROWS
                    // Row 1 (weight 1.00f): 5 × 2.00f = 10.00f
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.00f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        rows[0].forEach { spec ->
                            Flypy14LetterKey(
                                spec = spec,
                                onCommitToken = onCommitChar,
                                onCommitTopSymbol = onCommitSecondarySymbol,
                                onPreviewUpdate = ::showPreviewForKey,
                                onPreviewEnd = ::clearPreviewToken,
                                onTapNormalized = onLetterTapNormalized,
                                modifier = Modifier
                                    .weight(2.00f)
                                    .fillMaxHeight()
                            )
                        }
                    }

                    // Row 2 (weight 1.00f): 5 × 2.00f = 10.00f
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.00f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        rows[1].forEach { spec ->
                            Flypy14LetterKey(
                                spec = spec,
                                onCommitToken = onCommitChar,
                                onCommitTopSymbol = onCommitSecondarySymbol,
                                onPreviewUpdate = ::showPreviewForKey,
                                onPreviewEnd = ::clearPreviewToken,
                                onTapNormalized = onLetterTapNormalized,
                                modifier = Modifier
                                    .weight(2.00f)
                                    .fillMaxHeight()
                            )
                        }
                    }

                    // Row 3 (weight 1.03f): 0.99 + 2.03 + 2.03 + 2.03 + 1.66 + 1.26 = 10.00f
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.03f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        // Left delimiter key `'` (grey, 0.99f)
                        Flypy14FunctionKey(
                            label = "’",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .weight(0.99f)
                                .fillMaxHeight(),
                            onClick = {
                                if (hasActiveComposing) {
                                    onCommitChar("'")
                                } else {
                                    onCommitSecondarySymbol("'")
                                }
                            }
                        )

                        // ZX, CV, BN (2.03f each) and M (1.66f)
                        val row3Weights = floatArrayOf(2.03f, 2.03f, 2.03f, 1.66f)
                        rows[2].forEachIndexed { idx, spec ->
                            Flypy14LetterKey(
                                spec = spec,
                                onCommitToken = onCommitChar,
                                onCommitTopSymbol = onCommitSecondarySymbol,
                                onPreviewUpdate = ::showPreviewForKey,
                                onPreviewEnd = ::clearPreviewToken,
                                onTapNormalized = onLetterTapNormalized,
                                modifier = Modifier
                                    .weight(row3Weights[idx])
                                    .fillMaxHeight()
                            )
                        }

                        // Backspace (grey, 1.26f)
                        Flypy14RepeatingBackspaceKey(
                            onBackspace = onBackspace,
                            onSwipeUpAction = if (backspaceSwipeUpClearEnabled) onSwipeUpBackspaceClear else onSwipeUpBackspaceUndo,
                            modifier = Modifier
                                .weight(1.26f)
                                .fillMaxHeight()
                        )
                    }
                } else {
                    val (row1, row2, row3) = when (currentLayer) {
                        Flypy14Layer.NUMBER -> Triple(FLYPY14_NUM_ROW_1, FLYPY14_NUM_ROW_2, FLYPY14_NUM_ROW_3)
                        Flypy14Layer.SYMBOL -> if (isMoreSymbols) {
                            Triple(FLYPY14_EN_SYM_ROW_1, FLYPY14_EN_SYM_ROW_2, FLYPY14_EN_SYM_ROW_3)
                        } else {
                            Triple(FLYPY14_CN_SYM_ROW_1, FLYPY14_CN_SYM_ROW_2, FLYPY14_CN_SYM_ROW_3)
                        }
                        Flypy14Layer.MAIN -> Triple(FLYPY14_NUM_ROW_1, FLYPY14_NUM_ROW_2, FLYPY14_NUM_ROW_3)
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.00f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        row1.forEach { sym ->
                            Flypy14SimpleKey(
                                label = sym,
                                fontSize = 17.sp,
                                onPreviewStart = { label, pos, size -> showPreviewForKey(label, null, false, pos, size) },
                                onPreviewEnd = ::clearPreviewToken,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                onClick = { onCommitSecondarySymbol(sym) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.00f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        row2.forEach { sym ->
                            Flypy14SimpleKey(
                                label = sym,
                                fontSize = 16.sp,
                                onPreviewStart = { label, pos, size -> showPreviewForKey(label, null, false, pos, size) },
                                onPreviewEnd = ::clearPreviewToken,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                onClick = { onCommitSecondarySymbol(sym) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.03f),
                        horizontalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Flypy14FunctionKey(
                            label = when {
                                currentLayer == Flypy14Layer.NUMBER -> "符"
                                isMoreSymbols -> "中文"
                                else -> "英文"
                            },
                            fontSize = 13.sp,
                            modifier = Modifier
                                .weight(1.5f)
                                .fillMaxHeight(),
                            onClick = {
                                if (currentLayer == Flypy14Layer.NUMBER) {
                                    currentLayer = Flypy14Layer.SYMBOL
                                    isMoreSymbols = false
                                } else {
                                    isMoreSymbols = !isMoreSymbols
                                }
                            }
                        )

                        row3.forEach { sym ->
                            Flypy14SimpleKey(
                                label = sym,
                                fontSize = 16.5.sp,
                                onPreviewStart = { label, pos, size -> showPreviewForKey(label, null, false, pos, size) },
                                onPreviewEnd = ::clearPreviewToken,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                onClick = { onCommitSecondarySymbol(sym) }
                            )
                        }

                        Flypy14RepeatingBackspaceKey(
                            onBackspace = onBackspace,
                            onSwipeUpAction = if (backspaceSwipeUpClearEnabled) onSwipeUpBackspaceClear else onSwipeUpBackspaceUndo,
                            modifier = Modifier
                                .weight(1.5f)
                                .fillMaxHeight()
                        )
                    }
                }

                // Row 4 (weight 1.04f): 1.37 + 1.38 + 1.09 + 2.31 + 1.09 + 1.39 + 1.37 = 10.00f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1.04f),
                    horizontalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    // 1. [123] (1.37f, grey)
                    Flypy14FunctionKey(
                        label = if (currentLayer == Flypy14Layer.NUMBER) tr("返回", "Back", "返回") else "123",
                        fontSize = 13.5.sp,
                        isActiveHighlight = currentLayer == Flypy14Layer.NUMBER,
                        modifier = Modifier
                            .weight(1.37f)
                            .fillMaxHeight(),
                        onClick = {
                            if (currentLayer == Flypy14Layer.NUMBER) {
                                currentLayer = Flypy14Layer.MAIN
                            } else {
                                if (hasActiveComposing) onFlushComposingBeforeLayerSwitch()
                                currentLayer = Flypy14Layer.NUMBER
                            }
                            isMoreSymbols = false
                        }
                    )

                    // 2. [符] (1.38f, grey)
                    Flypy14FunctionKey(
                        label = if (currentLayer == Flypy14Layer.SYMBOL) tr("返回", "Back", "返回") else "符",
                        fontSize = 14.5.sp,
                        isActiveHighlight = currentLayer == Flypy14Layer.SYMBOL,
                        modifier = Modifier
                            .weight(1.38f)
                            .fillMaxHeight(),
                        onClick = {
                            if (currentLayer == Flypy14Layer.SYMBOL) {
                                currentLayer = Flypy14Layer.MAIN
                            } else {
                                if (hasActiveComposing) onFlushComposingBeforeLayerSwitch()
                                currentLayer = Flypy14Layer.SYMBOL
                            }
                            isMoreSymbols = false
                        }
                    )

                    val showSecondBadge = hasActiveComposing && commaPeriodQuickSelect && flypyCandidateCount >= 2
                    val showThirdBadge = hasActiveComposing && commaPeriodQuickSelect && flypyCandidateCount >= 3
                    val isIdleChineseComma = isFlypyChineseMode && !isInSubLayer && !hasActiveComposing
                    val isIdlePeriod = !isInSubLayer && !hasActiveComposing

                    // 3. [，] (1.09f, white)
                    Flypy14PunctKey(
                        label = if (isFlypyChineseMode && !isInSubLayer) "，" else ",",
                        swipeUpBadge = if (showSecondBadge) "2" else null,
                        highlightSwipeUpBadge = showSecondBadge,
                        modifier = Modifier
                            .weight(1.09f)
                            .fillMaxHeight(),
                        onClick = {
                            if (isInSubLayer) {
                                onCommitSecondarySymbol(",")
                            } else {
                                onCommaOrPeriodKey(true)
                            }
                        },
                        onSwipeUp = if (isIdleChineseComma) ({ onCommitChar(";") }) else null
                    )

                    // 4. Spacebar with Mic-on-Bracket icon (2.31f, white): hold >=240ms dictates in-place, swipe up to cancel
                    Flypy14SpaceBarKey(
                        isVoiceRecording = isVoiceRecording,
                        inputSessionToken = inputSessionToken,
                        isComposing14 = isFlypyChineseMode && hasActiveComposing && !isInSubLayer,
                        onTap = onInsertSpace,
                        onMoveCursorByStep = onMoveCursorByStep,
                        onStartVoiceDictation = onStartVoiceDictation,
                        onStopVoiceDictation = onStopVoiceDictation,
                        onCancelVoiceDictation = onCancelVoiceDictation,
                        modifier = Modifier
                            .weight(2.31f)
                            .fillMaxHeight()
                    )

                    // 5. [。] (1.09f, white)
                    Flypy14PunctKey(
                        label = if (isFlypyChineseMode && !isInSubLayer) "。" else ".",
                        swipeUpBadge = if (showThirdBadge) "3" else null,
                        highlightSwipeUpBadge = showThirdBadge,
                        modifier = Modifier
                            .weight(1.09f)
                            .fillMaxHeight(),
                        onClick = {
                            if (isInSubLayer) {
                                onCommitSecondarySymbol(".")
                            } else {
                                onCommaOrPeriodKey(false)
                            }
                        },
                        onSwipeUp = if (isIdlePeriod) {
                            { onSwipeUpPeriodSlash?.invoke() ?: onCommitChar("/") }
                        } else {
                            null
                        }
                    )

                    // 6. [中/英] (1.39f, grey): low-latency pointerInput (instant tap toggle, 420ms long-press IME picker)
                    var langPressed by remember { mutableStateOf(false) }
                    val currentOnToggleLang by rememberUpdatedState(onToggleFlypyLanguageMode)
                    val currentOnSwitchIme by rememberUpdatedState(onSwitchSystemIme)
                    val effectiveChinese = isFlypyChineseMode && !isInSubLayer
                    Box(
                        modifier = Modifier
                            .weight(1.39f)
                            .fillMaxHeight()
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    langPressed = true
                                    var longTriggered = false
                                    try {
                                        val up = withTimeout(420L) {
                                            waitForUpOrCancellation()
                                        }
                                        if (up != null) {
                                            up.consume()
                                            currentOnToggleLang()
                                        }
                                    } catch (_: PointerEventTimeoutCancellationException) {
                                        longTriggered = true
                                        currentOnSwitchIme()
                                        waitForUpOrCancellation()
                                    } finally {
                                        langPressed = false
                                    }
                                    if (longTriggered) Unit
                                }
                            }
                            .padding(horizontal = FLYPY14_CELL_HPAD, vertical = FLYPY14_CELL_VPAD)
                    ) {
                        Flypy14KeycapSurface(
                            isPressed = langPressed,
                            cornerRadius = FLYPY14_KEY_CORNER,
                            faceColor = if (langPressed) palette.keyBorder else palette.keyCapSecondaryBg,
                            borderColor = palette.keyBorder.copy(alpha = 0.50f),
                            shadowColor = palette.keyShadow
                        ) {
                            Row(
                                modifier = Modifier.align(Alignment.Center),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (effectiveChinese) "中" else "EN",
                                    color = palette.keyTextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
                                )
                                Text(
                                    text = if (effectiveChinese) "/英" else "/中",
                                    color = palette.keyTextMuted.copy(alpha = 0.72f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Normal,
                                    maxLines = 1,
                                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
                                )
                            }
                        }
                    }

                    // 7. [清除 / 回车] (1.37f, grey when composing or secondary, primary accent when idle primary action)
                    val isPrimaryAction = !hasActiveComposing && enterActionInfo.performEditorActionId != null
                    val enterInteraction = remember { MutableInteractionSource() }
                    val enterPressed by enterInteraction.collectIsPressedAsState()
                    val enterBg = when {
                        isPrimaryAction && enterPressed -> palette.primaryMicSolid.copy(alpha = 0.86f)
                        isPrimaryAction -> palette.primaryMicSolid
                        enterPressed -> palette.keyBorder
                        else -> palette.keyCapSecondaryBg
                    }
                    val enterContentColor = if (isPrimaryAction) palette.onPrimaryMic else palette.keyTextPrimary

                    Box(
                        modifier = Modifier
                            .weight(1.37f)
                            .fillMaxHeight()
                            .clickable(
                                interactionSource = enterInteraction,
                                indication = null,
                                onClick = {
                                    if (hasActiveComposing) onClearComposing() else onEnterOrNewline()
                                }
                            )
                            .padding(horizontal = FLYPY14_CELL_HPAD, vertical = FLYPY14_CELL_VPAD)
                    ) {
                        Flypy14KeycapSurface(
                            isPressed = enterPressed,
                            cornerRadius = FLYPY14_KEY_CORNER,
                            faceColor = enterBg,
                            borderColor = if (isPrimaryAction) Color.Transparent else palette.keyBorder.copy(alpha = 0.50f),
                            shadowColor = palette.keyShadow
                        ) {
                            val clearLabel = if (Flypy14Ux.VISUAL && isFlypyChineseMode) {
                                tr("清码", "Clear", "清碼")
                            } else {
                                tr("清除", "Clear", "清除")
                            }
                            Text(
                                text = if (hasActiveComposing) clearLabel else enterActionInfo.label,
                                color = enterContentColor,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(horizontal = 2.dp),
                                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
                            )
                        }
                    }
                }
            }

            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isCompactLandscape) 2.dp else 5.dp)
            )
        }

        Flypy14PopupOverlayHost(
            previewState = previewState,
            showKeyPopupPreview = showKeyPopupPreview,
            rootWidthPxProvider = { rootLayout.sizePx.width }
        )
    }
}

private class Flypy14RootLayoutRef {
    var posInWindow: Offset = Offset.Zero
    var sizePx: IntSize = IntSize.Zero
    var previewSeq: Long = 0L
}

@Composable
private fun BoxScope.Flypy14PopupOverlayHost(
    previewState: State<Flypy14PopupPreview?>,
    showKeyPopupPreview: Boolean,
    rootWidthPxProvider: () -> Int
) {
    val preview = previewState.value
    val widthPx = rootWidthPxProvider()
    if (preview != null && (showKeyPopupPreview || preview.isHighlighted) && widthPx > 0) {
        Flypy14KeyMagnifierBubble(
            preview = preview,
            rootWidthPx = widthPx
        )
    }
}

@Composable
private fun Flypy14KeycapSurface(
    isPressed: Boolean,
    cornerRadius: Dp,
    faceColor: Color,
    borderColor: Color,
    shadowColor: Color,
    borderWidth: Dp = 0.55.dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    val density = LocalDensity.current
    val pressTranslatePx = with(density) { 1.dp.toPx() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = if (isPressed) pressTranslatePx else 0f
            }
            .clip(shape)
            .background(if (isPressed) Color.Transparent else shadowColor)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = if (isPressed) 0.dp else FLYPY14_BOTTOM_RIM)
                .clip(shape)
                .background(faceColor)
                .then(
                    if (borderColor != Color.Transparent) {
                        Modifier.border(borderWidth, borderColor, shape)
                    } else {
                        Modifier
                    }
                ),
            content = content
        )
    }
}

@Composable
private fun Flypy14LetterKey(
    spec: Flypy14KeySpec,
    onCommitToken: (String) -> Unit,
    onCommitTopSymbol: (String) -> Unit,
    onPreviewUpdate: (String, String?, Boolean, Offset, IntSize) -> Long,
    onPreviewEnd: (Long) -> Unit,
    onTapNormalized: ((Char, Float, Float) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val isLandscape = LocalKeyboardMetrics.current.isLandscape
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 18.dp.toPx() }
    val cancelSlopPx = with(density) { FLYPY14_KEY_CANCEL_SLOP_DP.dp.toPx() }
    val swipeCancelSlopPx = with(density) { FLYPY14_SWIPE_CANCEL_SLOP_DP.dp.toPx() }

    var keyPosInWindow by remember { mutableStateOf(Offset.Zero) }
    var keySize by remember { mutableStateOf(IntSize.Zero) }
    var activeGesture by remember { mutableStateOf(Flypy14Gesture.NONE) }

    val currentSpec by rememberUpdatedState(spec)
    val currentOnCommitToken by rememberUpdatedState(onCommitToken)
    val currentOnCommitTopSymbol by rememberUpdatedState(onCommitTopSymbol)
    val currentOnPreviewUpdate by rememberUpdatedState(onPreviewUpdate)
    val currentOnPreviewEnd by rememberUpdatedState(onPreviewEnd)
    val currentOnTapNormalized by rememberUpdatedState(onTapNormalized)

    fun previewTextFor(dir: Flypy14Gesture): Triple<String, String?, Boolean> {
        return when {
            dir == Flypy14Gesture.UP && currentSpec.topSymbol.isNotEmpty() -> Triple(
                currentSpec.topSymbol,
                null,
                true
            )
            !currentSpec.isDual -> Triple(
                currentSpec.leftChar.uppercaseChar().toString(),
                currentSpec.leftHint,
                false
            )
            dir == Flypy14Gesture.LEFT -> Triple(
                currentSpec.leftChar.uppercaseChar().toString(),
                currentSpec.leftHint,
                true
            )
            dir == Flypy14Gesture.RIGHT -> Triple(
                currentSpec.rightChar!!.uppercaseChar().toString(),
                currentSpec.rightHint,
                true
            )
            else -> Triple(
                "${currentSpec.leftChar.uppercaseChar()} ${currentSpec.rightChar!!.uppercaseChar()}",
                "${currentSpec.leftHint} | ${currentSpec.rightHint}",
                false
            )
        }
    }

    val isPressed = activeGesture != Flypy14Gesture.NONE && activeGesture != Flypy14Gesture.CANCELLED

    BoxWithConstraints(
        modifier = modifier
            .onGloballyPositioned { coords ->
                keyPosInWindow = coords.positionInWindow()
                keySize = coords.size
            }
            .pointerInput(spec.primaryLabel) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startPos = down.position
                    var gesture = Flypy14Gesture.TAP
                    activeGesture = gesture

                    val (initLabel, initHint, initHi) = previewTextFor(gesture)
                    var activePreviewToken = currentOnPreviewUpdate(
                        initLabel,
                        initHint,
                        initHi,
                        keyPosInWindow,
                        keySize
                    )

                    var completedNormally = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val nextGesture = resolveFlypy14LetterKeyGesture(
                                positionX = change.position.x,
                                positionY = change.position.y,
                                startX = startPos.x,
                                startY = startPos.y,
                                keyWidthPx = size.width.toFloat(),
                                keyHeightPx = size.height.toFloat(),
                                swipeThresholdPx = swipeThresholdPx,
                                cancelSlopPx = cancelSlopPx,
                                isDual = currentSpec.isDual,
                                hasTopSymbol = currentSpec.topSymbol.isNotEmpty(),
                                swipeCancelSlopPx = swipeCancelSlopPx
                            )
                            if (nextGesture != gesture) {
                                gesture = nextGesture
                                activeGesture = nextGesture
                                if (nextGesture == Flypy14Gesture.CANCELLED) {
                                    currentOnPreviewEnd(activePreviewToken)
                                    activePreviewToken = 0L
                                } else {
                                    val (lbl, hint, hi) = previewTextFor(nextGesture)
                                    activePreviewToken = currentOnPreviewUpdate(
                                        lbl,
                                        hint,
                                        hi,
                                        keyPosInWindow,
                                        keySize
                                    )
                                }
                            }
                            if (!change.pressed) {
                                change.consume()
                                completedNormally = true
                                break
                            }
                        }
                    } finally {
                        activeGesture = Flypy14Gesture.NONE
                        currentOnPreviewEnd(activePreviewToken)
                    }

                    if (completedNormally && gesture != Flypy14Gesture.CANCELLED) {
                        val emitTapCoords = {
                            val nx = if (size.width > 0) (startPos.x / size.width.toFloat()).coerceIn(0f, 1f) else 0.5f
                            val ny = if (size.height > 0) (startPos.y / size.height.toFloat()).coerceIn(0f, 1f) else 0.5f
                            val keyChar = currentSpec.tapToken
                            currentOnTapNormalized?.invoke(keyChar, nx, ny)
                            Flypy14TapTelemetryRelay.listener?.invoke(keyChar, nx, ny)
                        }
                        when {
                            gesture == Flypy14Gesture.UP && currentSpec.topSymbol.isNotEmpty() ->
                                currentOnCommitTopSymbol(currentSpec.topSymbol)
                            !currentSpec.isDual -> {
                                emitTapCoords()
                                currentOnCommitToken(currentSpec.tapToken.toString())
                            }
                            gesture == Flypy14Gesture.LEFT ->
                                currentOnCommitToken(currentSpec.leftChar.toString())
                            gesture == Flypy14Gesture.RIGHT ->
                                currentOnCommitToken(currentSpec.rightChar!!.toString())
                            else -> {
                                emitTapCoords()
                                currentOnCommitToken(currentSpec.tapToken.toString())
                            }
                        }
                    }
                }
            }
            .padding(
                horizontal = FLYPY14_CELL_HPAD,
                vertical = if (isLandscape) 1.5.dp else FLYPY14_CELL_VPAD
            )
    ) {
        val compactLandscape = isLandscape || (maxHeight > 0.dp && maxHeight < 36.dp)
        val flatVisual = Flypy14Ux.VISUAL
        val faceHeightDp = if (maxHeight > 0.dp) {
            (maxHeight - FLYPY14_BOTTOM_RIM).value.coerceAtLeast(20f)
        } else if (compactLandscape) {
            32f
        } else {
            45.6f
        }
        val keyMetrics = resolveFlypy14LetterKeyMetrics(
            faceHeightDp = faceHeightDp,
            fontScale = density.fontScale,
            isDual = spec.isDual,
            hasTopSymbol = spec.topSymbol.isNotEmpty(),
            compactLandscape = compactLandscape,
            flatVisual = flatVisual
        )
        val letterWeight = if (flatVisual) FontWeight.SemiBold else FontWeight.Normal
        val hintWeight = if (flatVisual) FontWeight.Normal else FontWeight.Medium
        val hintIdleAlpha = if (flatVisual) 0.48f else 0.62f
        val topSymbolIdleAlpha = if (flatVisual) 0.50f else 0.75f
        val isAccentBorder = activeGesture == Flypy14Gesture.LEFT ||
            activeGesture == Flypy14Gesture.RIGHT ||
            activeGesture == Flypy14Gesture.UP

        Flypy14KeycapSurface(
            isPressed = isPressed,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = if (isPressed) palette.keyBorder else palette.keyCapBg,
            borderColor = if (isAccentBorder) TypeFreeEmerald.copy(alpha = 0.72f) else palette.keyBorder.copy(alpha = 0.50f),
            shadowColor = palette.keyShadow
        ) {
            // Top numeric / punctuation symbol: TopCenter in portrait, TopEnd in compact landscape so main letters stay vertically centered
            if (spec.topSymbol.isNotEmpty()) {
                val upActive = activeGesture == Flypy14Gesture.UP
                Text(
                    text = spec.topSymbol,
                    color = if (upActive) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = topSymbolIdleAlpha),
                    fontSize = keyMetrics.topSymbolSize,
                    lineHeight = keyMetrics.topSymbolLineHeight,
                    fontWeight = if (upActive) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    modifier = if (compactLandscape) {
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 1.dp, end = 4.dp)
                    } else {
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 1.dp)
                    },
                    style = FLYPY14_TEXT_STYLE
                )
            }

            if (spec.isDual) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = keyMetrics.contentTopPadding,
                            bottom = keyMetrics.contentBottomPadding,
                            start = if (compactLandscape) 4.dp else 2.dp,
                            end = if (compactLandscape) 4.dp else 2.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val leftHighlighted = activeGesture == Flypy14Gesture.LEFT
                    val rightHighlighted = activeGesture == Flypy14Gesture.RIGHT

                    if (compactLandscape) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (leftHighlighted) TypeFreeEmerald.copy(alpha = 0.14f) else Color.Transparent),
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = spec.leftChar.uppercaseChar().toString(),
                                color = if (leftHighlighted) TypeFreeEmerald else palette.keyTextPrimary,
                                fontSize = keyMetrics.letterSize,
                                lineHeight = keyMetrics.letterLineHeight,
                                fontWeight = letterWeight,
                                maxLines = 1,
                                style = FLYPY14_TEXT_STYLE
                            )
                            Text(
                                text = spec.leftHint,
                                color = if (leftHighlighted) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                                fontSize = keyMetrics.hintSize,
                                lineHeight = keyMetrics.hintLineHeight,
                                fontWeight = hintWeight,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                                style = FLYPY14_TEXT_STYLE
                            )
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (rightHighlighted) TypeFreeEmerald.copy(alpha = 0.14f) else Color.Transparent),
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = spec.rightChar!!.uppercaseChar().toString(),
                                color = if (rightHighlighted) TypeFreeEmerald else palette.keyTextPrimary,
                                fontSize = keyMetrics.letterSize,
                                lineHeight = keyMetrics.letterLineHeight,
                                fontWeight = letterWeight,
                                maxLines = 1,
                                style = FLYPY14_TEXT_STYLE
                            )
                            Text(
                                text = spec.rightHint,
                                color = if (rightHighlighted) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                                fontSize = keyMetrics.hintSize,
                                lineHeight = keyMetrics.hintLineHeight,
                                fontWeight = hintWeight,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                                style = FLYPY14_TEXT_STYLE
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (leftHighlighted) TypeFreeEmerald.copy(alpha = 0.14f) else Color.Transparent),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = spec.leftChar.uppercaseChar().toString(),
                                color = if (leftHighlighted) TypeFreeEmerald else palette.keyTextPrimary,
                                fontSize = keyMetrics.letterSize,
                                lineHeight = keyMetrics.letterLineHeight,
                                fontWeight = letterWeight,
                                maxLines = 1,
                                style = FLYPY14_TEXT_STYLE
                            )
                            Text(
                                text = spec.leftHint,
                                color = if (leftHighlighted) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                                fontSize = keyMetrics.hintSize,
                                lineHeight = keyMetrics.hintLineHeight,
                                fontWeight = hintWeight,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                                style = FLYPY14_TEXT_STYLE
                            )
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (rightHighlighted) TypeFreeEmerald.copy(alpha = 0.14f) else Color.Transparent),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = spec.rightChar!!.uppercaseChar().toString(),
                                color = if (rightHighlighted) TypeFreeEmerald else palette.keyTextPrimary,
                                fontSize = keyMetrics.letterSize,
                                lineHeight = keyMetrics.letterLineHeight,
                                fontWeight = letterWeight,
                                maxLines = 1,
                                style = FLYPY14_TEXT_STYLE
                            )
                            Text(
                                text = spec.rightHint,
                                color = if (rightHighlighted) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                                fontSize = keyMetrics.hintSize,
                                lineHeight = keyMetrics.hintLineHeight,
                                fontWeight = hintWeight,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                                style = FLYPY14_TEXT_STYLE
                            )
                        }
                    }
                }
            } else if (compactLandscape) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = keyMetrics.contentTopPadding,
                            bottom = keyMetrics.contentBottomPadding,
                            start = 4.dp,
                            end = 4.dp
                        ),
                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = spec.leftChar.uppercaseChar().toString(),
                        color = palette.keyTextPrimary,
                        fontSize = keyMetrics.letterSize,
                        lineHeight = keyMetrics.letterLineHeight,
                        fontWeight = letterWeight,
                        maxLines = 1,
                        style = FLYPY14_TEXT_STYLE
                    )
                    Text(
                        text = spec.leftHint,
                        color = palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                        fontSize = keyMetrics.hintSize,
                        lineHeight = keyMetrics.hintLineHeight,
                        fontWeight = hintWeight,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                        style = FLYPY14_TEXT_STYLE
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = keyMetrics.contentTopPadding,
                            bottom = keyMetrics.contentBottomPadding,
                            start = 3.dp,
                            end = 3.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = spec.leftChar.uppercaseChar().toString(),
                        color = palette.keyTextPrimary,
                        fontSize = keyMetrics.letterSize,
                        lineHeight = keyMetrics.letterLineHeight,
                        fontWeight = letterWeight,
                        maxLines = 1,
                        style = FLYPY14_TEXT_STYLE
                    )
                    Text(
                        text = spec.leftHint,
                        color = palette.keyTextMuted.copy(alpha = hintIdleAlpha),
                        fontSize = keyMetrics.hintSize,
                        lineHeight = keyMetrics.hintLineHeight,
                        fontWeight = hintWeight,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                        style = FLYPY14_TEXT_STYLE
                    )
                }
            }
        }
    }
}

@Composable
private fun Flypy14KeyMagnifierBubble(
    preview: Flypy14PopupPreview,
    rootWidthPx: Int
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val density = LocalDensity.current
    val bubbleWidthDp = if (preview.hintLabel.isNullOrBlank()) 48.dp else 64.dp
    val bubbleHeightDp = 50.dp
    val bubbleWidthPx = with(density) { bubbleWidthDp.toPx() }
    val bubbleHeightPx = with(density) { bubbleHeightDp.toPx() }
    val overlapPx = with(density) { 6.dp.toPx() }
    val edgeMarginPx = with(density) { 2.dp.roundToPx() }
    val minTopYInRootPx = with(density) { (-41).dp.roundToPx() }

    val maxX = (rootWidthPx - bubbleWidthPx.roundToInt() - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val offsetX = (preview.centerXInRootPx - bubbleWidthPx / 2f).roundToInt().coerceIn(edgeMarginPx, maxX)
    val offsetY = (preview.keyTopInRootPx - bubbleHeightPx + overlapPx).roundToInt()
        .coerceAtLeast(minTopYInRootPx)

    val bubbleShape = RoundedCornerShape(10.dp)

    Box(
        modifier = Modifier
            .zIndex(12f)
            .offset { IntOffset(offsetX, offsetY) }
            .size(width = bubbleWidthDp, height = bubbleHeightDp)
            .shadow(elevation = 6.dp, shape = bubbleShape, clip = false)
            .clip(bubbleShape)
            .background(palette.keyPopupBg)
            .border(
                width = if (preview.isHighlighted) 1.2.dp else 0.85.dp,
                color = if (preview.isHighlighted) TypeFreeEmerald else palette.keyBorder,
                shape = bubbleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            val primarySp = if (preview.primaryLabel.length > 1) 19f else 23f
            Text(
                text = preview.primaryLabel,
                color = if (preview.isHighlighted) TypeFreeEmerald else palette.keyTextPrimary,
                fontSize = primarySp.sp,
                lineHeight = (primarySp * 1.12f).sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                style = FLYPY14_TEXT_STYLE
            )
            if (!preview.hintLabel.isNullOrBlank()) {
                Text(
                    text = preview.hintLabel,
                    color = palette.keyTextMuted,
                    fontSize = 8.5.sp,
                    lineHeight = (8.5f * 1.48f).sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    style = FLYPY14_TEXT_STYLE
                )
            }
        }
    }
}

@Composable
private fun Flypy14SimpleKey(
    label: String,
    fontSize: TextUnit,
    onPreviewStart: (String, Offset, IntSize) -> Long,
    onPreviewEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val isLandscape = LocalKeyboardMetrics.current.isLandscape
    var keyPosInWindow by remember { mutableStateOf(Offset.Zero) }
    var keySize by remember { mutableStateOf(IntSize.Zero) }
    var isPressed by remember { mutableStateOf(false) }

    val currentLabel by rememberUpdatedState(label)
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnPreviewStart by rememberUpdatedState(onPreviewStart)
    val currentOnPreviewEnd by rememberUpdatedState(onPreviewEnd)

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                keyPosInWindow = coords.positionInWindow()
                keySize = coords.size
            }
            .pointerInput(label) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    isPressed = true
                    val token = currentOnPreviewStart(currentLabel, keyPosInWindow, keySize)
                    var completed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                completed = true
                                break
                            }
                        }
                    } finally {
                        isPressed = false
                        currentOnPreviewEnd(token)
                    }
                    if (completed) {
                        currentOnClick()
                    }
                }
            }
            .padding(
                horizontal = FLYPY14_CELL_HPAD,
                vertical = if (isLandscape) 1.5.dp else FLYPY14_CELL_VPAD
            )
    ) {
        Flypy14KeycapSurface(
            isPressed = isPressed,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = if (isPressed) palette.keyBorder else palette.keyCapBg,
            borderColor = palette.keyBorder.copy(alpha = 0.50f),
            shadowColor = palette.keyShadow
        ) {
            Text(
                text = label,
                color = palette.keyTextPrimary,
                fontSize = if (isLandscape) (fontSize.value * 0.88f).sp else fontSize,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

@Composable
private fun Flypy14PunctKey(
    label: String,
    swipeUpBadge: String?,
    highlightSwipeUpBadge: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onSwipeUp: (() -> Unit)? = null
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val isLandscape = LocalKeyboardMetrics.current.isLandscape
    val density = LocalDensity.current
    val swipeUpThresholdPx = with(density) { 22.dp.toPx() }
    var isPressed by remember { mutableStateOf(false) }

    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnSwipeUp by rememberUpdatedState(onSwipeUp)

    Box(
        modifier = modifier
            .pointerInput(label, onSwipeUp != null) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startPos = down.position
                    isPressed = true
                    var swipedUp = false
                    var completed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val dy = change.position.y - startPos.y
                            if (!swipedUp && currentOnSwipeUp != null && dy <= -swipeUpThresholdPx) {
                                swipedUp = true
                                change.consume()
                                currentOnSwipeUp?.invoke()
                            }
                            if (!change.pressed) {
                                change.consume()
                                completed = true
                                break
                            }
                        }
                    } finally {
                        isPressed = false
                    }
                    if (completed && !swipedUp) {
                        currentOnClick()
                    }
                }
            }
            .padding(
                horizontal = FLYPY14_CELL_HPAD,
                vertical = if (isLandscape) 1.5.dp else FLYPY14_CELL_VPAD
            )
    ) {
        Flypy14KeycapSurface(
            isPressed = isPressed,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = if (isPressed) palette.keyBorder else palette.keyCapBg,
            borderColor = palette.keyBorder.copy(alpha = 0.50f),
            shadowColor = palette.keyShadow
        ) {
            if (!swipeUpBadge.isNullOrBlank()) {
                Text(
                    text = swipeUpBadge,
                    color = if (highlightSwipeUpBadge) TypeFreeEmerald else palette.keyTextMuted.copy(alpha = 0.65f),
                    fontSize = if (isLandscape) 8.sp else 8.5.sp,
                    fontWeight = if (highlightSwipeUpBadge) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                    modifier = if (isLandscape) {
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 1.dp, end = 4.dp)
                    } else {
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 2.dp)
                    }
                )
            }
            Text(
                text = label,
                color = palette.keyTextPrimary,
                fontSize = if (isLandscape) 16.sp else 18.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = if (!isLandscape && !swipeUpBadge.isNullOrBlank()) 2.dp else 0.dp)
            )
        }
    }
}

@Composable
private fun Flypy14SpaceBarKey(
    isVoiceRecording: Boolean = false,
    inputSessionToken: Int = 0,
    isComposing14: Boolean = false,
    onTap: () -> Unit,
    onMoveCursorByStep: (Int) -> Unit,
    onStartVoiceDictation: () -> Unit,
    onStopVoiceDictation: () -> Unit,
    onCancelVoiceDictation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current
    val cursorStepPx = with(density) { 10.dp.toPx() }
    val slideStartPx = with(density) { 12.dp.toPx() }
    val verticalAbortPx = with(density) { 18.dp.toPx() }
    val voiceCancelUpPx = with(density) { 40.dp.toPx() }

    val currentIsComposing14 by rememberUpdatedState(isComposing14)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnMoveCursor by rememberUpdatedState(onMoveCursorByStep)
    val currentOnStartVoice by rememberUpdatedState(onStartVoiceDictation)
    val currentOnStopVoice by rememberUpdatedState(onStopVoiceDictation)
    val currentOnCancelVoice by rememberUpdatedState(onCancelVoiceDictation)

    val gesture = remember(cursorStepPx, slideStartPx, verticalAbortPx, voiceCancelUpPx) {
        Flypy14SpaceGesture(
            longPressMs = Flypy14SpaceGesture.DEFAULT_LONG_PRESS_MS,
            slideStartPx = slideStartPx,
            cursorStepPx = cursorStepPx,
            verticalAbortPx = verticalAbortPx,
            voiceCancelUpPx = voiceCancelUpPx
        )
    }

    var isPressed by remember { mutableStateOf(false) }
    var isCursorSliding by remember { mutableStateOf(false) }
    var isVoiceHolding by remember { mutableStateOf(false) }
    var isVoiceCancelArmed by remember { mutableStateOf(false) }
    var micPermissionDeniedToken by remember { mutableLongStateOf(0L) }
    var activeLongPressJob by remember { mutableStateOf<Job?>(null) }

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    fun syncUiFromGesture() {
        val wasCancelArmed = isVoiceCancelArmed
        isPressed = gesture.isPressed
        isCursorSliding = gesture.isCursorSliding
        isVoiceHolding = gesture.isVoiceHolding
        isVoiceCancelArmed = gesture.isVoiceCancelArmed
        if (!wasCancelArmed && isVoiceCancelArmed) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    fun dispatchEffect(effect: Flypy14SpaceGesture.Effect) {
        when (effect) {
            Flypy14SpaceGesture.Effect.None -> Unit
            Flypy14SpaceGesture.Effect.TapSpace -> currentOnTap()
            is Flypy14SpaceGesture.Effect.MoveCursor -> currentOnMoveCursor(effect.steps)
            Flypy14SpaceGesture.Effect.StartVoice -> {
                if (hasRecordAudioPermission()) {
                    micPermissionDeniedToken = 0L
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    currentOnStartVoice()
                } else {
                    // Pre-check failed: abort locally without emitting Down/Up/Cancel to voice backend
                    gesture.onFocusLost()
                    syncUiFromGesture()
                    micPermissionDeniedToken += 1L
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            Flypy14SpaceGesture.Effect.StopVoice -> currentOnStopVoice()
            Flypy14SpaceGesture.Effect.CancelVoice -> currentOnCancelVoice()
        }
    }

    fun cancelActiveGestureForFocusLoss() {
        activeLongPressJob?.cancel()
        activeLongPressJob = null
        val effect = gesture.onFocusLost()
        syncUiFromGesture()
        dispatchEffect(effect)
    }

    LaunchedEffect(windowInfo.isWindowFocused) {
        if (!windowInfo.isWindowFocused) {
            cancelActiveGestureForFocusLoss()
        }
    }

    LaunchedEffect(inputSessionToken) {
        micPermissionDeniedToken = 0L
        cancelActiveGestureForFocusLoss()
    }

    LaunchedEffect(micPermissionDeniedToken) {
        if (micPermissionDeniedToken > 0L) {
            delay(2000L)
            micPermissionDeniedToken = 0L
        }
    }

    DisposableEffect(gesture) {
        onDispose {
            activeLongPressJob?.cancel()
            activeLongPressJob = null
            val effect = gesture.onFocusLost()
            dispatchEffect(effect)
        }
    }

    val isVoiceActive = isVoiceHolding || isVoiceRecording
    val showMicPermissionDenied = micPermissionDeniedToken > 0L

    Box(
        modifier = modifier
            .pointerInput(gesture, inputSessionToken) {
                coroutineScope {
                    val outerScope = this
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        if (currentIsComposing14) {
                            Flypy14Timing.touch()
                        }
                        val downEffect = gesture.onDown(
                            pointerId = down.id.value,
                            x = down.position.x,
                            y = down.position.y,
                            nowMs = down.uptimeMillis
                        )
                        syncUiFromGesture()
                        dispatchEffect(downEffect)

                        if (gesture.isLongPressPending) {
                            activeLongPressJob?.cancel()
                            activeLongPressJob = outerScope.launch {
                                delay(gesture.longPressMs)
                                val timeoutEffect = gesture.onLongPressTimeout()
                                syncUiFromGesture()
                                dispatchEffect(timeoutEffect)
                            }
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedCount = event.changes.count { it.pressed }
                                val hasOtherPointerDown = event.changes.any { it.id != down.id && it.pressed }
                                if (pressedCount > 1 || hasOtherPointerDown) {
                                    activeLongPressJob?.cancel()
                                    activeLongPressJob = null
                                    val multiTouchEffect = gesture.onMultiTouch()
                                    syncUiFromGesture()
                                    dispatchEffect(multiTouchEffect)
                                }

                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null) {
                                    activeLongPressJob?.cancel()
                                    activeLongPressJob = null
                                    val missingEffect = gesture.onSystemCancel()
                                    syncUiFromGesture()
                                    dispatchEffect(missingEffect)
                                    break
                                }

                                if (!change.pressed) {
                                    activeLongPressJob?.cancel()
                                    activeLongPressJob = null
                                    val endEffect = if (change.isConsumed) {
                                        gesture.onSystemCancel()
                                    } else {
                                        change.consume()
                                        gesture.onUp(
                                            pointerId = down.id.value,
                                            x = change.position.x,
                                            y = change.position.y,
                                            nowMs = change.uptimeMillis
                                        )
                                    }
                                    syncUiFromGesture()
                                    dispatchEffect(endEffect)
                                    break
                                }

                                if (gesture.phase != Flypy14SpaceGesture.Phase.ABORTED) {
                                    val moveEffect = gesture.onMove(
                                        pointerId = down.id.value,
                                        x = change.position.x,
                                        y = change.position.y,
                                        activePointerCount = pressedCount,
                                        nowMs = change.uptimeMillis
                                    )
                                    if (!gesture.isLongPressPending) {
                                        activeLongPressJob?.cancel()
                                        activeLongPressJob = null
                                    }
                                    syncUiFromGesture()
                                    dispatchEffect(moveEffect)
                                    if (gesture.isCursorSliding || gesture.isVoiceHolding) {
                                        change.consume()
                                    }
                                }
                            }
                        } finally {
                            activeLongPressJob?.cancel()
                            activeLongPressJob = null
                            val fallbackEffect = gesture.onSystemCancel()
                            syncUiFromGesture()
                            dispatchEffect(fallbackEffect)
                        }
                    }
                }
            }
            .padding(horizontal = FLYPY14_CELL_HPAD, vertical = FLYPY14_CELL_VPAD)
    ) {
        Flypy14KeycapSurface(
            isPressed = isPressed && !isVoiceActive && !showMicPermissionDenied,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = when {
                isVoiceCancelArmed -> if (palette.isDark) Color(0xFF451A1A) else Color(0xFFFEE2E2)
                isVoiceActive -> palette.capsuleSelectedBg
                showMicPermissionDenied && !isCursorSliding -> if (palette.isDark) Color(0xFF3F2A14) else Color(0xFFFFF7ED)
                isPressed -> palette.keyBorder
                else -> palette.keyCapBg
            },
            borderColor = when {
                isVoiceCancelArmed -> if (palette.isDark) Color(0xFFF87171).copy(alpha = 0.80f) else Color(0xFFDC2626).copy(alpha = 0.72f)
                isVoiceActive -> TypeFreeEmerald.copy(alpha = 0.72f)
                showMicPermissionDenied && !isCursorSliding -> if (palette.isDark) Color(0xFFFBBF24).copy(alpha = 0.78f) else Color(0xFFD97706).copy(alpha = 0.70f)
                else -> palette.keyBorder.copy(alpha = 0.50f)
            },
            shadowColor = palette.keyShadow
        ) {
            if (isVoiceCancelArmed) {
                Text(
                    text = tr("松手取消", "Release\nto cancel", "放開取消"),
                    color = if (palette.isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                    fontSize = 10.5.sp,
                    lineHeight = 12.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 4.dp)
                )
            } else if (isVoiceActive) {
                Text(
                    text = tr("录音中\n上滑取消", "Listening\nSwipe up", "錄音中\n上滑取消"),
                    color = if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857),
                    fontSize = 10.5.sp,
                    lineHeight = 12.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 4.dp)
                )
            } else if (isCursorSliding) {
                Text(
                    text = tr("◀ 光标 ▶", "◀ Cursor ▶", "◀ 游標 ▶"),
                    color = palette.keyTextPrimary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.Center)
                )
            } else if (showMicPermissionDenied) {
                Text(
                    text = tr("需麦克风权限", "Mic access\nneeded", "需麥克風權限"),
                    color = if (palette.isDark) Color(0xFFFDE68A) else Color(0xFFB45309),
                    fontSize = 10.5.sp,
                    lineHeight = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 4.dp)
                )
            } else if (Flypy14Ux.VISUAL) {
                // Subtle "空格" label + compact mic icon (preserves 240ms voice dictation, swipe-up cancel, tap, and cursor slide)
                val iconColor = palette.keyTextPrimary.copy(alpha = 0.76f)
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = tr("空格", "Space", "空格"),
                        color = palette.keyTextMuted.copy(alpha = 0.80f),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
                    )
                    Canvas(
                        modifier = Modifier.size(width = 13.dp, height = 16.dp)
                    ) {
                        val strokePx = 1.4.dp.toPx()
                        val cx = size.width / 2f

                        val capW = 4.6.dp.toPx()
                        val capH = 7.2.dp.toPx()
                        val capTop = 1.dp.toPx()
                        drawRoundRect(
                            color = iconColor,
                            topLeft = Offset(cx - capW / 2f, capTop),
                            size = Size(capW, capH),
                            cornerRadius = CornerRadius(capW / 2f, capW / 2f),
                            style = Stroke(width = strokePx)
                        )

                        val cupW = 8.2.dp.toPx()
                        val cupH = 6.2.dp.toPx()
                        val cupTop = capTop + 3.dp.toPx()
                        drawArc(
                            color = iconColor,
                            startAngle = 0f,
                            sweepAngle = 180f,
                            useCenter = false,
                            topLeft = Offset(cx - cupW / 2f, cupTop),
                            size = Size(cupW, cupH),
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )

                        val cupBottom = cupTop + cupH
                        val stemBottom = cupBottom + 2.4.dp.toPx()
                        drawLine(
                            color = iconColor,
                            start = Offset(cx, cupBottom),
                            end = Offset(cx, stemBottom),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = iconColor,
                            start = Offset(cx - 2.6.dp.toPx(), stemBottom),
                            end = Offset(cx + 2.6.dp.toPx(), stemBottom),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round
                        )
                    }
                }
            } else {
                // iFlytek-style Mic capsule + U-cup + stem centered above rounded spacebar bracket
                val iconColor = palette.keyTextPrimary.copy(alpha = 0.78f)
                Canvas(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(width = 36.dp, height = 22.dp)
                ) {
                    val strokePx = 1.55.dp.toPx()
                    val cx = size.width / 2f

                    // Mic capsule
                    val capW = 5.4.dp.toPx()
                    val capH = 8.4.dp.toPx()
                    val capTop = 1.dp.toPx()
                    drawRoundRect(
                        color = iconColor,
                        topLeft = Offset(cx - capW / 2f, capTop),
                        size = Size(capW, capH),
                        cornerRadius = CornerRadius(capW / 2f, capW / 2f),
                        style = Stroke(width = strokePx)
                    )

                    // Mic U-cup arc
                    val cupW = 9.4.dp.toPx()
                    val cupH = 7.4.dp.toPx()
                    val cupTop = capTop + 3.4.dp.toPx()
                    drawArc(
                        color = iconColor,
                        startAngle = 0f,
                        sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(cx - cupW / 2f, cupTop),
                        size = Size(cupW, cupH),
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )

                    // Mic stem
                    val cupBottom = cupTop + cupH
                    val stemBottom = cupBottom + 2.2.dp.toPx()
                    drawLine(
                        color = iconColor,
                        start = Offset(cx, cupBottom),
                        end = Offset(cx, stemBottom),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round
                    )

                    // Spacebar bracket └────────┘
                    val bLeft = 2.dp.toPx()
                    val bRight = size.width - 2.dp.toPx()
                    val bTop = stemBottom + 0.5.dp.toPx()
                    val bBottom = size.height - 1.5.dp.toPx()
                    val r = 2.2.dp.toPx()
                    val bracketPath = Path().apply {
                        moveTo(bLeft, bTop)
                        lineTo(bLeft, bBottom - r)
                        quadraticTo(bLeft, bBottom, bLeft + r, bBottom)
                        lineTo(bRight - r, bBottom)
                        quadraticTo(bRight, bBottom, bRight, bBottom - r)
                        lineTo(bRight, bTop)
                    }
                    drawPath(
                        path = bracketPath,
                        color = iconColor,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

@Composable
private fun Flypy14FunctionKey(
    label: String,
    fontSize: TextUnit = 13.5.sp,
    fontWeight: FontWeight = FontWeight.Medium,
    isActiveHighlight: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    Box(
        modifier = modifier
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = FLYPY14_CELL_HPAD, vertical = FLYPY14_CELL_VPAD)
    ) {
        Flypy14KeycapSurface(
            isPressed = isPressed,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = when {
                isPressed -> palette.keyBorder
                isActiveHighlight -> palette.capsuleSelectedBg
                else -> palette.keyCapSecondaryBg
            },
            borderColor = if (isActiveHighlight) TypeFreeEmerald.copy(alpha = 0.65f) else palette.keyBorder.copy(alpha = 0.50f),
            shadowColor = palette.keyShadow
        ) {
            Text(
                text = label,
                color = if (isActiveHighlight) TypeFreeEmerald else palette.keyTextPrimary,
                fontSize = fontSize,
                fontWeight = fontWeight,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Center),
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
            )
        }
    }
}

@Composable
private fun Flypy14RepeatingBackspaceKey(
    onBackspace: () -> Unit,
    onSwipeUpAction: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val density = LocalDensity.current
    val swipeUpThresholdPx = with(density) { 24.dp.toPx() }

    val currentOnBackspace by rememberUpdatedState(onBackspace)
    val currentOnSwipeUpAction by rememberUpdatedState(onSwipeUpAction)
    var isHolding by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .pointerInput(Unit) {
                coroutineScope {
                    val outerScope = this
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val startPos = down.position
                        isHolding = true
                        var swipedUp = false
                        var repeatStarted = false

                        val repeatJob = outerScope.launch {
                            delay(320L)
                            if (!swipedUp) {
                                repeatStarted = true
                                while (isActive && !swipedUp) {
                                    currentOnBackspace()
                                    delay(48L)
                                }
                            }
                        }
                        var completed = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val dy = change.position.y - startPos.y
                                if (!repeatStarted && !swipedUp && dy <= -swipeUpThresholdPx) {
                                    swipedUp = true
                                    repeatJob.cancel()
                                    change.consume()
                                    currentOnSwipeUpAction()
                                }
                                if (!change.pressed) {
                                    change.consume()
                                    completed = true
                                    break
                                }
                            }
                        } finally {
                            isHolding = false
                            repeatJob.cancel()
                        }

                        if (completed && !swipedUp && !repeatStarted) {
                            currentOnBackspace()
                        }
                    }
                }
            }
            .padding(horizontal = FLYPY14_CELL_HPAD, vertical = FLYPY14_CELL_VPAD)
    ) {
        Flypy14KeycapSurface(
            isPressed = isHolding,
            cornerRadius = FLYPY14_KEY_CORNER,
            faceColor = if (isHolding) palette.keyBorder else palette.keyCapSecondaryBg,
            borderColor = palette.keyBorder.copy(alpha = 0.50f),
            shadowColor = palette.keyShadow
        ) {
            Icon(
                imageVector = TypeFreeIcons.Backspace,
                contentDescription = "退格删除",
                tint = palette.keyTextPrimary,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(20.dp)
            )
        }
    }
}

/**
 * Compact host adapter keeping `KeyboardScreen.kt` concise and matching `BuiltInT9KeyboardHost`.
 */
@Composable
fun BuiltInFlypy14KeyboardHost(
    uiState: ImeUiState,
    showKeyPopupPreview: Boolean,
    commaPeriodQuickSelect: Boolean,
    onAction: (ImeUiAction) -> Unit,
    backspaceSwipeUpClearEnabled: Boolean = false,
    modifier: Modifier = Modifier
) {
    BuiltInFlypy14Keyboard(
        enterActionInfo = uiState.enterActionInfo,
        isFlypyChineseMode = uiState.isFlypyChineseMode,
        flypyComposingCode = uiState.flypyComposingCode,
        flypyCandidateCount = uiState.flypyCandidates.size,
        commaPeriodQuickSelect = commaPeriodQuickSelect,
        onCommitChar = { onAction(ImeUiAction.CommitQwertyChar(it)) },
        onCommitSecondarySymbol = { onAction(ImeUiAction.CommitSecondarySymbol(it)) },
        onMoveCursorByStep = { onAction(ImeUiAction.MoveCursorByChars(it)) },
        onCommaOrPeriodKey = { isComma -> onAction(ImeUiAction.CommaOrPeriodKey(isComma)) },
        onInsertSpace = { onAction(ImeUiAction.InsertSpace) },
        onToggleFlypyLanguageMode = { onAction(ImeUiAction.ToggleFlypyLanguageMode) },
        onClearComposing = { onAction(ImeUiAction.ClearFlypyComposing) },
        onFlushComposingBeforeLayerSwitch = { onAction(ImeUiAction.FlushFlypyComposing) },
        onBackspace = { onAction(ImeUiAction.Backspace) },
        onSwipeUpBackspaceUndo = { onAction(ImeUiAction.TriggerUndo) },
        backspaceSwipeUpClearEnabled = backspaceSwipeUpClearEnabled,
        onSwipeUpBackspaceClear = { onAction(ImeUiAction.ClearInputBox) },
        onEnterOrNewline = { onAction(ImeUiAction.EnterOrNewline) },
        onSwitchToVoice = { onAction(ImeUiAction.SelectTab(KeyboardTabMode.VOICE)) },
        isVoiceRecording = uiState.voicePhase is VoicePhase.Recording,
        onStartVoiceDictation = { onAction(ImeUiAction.Flypy14VoiceDown) },
        onStopVoiceDictation = { onAction(ImeUiAction.Flypy14VoiceUp) },
        onCancelVoiceDictation = { onAction(ImeUiAction.Flypy14VoiceCancel) },
        onSwitchSystemIme = { onAction(ImeUiAction.SwitchKeyboard) },
        inputSessionToken = uiState.inputSessionToken,
        showKeyPopupPreview = showKeyPopupPreview,
        onSwipeUpPeriodSlash = { onAction(ImeUiAction.SwipeUpPeriodSlash) },
        modifier = modifier
    )
}
