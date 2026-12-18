package com.typefree.ime.ime.candidates

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.Flypy14Ux
import com.typefree.ime.ime.ImeUiAction
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardMetrics
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@Composable
private fun flypy14AccentColor(): Color =
    if (LocalTypeFreeKeyboardPalette.current.isDark) Color(0xFF70E3BF) else Color(0xFF007555)

private fun formatFlypy14ReadingDisplayLabel(option: String): String =
    if (option.isEmpty()) "全部" else CandidatePanelPolicy.formatFlypy14ReadingLabel(option)

/**
 * Remembers and synchronizes the expanded candidate grid scroll store across collapse/re-expand
 * cycles while resetting whenever session or composing input changes.
 */
@Composable
internal fun rememberFlypy14GridScrollStore(uiState: ImeUiState): CandidateGridScrollStore {
    val store = remember { CandidateGridScrollStore() }
    val baseKey = CandidatePanelPolicy.baseCodeKey(uiState)
    store.syncInput(
        sessionToken = uiState.inputSessionToken,
        baseCode = baseKey,
        isComposing = uiState.isFlypyComposing
    )
    return store
}

/**
 * Top overhang slot above the 1.dp keyboard divider.
 * Uses the shared [Flypy14ReadingBar] for 14-key Xiaohe when [Flypy14Ux.BROWSE] is enabled,
 * keeping legacy [Flypy14PinyinOverhangBar] and [FloatingPreeditCapsule] intact otherwise.
 */
@Composable
internal fun Flypy14TopOverhangSlot(
    isActiveQwertyGrid: Boolean,
    uiState: ImeUiState,
    onAction: (ImeUiAction) -> Unit,
    fallbackPreedit: @Composable () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val isFlypy14 = uiState.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    val showPinyinOverhang = isActiveQwertyGrid && uiState.isFlypyComposing && isFlypy14 && (
        uiState.t9Syllables.size > 1 ||
            uiState.lockedSyllables.isNotEmpty() ||
            (Flypy14Ux.BROWSE && (uiState.activeSyllable.isNotEmpty() || uiState.hasNextSyllable))
        )
    val useFlatFlypy14Overhang = showPinyinOverhang && Flypy14Ux.BROWSE
    Box(
        modifier = if (useFlatFlypy14Overhang) {
            Modifier
                .fillMaxWidth()
                .height(KeyboardMetrics.PINYIN_OVERHANG_DP.dp)
                .background(palette.keyboardCanvas)
        } else {
            Modifier
                .fillMaxWidth()
                .height(
                    (if (showPinyinOverhang) KeyboardMetrics.PINYIN_OVERHANG_DP else KeyboardMetrics.FLOATING_PREEDIT_OVERHANG_DP).dp
                )
                .padding(start = 12.dp, end = 12.dp, bottom = 4.dp)
        },
        contentAlignment = if (useFlatFlypy14Overhang) Alignment.CenterStart else Alignment.BottomStart
    ) {
        if (showPinyinOverhang) {
            if (Flypy14Ux.BROWSE) {
                Flypy14ReadingBar(
                    state = uiState,
                    onAction = onAction,
                    browseEnabled = true,
                    isExpanded = false,
                    showNextSyllableButton = false
                )
            } else {
                Flypy14PinyinOverhangBar(
                    lockedSyllables = uiState.lockedSyllables,
                    syllableOptions = uiState.t9Syllables,
                    onSelectSyllable = { onAction(ImeUiAction.SelectT9Syllable(it)) },
                    onUnlockSyllable = { onAction(ImeUiAction.UnlockFlypy14Syllable(it)) }
                )
            }
        } else if (isActiveQwertyGrid && uiState.isFlypyComposing) {
            fallbackPreedit()
        }
    }
}

/**
 * Shared 14-key Xiaohe reading bar used by both the collapsed top overhang and the expanded
 * [CandidateGridOverlay].
 *
 * - Locked segments render with `×` and emit [ImeUiAction.UnlockFlypy14Syllable].
 * - Concrete readings scroll freely without auto-rollback and emit [ImeUiAction.BrowseSyllable]
 *   immediately on tap; tapping an already-highlighted reading toggles back to unfiltered (`""`).
 * - Active reading is highlighted with accent color, bold weight, and underline.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun Flypy14ReadingBar(
    state: ImeUiState,
    onAction: (ImeUiAction) -> Unit,
    browseEnabled: Boolean,
    isExpanded: Boolean,
    showNextSyllableButton: Boolean,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val accent = flypy14AccentColor()
    val choices = state.t9Syllables
    val locked = state.lockedSyllables
    val active = state.activeSyllable

    if (choices.isEmpty() && locked.isEmpty()) {
        if (isExpanded) {
            Box(modifier.padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
                Text(
                    text = state.preeditDisplay.ifBlank { state.flypyComposingCode },
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        return
    }

    val rowState = rememberLazyListState()
    val hasDivider = locked.isNotEmpty() && choices.isNotEmpty()
    val inputKey = state.inputSessionToken to CandidatePanelPolicy.baseCodeKey(state)
    var lastInputKey by remember { mutableStateOf<Pair<Int, String>?>(null) }
    val readingStartIndex = locked.size + if (hasDivider) 1 else 0
    val hasLockedAndChoices = locked.isNotEmpty() && choices.isNotEmpty()
    val targetReadingIndex = if (choices.isEmpty()) {
        null
    } else if (active.isEmpty()) {
        readingStartIndex
    } else {
        val choiceIndex = choices.indexOf(active)
        if (choiceIndex >= 0) readingStartIndex + choiceIndex else null
    }

    LaunchedEffect(inputKey, active) {
        val isNewInput = lastInputKey != null && lastInputKey != inputKey
        lastInputKey = inputKey
        if (isNewInput && !hasLockedAndChoices) {
            if (rowState.firstVisibleItemIndex != 0 || rowState.firstVisibleItemScrollOffset != 0) {
                rowState.scrollToItem(0)
            }
            if (active.isEmpty()) return@LaunchedEffect
        }
        val targetIndex = targetReadingIndex ?: return@LaunchedEffect
        if (rowState.layoutInfo.visibleItemsInfo.isEmpty() ||
            rowState.layoutInfo.viewportEndOffset <= rowState.layoutInfo.viewportStartOffset
        ) {
            snapshotFlow {
                val info = rowState.layoutInfo
                info.visibleItemsInfo.isNotEmpty() && info.viewportEndOffset > info.viewportStartOffset
            }.first { it }
        }
        val layoutInfo = rowState.layoutInfo
        if (targetIndex !in 0 until layoutInfo.totalItemsCount) return@LaunchedEffect
        val viewportStart = layoutInfo.viewportStartOffset
        val viewportEnd = layoutInfo.viewportEndOffset
        val viewportWidth = (viewportEnd - viewportStart).coerceAtLeast(0)
        if (viewportWidth <= 0) return@LaunchedEffect

        val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }
        if (itemInfo != null) {
            val itemStart = itemInfo.offset
            val itemEnd = itemInfo.offset + itemInfo.size
            if (itemStart >= viewportStart && itemEnd <= viewportEnd) {
                if (isNewInput && hasLockedAndChoices && active.isEmpty() &&
                    rowState.firstVisibleItemIndex >= readingStartIndex
                ) {
                    val slack = (viewportEnd - itemEnd).coerceAtLeast(0)
                    if (slack > 0) {
                        rowState.scrollBy(-slack.toFloat())
                    }
                }
                return@LaunchedEffect
            }
            if (itemStart < viewportStart) {
                rowState.scrollBy((itemStart - viewportStart).toFloat())
            } else if (itemEnd > viewportEnd) {
                if (itemInfo.size <= viewportWidth) {
                    rowState.scrollBy((itemEnd - viewportEnd).toFloat())
                } else {
                    rowState.scrollToItem(targetIndex)
                }
            }
        } else {
            rowState.scrollToItem(targetIndex)
            if (hasLockedAndChoices && targetIndex > 0) {
                val settledInfo = rowState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }
                if (settledInfo != null && settledInfo.size < viewportWidth) {
                    val revealLeftContext = (viewportEnd - settledInfo.offset - settledInfo.size).coerceAtLeast(0).toFloat()
                    if (revealLeftContext > 0f) {
                        rowState.scrollBy(-revealLeftContext)
                    }
                }
            }
        }
    }
    val splitChoices = remember(choices) {
        choices.map { option ->
            if (option.contains(' ')) {
                option.trim().split(' ').filter { it.isNotEmpty() }
            } else {
                emptyList()
            }
        }
    }
    val sharedComboSyllables = remember(splitChoices) {
        if (splitChoices.size <= 1 || splitChoices.any { it.size <= 1 }) {
            emptyMap()
        } else {
            val minLen = splitChoices.minOf { it.size }
            buildMap {
                for (index in 0 until minLen) {
                    val first = splitChoices[0][index]
                    if (splitChoices.all { it[index] == first }) {
                        put(index, first)
                    }
                }
            }
        }
    }

    val containerModifier = if (isExpanded) {
        modifier
    } else {
        modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .background(palette.keyboardCanvas)
            .padding(horizontal = 12.dp)
    }

    val prevReading = if (choices.isNotEmpty()) {
        CandidatePanelPolicy.adjacent(choices, active, dx = 1f, dy = 0f, threshold = 1f)
    } else {
        null
    }
    val nextReading = if (choices.isNotEmpty()) {
        CandidatePanelPolicy.adjacent(choices, active, dx = -1f, dy = 0f, threshold = 1f)
    } else {
        null
    }
    val readingCustomActions = buildList {
        if (prevReading != null) {
            add(
                CustomAccessibilityAction(label = "上一读音") {
                    onAction(ImeUiAction.BrowseSyllable(prevReading))
                    true
                }
            )
        }
        if (nextReading != null) {
            add(
                CustomAccessibilityAction(label = "下一读音") {
                    onAction(ImeUiAction.BrowseSyllable(nextReading))
                    true
                }
            )
        }
    }
    val currentReadingAnnouncement = if (choices.isNotEmpty()) {
        val currentLabel = formatFlypy14ReadingDisplayLabel(active)
        "当前读音：$currentLabel"
    } else {
        null
    }

    Row(
        modifier = containerModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (isExpanded) 4.dp else 6.dp)
    ) {
        LazyRow(
            state = rowState,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .drawWithContent {
                    drawContent()
                    val fadeWidthPx = 16.dp.toPx().coerceAtMost(size.width * 0.25f)
                    if (fadeWidthPx > 0f) {
                        val fadeColor = palette.keyboardCanvas
                        if (rowState.canScrollForward) {
                            val startX = size.width - fadeWidthPx
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(fadeColor.copy(alpha = 0f), fadeColor.copy(alpha = 0.88f)),
                                    startX = startX,
                                    endX = size.width
                                ),
                                topLeft = Offset(startX, 0f),
                                size = Size(fadeWidthPx, size.height)
                            )
                        }
                        if (rowState.canScrollBackward) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(fadeColor.copy(alpha = 0.88f), fadeColor.copy(alpha = 0f)),
                                    startX = 0f,
                                    endX = fadeWidthPx
                                ),
                                topLeft = Offset.Zero,
                                size = Size(fadeWidthPx, size.height)
                            )
                        }
                    }
                }
                .semantics {
                    if (currentReadingAnnouncement != null) {
                        contentDescription = currentReadingAnnouncement
                    }
                    if (readingCustomActions.isNotEmpty()) {
                        customActions = readingCustomActions
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isExpanded) 2.dp else 5.dp)
        ) {
            items(locked.size, key = { idx -> "locked_${idx}_${locked[idx]}" }) { idx ->
                val label = CandidatePanelPolicy.formatFlypy14ReadingLabel(locked[idx])
                Row(
                    modifier = Modifier
                        .height(if (isExpanded) 28.dp else 24.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(palette.capsuleSelectedBg)
                        .border(1.dp, TypeFreeEmerald.copy(alpha = 0.72f), RoundedCornerShape(7.dp))
                        .semantics { contentDescription = "解锁读音 $label" }
                        .clickable { onAction(ImeUiAction.UnlockFlypy14Syllable(idx)) }
                        .padding(horizontal = if (isExpanded) 8.dp else 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = label,
                        style = TextStyle(
                            color = accent,
                            fontSize = if (isExpanded) 13.5.sp else 13.sp,
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.Bold,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1
                    )
                    Text(
                        text = "×",
                        style = TextStyle(
                            color = accent.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Bold,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1
                    )
                }
            }

            if (hasDivider) {
                item(key = "locked_divider") {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .width(1.dp)
                            .height(16.dp)
                            .background(palette.keyBorder)
                    )
                }
            }

            if (choices.isNotEmpty()) {
                items(choices.size, key = { n -> "reading_${n}_${choices[n]}" }) { n ->
                    val rawValue = choices[n]
                    val isSelected = rawValue == active
                    val label = CandidatePanelPolicy.formatFlypy14ReadingLabel(rawValue)
                    val parts = splitChoices[n]
                    val isCombo = parts.size > 1
                    val emphasizeDiff = !isSelected &&
                        isCombo &&
                        sharedComboSyllables.isNotEmpty() &&
                        parts.indices.any { sharedComboSyllables[it] != parts[it] }
                    val fontSize = when {
                        isExpanded -> 15.sp
                        isCombo && label.length >= 9 -> 12.5.sp
                        else -> 13.5.sp
                    }
                    val displayText = buildAnnotatedString {
                        if (isCombo) {
                            parts.forEachIndexed { idx, part ->
                                if (idx > 0) {
                                    withStyle(
                                        SpanStyle(
                                            color = if (isSelected) {
                                                accent.copy(alpha = 0.65f)
                                            } else {
                                                palette.keyTextMuted.copy(alpha = 0.72f)
                                            },
                                            fontWeight = FontWeight.Normal
                                        )
                                    ) {
                                        append("·")
                                    }
                                }
                                val isShared = emphasizeDiff && sharedComboSyllables[idx] == part
                                withStyle(
                                    SpanStyle(
                                        color = when {
                                            isSelected -> accent
                                            isShared -> palette.keyTextPrimary.copy(alpha = 0.60f)
                                            else -> palette.keyTextPrimary
                                        },
                                        fontWeight = when {
                                            isSelected -> FontWeight.Bold
                                            emphasizeDiff && !isShared -> FontWeight.SemiBold
                                            isShared -> FontWeight.Normal
                                            else -> FontWeight.Medium
                                        }
                                    )
                                ) {
                                    append(part)
                                }
                            }
                        } else {
                            withStyle(
                                SpanStyle(
                                    color = if (isSelected) accent else palette.keyTextPrimary,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            ) {
                                append(label)
                            }
                        }
                    }
                    val chipShape = RoundedCornerShape(7.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .widthIn(min = if (isExpanded) 44.dp else 36.dp)
                            .semantics {
                                selected = isSelected
                                contentDescription = label
                            }
                            .clickable {
                                if (isSelected) {
                                    onAction(ImeUiAction.BrowseSyllable(""))
                                } else {
                                    onAction(ImeUiAction.BrowseSyllable(rawValue, pick = true))
                                }
                            }
                            .padding(horizontal = if (isExpanded) 2.dp else 1.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .height(if (isExpanded) 30.dp else 26.dp)
                                .clip(chipShape)
                                .background(
                                    if (isSelected) {
                                        accent.copy(alpha = 0.12f)
                                    } else {
                                        palette.keyCapBg.copy(alpha = 0.45f)
                                    }
                                )
                                .border(
                                    width = if (isSelected) 1.dp else 0.5.dp,
                                    color = if (isSelected) {
                                        accent.copy(alpha = 0.45f)
                                    } else {
                                        palette.keyBorder.copy(alpha = 0.45f)
                                    },
                                    shape = chipShape
                                )
                                .padding(horizontal = if (isExpanded) 9.dp else 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = displayText,
                                style = TextStyle(
                                    fontSize = fontSize,
                                    lineHeight = (fontSize.value + 2f).sp,
                                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                                ),
                                maxLines = 1,
                                softWrap = false
                            )
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 1.dp)
                                        .width(22.dp)
                                        .height(2.dp)
                                        .background(accent, RoundedCornerShape(1.dp))
                                )
                            }
                        }
                    }
                }
            } else if (!isExpanded && locked.isNotEmpty()) {
                item(key = "locked_reselect_hint") {
                    Text(
                        text = "点 × 解锁",
                        style = TextStyle(
                            color = palette.keyTextMuted,
                            fontSize = 11.5.sp,
                            lineHeight = 14.sp,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Transient 3-second "撤销清码" pill rendered inside the fixed top-bar slot (zero extra height,
 * zero key occlusion) when 14-key Xiaohe can undo a recent clear while not composing.
 */
@Composable
internal fun Flypy14UndoClearTopBarPill(
    isActiveQwertyGrid: Boolean,
    uiState: ImeUiState,
    onAction: (ImeUiAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val eligible = isActiveQwertyGrid &&
        uiState.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
        Flypy14Ux.BROWSE &&
        !uiState.isFlypyComposing &&
        uiState.canUndoFlypy14Clear

    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(eligible, uiState.inputSessionToken) {
        if (eligible) {
            visible = true
            delay(Flypy14GesturePolicy.UNDO_CLEAR_VISIBLE_MS)
            visible = false
        } else {
            visible = false
        }
    }

    if (!visible) return

    val palette = LocalTypeFreeKeyboardPalette.current
    val accent = flypy14AccentColor()
    val pillShape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .height(30.dp)
            .shadow(elevation = 2.dp, shape = pillShape, clip = false)
            .clip(pillShape)
            .background(palette.keyboardCanvas)
            .background(accent.copy(alpha = 0.14f))
            .border(1.dp, accent.copy(alpha = 0.72f), pillShape)
            .semantics { contentDescription = "撤销清码" }
            .clickable {
                visible = false
                onAction(ImeUiAction.UndoFlypy14Clear)
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "撤销清码",
            style = TextStyle(
                color = accent,
                fontSize = 12.5.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.Bold,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            ),
            maxLines = 1
        )
    }
}
