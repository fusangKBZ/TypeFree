package com.typefree.ime.ime.candidates

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.Flypy14Ux
import com.typefree.ime.ime.ImeUiAction
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardMetrics
import com.typefree.ime.ime.LocalKeyboardMetrics
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import com.typefree.ime.ime.engine.Flypy14Timing
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private val accent: Color
    @Composable get() = if (LocalTypeFreeKeyboardPalette.current.isDark) Color(0xFF70E3BF) else Color(0xFF007555)

private val FLYPY14_SYLLABLE_RAIL_WIDTH = 76.dp

/** Decide the axis once. A vertical drag belongs to the grid for the rest of that gesture. */
@Composable
private fun Modifier.switchReadings(
    options: List<String>, active: String, onSwitch: (String) -> Unit
): Modifier {
    if (options.isEmpty()) return this
    val latestOptions by rememberUpdatedState(options)
    val latestActive by rememberUpdatedState(active)
    val latestOnSwitch by rememberUpdatedState(onSwitch)
    return pointerInput(Unit) {
        val distance = 36.dp.toPx()
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val frozenOptions = latestOptions
            val frozenActive = latestActive
            var dragging = false
            var held = false
            var switched = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (change.id != first.id || change.isConsumed) break
                val delta = change.position - first.position
                if (!dragging) {
                    if (delta.getDistance() < viewConfiguration.touchSlop) {
                        if (!change.pressed) break
                        continue
                    }
                    // A busy first layout can deliver a drag as just down and up. Do not let the
                    // release become a tap, even for a delayed gesture or a diagonal cancellation.
                    if (abs(delta.x) <= abs(delta.y) * 1.4f) {
                        if (!change.pressed) change.consume()
                        break
                    }
                    held = change.pressed && change.uptimeMillis - first.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                    dragging = true
                }
                change.consume()
                if (!change.pressed) {
                    if (!held && !switched) {
                        switched = true
                        CandidatePanelPolicy.adjacent(frozenOptions, frozenActive, delta.x, delta.y, distance)?.let(latestOnSwitch)
                    }
                    break
                }
            }
        }
    }
}

@Composable
internal fun CandidateGridOverlay(
    state: ImeUiState,
    onAction: (ImeUiAction) -> Unit,
    @Suppress("UNUSED_PARAMETER") onSelectCandidate: (Int) -> Unit,
    onBackspace: () -> Unit,
    onClearCode: () -> Unit,
    onCollapse: () -> Unit,
    onRequestMoreCandidates: () -> Unit,
    scrollStore: CandidateGridScrollStore = rememberFlypy14GridScrollStore(state)
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val metrics = LocalKeyboardMetrics.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val isFlypy14 = state.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    val isFlypy14Chinese = isFlypy14 && state.isFlypyChineseMode
    val showLeftSyllableRail = isFlypy14Chinese && state.t9Syllables.isNotEmpty()
    val isFlypy14Browse = isFlypy14 && Flypy14Ux.BROWSE
    val useSharedReadingBar = isFlypy14 && !isFlypy14Chinese && (Flypy14Ux.BROWSE || Flypy14Ux.VISUAL)
    val baseCodeKey = CandidatePanelPolicy.baseCodeKey(state)
    scrollStore.syncInput(
        sessionToken = state.inputSessionToken,
        baseCode = baseCodeKey,
        isComposing = state.isFlypyComposing
    )

    val tallHeader = isFlypy14 && (
        state.t9Syllables.size > 1 ||
            state.lockedSyllables.isNotEmpty() ||
            (Flypy14Ux.BROWSE && (state.activeSyllable.isNotEmpty() || state.hasNextSyllable))
        )
    val overhang = if (tallHeader) KeyboardMetrics.PINYIN_OVERHANG_DP else KeyboardMetrics.FLOATING_PREEDIT_OVERHANG_DP

    var filter by remember(state.inputSessionToken, baseCodeKey, isFlypy14Browse) {
        mutableStateOf(if (isFlypy14Browse) scrollStore.lastFilter else CandidateFilter.ALL)
    }
    var prefix by remember(state.inputSessionToken, baseCodeKey, isFlypy14Browse) {
        mutableStateOf(if (isFlypy14Browse) scrollStore.lastStrokePrefix else "")
    }
    val applyFilterState: (Flypy14FilterState) -> Unit = { next ->
        filter = next.filter
        prefix = next.strokePrefix
        if (isFlypy14Browse) {
            scrollStore.updateFilterState(next.filter, next.strokePrefix)
        }
    }

    val browse by rememberUpdatedState<(String) -> Unit> { onAction(ImeUiAction.BrowseSyllable(it)) }
    val gridTouchGuard = remember { Flypy14CandidateTouchGuard() }
    val legacySwipe = Modifier.switchReadings(state.t9Syllables, state.activeSyllable) { browse(it) }
    val readingSwipe = if (isFlypy14Browse) {
        Modifier.flypy14ReadingSwipe(
            state = state,
            enabled = true,
            allowVerticalPassThrough = false
        ) { browse(it) }
    } else {
        legacySwipe
    }
    val touchGuardModifier = Modifier.flypy14CandidateTouchGuard(
        uiState = state,
        enabled = true,
        guard = gridTouchGuard,
        onFreeze = {
            if (isFlypy14 && state.isFlypyComposing && state.flypyCandidates.isNotEmpty()) {
                Flypy14Timing.touch()
            }
            onAction(ImeUiAction.FreezeCandidates)
        }
    )
    val gridSwipe = if (isFlypy14Browse) {
        touchGuardModifier.flypy14ReadingSwipe(
            state = state,
            enabled = true,
            allowVerticalPassThrough = true
        ) { browse(it) }
    } else {
        touchGuardModifier.then(legacySwipe)
    }

    val pageAlpha = remember { Animatable(1f) }
    val pageShiftX = remember { Animatable(0f) }
    var prevAnimCode by remember { mutableStateOf(baseCodeKey) }
    var prevAnimReading by remember { mutableStateOf(state.activeSyllable) }

    LaunchedEffect(baseCodeKey, state.activeSyllable, isFlypy14Browse) {
        val codeChanged = baseCodeKey != prevAnimCode
        val readingChanged = state.activeSyllable != prevAnimReading
        val direction = if (!codeChanged && readingChanged) {
            Flypy14GesturePolicy.pageTransitionDirection(
                options = state.t9Syllables,
                previousActive = prevAnimReading,
                currentActive = state.activeSyllable
            )
        } else {
            0
        }
        prevAnimCode = baseCodeKey
        prevAnimReading = state.activeSyllable

        if (!isFlypy14Browse || direction == 0 || Flypy14GesturePolicy.shouldReduceMotion(context)) {
            pageAlpha.snapTo(1f)
            pageShiftX.snapTo(0f)
            return@LaunchedEffect
        }

        val shiftPx = with(density) { Flypy14GesturePolicy.PAGE_TRANSITION_SHIFT_DP.dp.toPx() }
        pageAlpha.snapTo(0.25f)
        pageShiftX.snapTo(direction * shiftPx)
        val spec = tween<Float>(durationMillis = Flypy14GesturePolicy.PAGE_TRANSITION_DURATION_MS)
        coroutineScope {
            launch { pageAlpha.animateTo(1f, spec) }
            launch { pageShiftX.animateTo(0f, spec) }
        }
    }

    val handleSelectCandidate: (Int) -> Unit = { idx ->
        gridTouchGuard.pickCandidate(idx, state, onAction)
    }

    val clearLabel = if (isFlypy14 && (Flypy14Ux.VISUAL || Flypy14Ux.BROWSE)) "清码" else "清除"

    Column(
        Modifier
            .fillMaxWidth()
            .background(palette.keyboardCanvas)
            .navigationBarsPadding()
            .height(metrics.frameHeight + overhang.dp)
            .padding(bottom = metrics.liftHeight)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isFlypy14Chinese) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(start = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        state.preeditDisplay.ifBlank { state.flypyComposingCode },
                        color = accent,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else if (useSharedReadingBar) {
                Flypy14ReadingBar(
                    state = state,
                    onAction = onAction,
                    browseEnabled = isFlypy14Browse,
                    isExpanded = true,
                    showNextSyllableButton = false,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(readingSwipe)
                )
            } else {
                ReadingBar(state, onAction, Modifier.weight(1f).fillMaxHeight().then(readingSwipe))
            }
            if (!isFlypy14Chinese && state.hasNextSyllable) {
                PanelKey("下一音", accent) { onAction(ImeUiAction.BrowseSyllable(null)) }
            }
            PanelKey(clearLabel, palette.keyTextMuted, onClearCode)
            Box(Modifier.width(45.dp).fillMaxHeight().clickable(onClick = onBackspace), Alignment.Center) {
                Icon(TypeFreeIcons.Backspace, "退格", Modifier.size(21.dp), tint = palette.keyTextPrimary)
            }
        }
        val drawnTimingModifier = if (state.isFlypyComposing && state.flypyCandidates.isNotEmpty()) {
            Modifier.drawWithContent {
                drawContent()
                if (isFlypy14) {
                    Flypy14Timing.drawn(state.flypyCandidates)
                }
                RimeInputEngine.notifyUiFrameRendered(state.flypyComposingCode, state.flypyCandidates)
            }
        } else {
            Modifier
        }
        Row(
            Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (showLeftSyllableRail) {
                Flypy14SyllableRail(
                    syllables = state.t9Syllables,
                    activeSyllable = state.activeSyllable,
                    onSelectSyllable = { onAction(ImeUiAction.BrowseSyllable(it, pick = true)) },
                    modifier = Modifier
                        .width(FLYPY14_SYLLABLE_RAIL_WIDTH)
                        .fillMaxHeight()
                )
                Box(
                    Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(palette.keyBorder.copy(alpha = 0.7f))
                )
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(palette.keyCapBg)
                    .then(drawnTimingModifier)
                    .then(gridSwipe)
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = pageAlpha.value
                            translationX = pageShiftX.value
                        }
                ) {
                    // Recreate the grid and its item provider together. Replacing just the scroll state
                    // can leave Compose displaying the previous reading with the new native indices.
                    key(state.inputSessionToken, baseCodeKey, state.flypyComposingCode, state.activeSyllable, filter, prefix) {
                        CandidateBody(
                            state = state,
                            baseCodeKey = baseCodeKey,
                            isFlypy14 = isFlypy14,
                            filter = filter,
                            prefix = prefix,
                            persistScroll = isFlypy14Browse,
                            scrollStore = scrollStore,
                            onAction = onAction,
                            onSelect = handleSelectCandidate,
                            onUndoStroke = {
                                applyFilterState(
                                    Flypy14FilterPolicy.undoLastStroke(
                                        Flypy14FilterState(filter = filter, strokePrefix = prefix)
                                    )
                                )
                            },
                            onShowAll = {
                                applyFilterState(
                                    Flypy14FilterPolicy.showAll(
                                        Flypy14FilterState(filter = filter, strokePrefix = prefix)
                                    )
                                )
                            },
                            requestMore = onRequestMoreCandidates,
                            compactHorizontalPadding = showLeftSyllableRail
                        )
                    }
                }
            }
        }
        if (filter == CandidateFilter.STROKE) {
            StrokeKeys(prefix) { nextPrefix ->
                applyFilterState(
                    Flypy14FilterPolicy.updateStrokePrefix(
                        Flypy14FilterState(filter = filter, strokePrefix = prefix),
                        nextPrefix
                    )
                )
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CandidateFilter.entries.forEach { item ->
                val isActive = item == filter
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .semantics { selected = isActive }
                        .clickable {
                            applyFilterState(Flypy14FilterPolicy.selectFilter(item))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        item.label,
                        color = if (isActive) accent else palette.keyTextMuted,
                        fontSize = 15.sp,
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1
                    )
                    if (isActive) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 2.dp)
                                .width(24.dp)
                                .height(3.dp)
                                .background(accent, RoundedCornerShape(2.dp))
                        )
                    }
                }
            }
            Box(Modifier.width(1.dp).height(18.dp).background(palette.keyBorder))
            Box(Modifier.width(52.dp).fillMaxHeight().clickable(onClick = onCollapse), Alignment.Center) {
                Icon(TypeFreeIcons.KeyboardGrid, "返回键盘", Modifier.size(23.dp), tint = palette.keyTextPrimary)
            }
        }
    }
}

@Composable
private fun Flypy14SyllableRail(
    syllables: List<String>,
    activeSyllable: String,
    onSelectSyllable: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val activeIndex = remember(syllables, activeSyllable) {
        if (activeSyllable.isEmpty()) 0
        else syllables.indexOf(activeSyllable).coerceAtLeast(0)
    }

    LaunchedEffect(syllables, activeSyllable, activeIndex) {
        var info = listState.layoutInfo
        if (info.viewportSize.height <= 0) {
            withFrameNanos { }
            info = listState.layoutInfo
        }
        val item = info.visibleItemsInfo.firstOrNull { it.index == activeIndex }
        val edgeMarginPx = with(density) { 12.dp.roundToPx() }
        val topBound = info.viewportStartOffset + if (listState.canScrollBackward) edgeMarginPx else 0
        val bottomBound = info.viewportEndOffset - if (listState.canScrollForward) edgeMarginPx else 0
        val hidden = item == null ||
            item.offset < topBound ||
            item.offset + item.size > bottomBound
        if (hidden) {
            val offset = if (activeIndex == 0) 0 else -(info.viewportSize.height / 3)
            listState.scrollToItem(activeIndex, offset)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .background(palette.keyboardCanvas)
            .semantics { contentDescription = "拼音筛选列表" },
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        items(
            count = syllables.size,
            key = { n -> "rail_${n}_${syllables[n]}" }
        ) { n ->
            val rawValue = syllables[n]
            val isSelected = rawValue == activeSyllable
            val formatted = CandidatePanelPolicy.formatFlypy14ReadingLabel(rawValue)
            val syllableLines = formatted
                .split('·', ' ', '\'', '\u00B7')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf(formatted) }
            val maxLineLen = syllableLines.maxOfOrNull { it.length } ?: 0
            val fontSizeSp = when {
                syllableLines.size >= 3 -> 11f
                syllableLines.size == 2 -> if (maxLineLen <= 4) 12f else 11.5f
                else -> if (maxLineLen <= 4) 13f else 12f
            }
            val lineHeightSp = fontSizeSp + 2f
            val itemShape = RoundedCornerShape(8.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .clip(itemShape)
                    .background(
                        if (isSelected) {
                            accent.copy(alpha = if (palette.isDark) 0.20f else 0.14f)
                        } else {
                            Color.Transparent
                        }
                    )
                    .border(
                        width = 1.dp,
                        color = if (isSelected) {
                            accent.copy(alpha = if (palette.isDark) 0.48f else 0.34f)
                        } else {
                            Color.Transparent
                        },
                        shape = itemShape
                    )
                    .semantics(mergeDescendants = true) {
                        selected = isSelected
                        contentDescription = "读音 ${syllableLines.joinToString(" ")}"
                    }
                    .clickable(role = Role.Tab) {
                        onSelectSyllable(if (isSelected) "" else rawValue)
                    }
                    .padding(horizontal = 2.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(2.dp)
                            .height(16.dp)
                            .background(accent, RoundedCornerShape(1.dp))
                    )
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    syllableLines.forEach { part ->
                        Text(
                            text = part,
                            modifier = Modifier.fillMaxWidth(),
                            style = TextStyle(
                                color = if (isSelected) accent else palette.keyTextPrimary,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelKey(label: String, color: Color, click: () -> Unit) {
    Box(
        Modifier
            .fillMaxHeight()
            .widthIn(min = 46.dp)
            .clickable(onClick = click)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontSize = 14.sp, color = color, maxLines = 1)
    }
}

@Composable
private fun ReadingBar(state: ImeUiState, onAction: (ImeUiAction) -> Unit, modifier: Modifier) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val choices = state.t9Syllables
    val locked = state.lockedSyllables
    if (choices.isEmpty() && locked.isEmpty()) {
        Box(modifier.padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
            Text(
                state.preeditDisplay.ifBlank { state.flypyComposingCode },
                color = accent,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        return
    }
    val active = state.activeSyllable
    val row = rememberLazyListState()
    val pos = locked.size + choices.indexOf(active).coerceAtLeast(0)
    LaunchedEffect(locked, choices, active) {
        if (choices.isEmpty()) return@LaunchedEffect
        val info = row.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == pos }
        if (item == null || item.offset < 0 || item.offset + item.size > info.viewportEndOffset) {
            row.scrollToItem(pos, -info.viewportSize.width / 3)
        }
    }
    LazyRow(modifier, state = row, verticalAlignment = Alignment.CenterVertically) {
        items(locked.size) { n ->
            val unlock = state.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
            Box(
                Modifier
                    .fillMaxHeight()
                    .clickable(enabled = unlock) {
                        onAction(ImeUiAction.UnlockFlypy14Syllable(n))
                    }
                    .padding(horizontal = 7.dp),
                Alignment.Center
            ) {
                Text(locked[n] + if (unlock) " ×" else "", fontSize = 14.sp, color = accent)
            }
        }
        if (choices.isNotEmpty()) items(choices.size) { n ->
            val value = choices[n]
            val selectedPage = value == active
            val label = Flypy14KeyHelper.formatSyllableOptionLabel(value)
            Box(
                Modifier
                    .fillMaxHeight()
                    .widthIn(min = 46.dp)
                    .semantics { selected = selectedPage }
                    .clickable {
                        if (selectedPage) {
                            onAction(ImeUiAction.BrowseSyllable(""))
                        } else {
                            onAction(ImeUiAction.BrowseSyllable(value, pick = true))
                        }
                    }
                    .padding(horizontal = 2.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label,
                    Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selectedPage) accent.copy(alpha = 0.12f) else Color.Transparent)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    color = if (selectedPage) accent else palette.keyTextPrimary,
                    fontSize = 15.sp,
                    fontWeight = if (selectedPage) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun StrokeKeys(prefix: String, update: (String) -> Unit) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val symbols = "一丨丿丶乛"
    Row(
        Modifier
            .fillMaxWidth()
            .height(42.dp)
            .background(palette.keyCapBg)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            prefix.takeLast(4).map { symbols[it - '1'] }.joinToString("").ifEmpty { "首笔" },
            modifier = Modifier.width(68.dp),
            maxLines = 1,
            color = accent,
            fontSize = 14.sp
        )
        symbols.forEachIndexed { n, s ->
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable {
                        if (prefix.length < 32) update(prefix + (n + 1))
                    },
                Alignment.Center
            ) {
                Text(s.toString(), fontSize = 20.sp, color = palette.keyTextPrimary)
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight().clickable { update(prefix.dropLast(1)) }, Alignment.Center) {
            Icon(TypeFreeIcons.Backspace, "撤销一笔", Modifier.size(20.dp), tint = palette.keyTextMuted)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CandidateBody(
    state: ImeUiState,
    baseCodeKey: String,
    isFlypy14: Boolean,
    filter: CandidateFilter,
    prefix: String,
    persistScroll: Boolean,
    scrollStore: CandidateGridScrollStore,
    onAction: (ImeUiAction) -> Unit,
    onSelect: (Int) -> Unit,
    onUndoStroke: () -> Unit,
    onShowAll: () -> Unit,
    requestMore: () -> Unit,
    compactHorizontalPadding: Boolean = false
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val candidates = state.flypyCandidates
    val strokes by StrokeIndex.entries.collectAsState()
    val visible = remember(candidates, filter, prefix, strokes) { filter.indices(candidates, prefix, strokes) }
    val scrollKey = remember(state.inputSessionToken, baseCodeKey, state.activeSyllable, filter, prefix) {
        CandidateGridScrollKey(
            sessionToken = state.inputSessionToken,
            baseCode = baseCodeKey,
            reading = state.activeSyllable,
            filter = filter,
            strokePrefix = prefix
        )
    }
    val pageKey = remember(state.inputSessionToken, baseCodeKey, state.flypyComposingCode, state.activeSyllable, filter, prefix) {
        Flypy14EmptyPageKey(
            sessionToken = state.inputSessionToken,
            baseCodeKey = baseCodeKey,
            composingCode = state.flypyComposingCode,
            activeSyllable = state.activeSyllable,
            filter = filter,
            strokePrefix = prefix
        )
    }
    var emptyLoadState by remember(pageKey) {
        mutableStateOf(Flypy14EmptyLoadState(pageKey = pageKey))
    }
    val restoredPos = remember(scrollKey, persistScroll) {
        if (persistScroll) {
            scrollStore.resolve(scrollKey, visible.size) { index ->
                visible.getOrNull(index)?.let { candidates.getOrNull(it)?.text }
            }
        } else {
            CandidateGridScrollPosition()
        }
    }
    val grid = rememberLazyGridState(
        initialFirstVisibleItemIndex = restoredPos.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = restoredPos.firstVisibleItemScrollOffset
    )
    val latestCandidates by rememberUpdatedState(candidates)
    val latestVisible by rememberUpdatedState(visible)
    val latestHasMore by rememberUpdatedState(state.hasMoreCandidates)
    val latestRequestMore by rememberUpdatedState(requestMore)

    LaunchedEffect(grid, scrollKey, persistScroll) {
        if (!persistScroll) return@LaunchedEffect
        snapshotFlow {
            val currentVisible = latestVisible
            if (currentVisible.isEmpty()) {
                null
            } else {
                val index = grid.firstVisibleItemIndex
                val offset = grid.firstVisibleItemScrollOffset
                val anchor = currentVisible.getOrNull(index)
                    ?.let { latestCandidates.getOrNull(it)?.text }
                CandidateGridScrollPosition(
                    firstVisibleItemIndex = index,
                    firstVisibleItemScrollOffset = offset,
                    anchorText = anchor
                )
            }
        }.collect { pos ->
            if (pos != null && pos.anchorText != null) {
                scrollStore.save(scrollKey, pos)
            }
        }
    }

    val nearEnd by remember(grid) {
        derivedStateOf {
            val info = grid.layoutInfo
            info.totalItemsCount == 0 || (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 5
        }
    }

    LaunchedEffect(isFlypy14, pageKey, visible.size, candidates.size, state.hasMoreCandidates) {
        if (!isFlypy14) return@LaunchedEffect
        val next = Flypy14FilterPolicy.syncEmptyLoadState(
            current = emptyLoadState,
            pageKey = pageKey,
            visibleCount = visible.size,
            candidateCount = candidates.size,
            hasMoreCandidates = state.hasMoreCandidates
        )
        if (next != emptyLoadState) {
            emptyLoadState = next
        }
    }

    LaunchedEffect(
        isFlypy14,
        pageKey,
        emptyLoadState.requestToken,
        emptyLoadState.phase == Flypy14EmptyLoadPhase.LOADING
    ) {
        if (!isFlypy14) return@LaunchedEffect
        val snapshot = emptyLoadState
        if (snapshot.pageKey != pageKey ||
            snapshot.phase != Flypy14EmptyLoadPhase.LOADING ||
            snapshot.requestToken <= 0
        ) {
            return@LaunchedEffect
        }
        withFrameNanos { }
        if (latestVisible.isNotEmpty() || !latestHasMore) return@LaunchedEffect
        latestRequestMore()
        delay(Flypy14FilterPolicy.STALL_TIMEOUT_MS)
        emptyLoadState = Flypy14FilterPolicy.onLoadTimeout(
            current = emptyLoadState,
            expectedPageKey = pageKey,
            expectedToken = snapshot.requestToken
        )
    }

    LaunchedEffect(state.hasMoreCandidates, nearEnd, candidates.size, filter, prefix, state.flypyComposingCode, isFlypy14) {
        val shouldTrigger = if (isFlypy14) {
            visible.isNotEmpty() && nearEnd
        } else {
            visible.isEmpty() || nearEnd
        }
        if (state.hasMoreCandidates && shouldTrigger) {
            withFrameNanos { }
            val stillShouldTrigger = if (isFlypy14) {
                latestVisible.isNotEmpty() && nearEnd
            } else {
                latestVisible.isEmpty() || nearEnd
            }
            if (stillShouldTrigger) latestRequestMore()
        }
    }

    if (visible.isEmpty()) {
        if (isFlypy14) {
            val emptySpec = Flypy14FilterPolicy.resolveEmptyState(
                filter = filter,
                strokePrefix = prefix,
                hasMoreCandidates = state.hasMoreCandidates,
                loadState = emptyLoadState
            )
            Flypy14EmptyState(
                spec = emptySpec,
                onUndoStroke = onUndoStroke,
                onShowAll = onShowAll,
                onRetry = {
                    emptyLoadState = Flypy14FilterPolicy.requestManualRetry(
                        current = emptyLoadState,
                        pageKey = pageKey,
                        visibleCount = visible.size,
                        candidateCount = candidates.size,
                        hasMoreCandidates = state.hasMoreCandidates
                    )
                }
            )
        } else {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(
                    if (state.hasMoreCandidates) "继续查找…" else "没有匹配项",
                    Modifier.clickable(enabled = state.hasMoreCandidates, onClick = requestMore),
                    color = palette.keyTextMuted,
                    fontSize = 14.sp
                )
            }
        }
        return
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .padding(horizontal = if (compactHorizontalPadding) 4.dp else 8.dp)
    ) {
        val density = LocalDensity.current
        val scale = density.fontScale
        val units = 2 * CandidatePanelPolicy.columns(maxWidth.value, scale)
        val unitDp = maxWidth.value / units
        val rows = CandidatePanelPolicy.rows(maxHeight.value, scale)
        val rowHeight = with(density) { (constraints.maxHeight / rows).toDp() }
        LazyVerticalGrid(columns = GridCells.Fixed(units), state = grid, modifier = Modifier.fillMaxSize()) {
            items(visible.size, key = { visible[it] }, span = { n ->
                val candidate = candidates[visible[n]]
                val label = candidate.displayText.ifEmpty { candidate.text }
                GridItemSpan(CandidatePanelPolicy.span(label, unitDp, scale, units))
            }) { n ->
                val idx = visible[n]
                val candidate = candidates[idx]
                val text = candidate.text
                val label = candidate.displayText.ifEmpty { text }.replace('\n', '↵')
                val first = Flypy14FilterPolicy.isPrimaryCandidate(idx)
                var menu by remember(idx, text) { mutableStateOf(false) }
                val canEdit = state.codetableEnhancerActive && text.isNotBlank() && !text.startsWith("[")
                val hint = if (state.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY &&
                    text.length > 4 && candidate.codeHint.isNotEmpty()
                ) " 〔" + candidate.codeHint + "〕" else ""
                val fullDisplay = label + hint
                val textSpec = CandidatePanelPolicy.expandedTextStyle(
                    text = fullDisplay,
                    rowWidthDp = maxWidth.value,
                    rowHeightDp = rowHeight.value,
                    scale = scale
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(rowHeight)
                        .drawBehind {
                            drawLine(
                                palette.keyBorder.copy(alpha = 0.6f),
                                Offset(0f, size.height - 1),
                                Offset(size.width, size.height - 1),
                                1f
                            )
                        }
                        .semantics(mergeDescendants = true) {
                            contentDescription = fullDisplay
                        }
                        .combinedClickable(
                            onClick = { onSelect(idx) },
                            onLongClick = if (canEdit) ({ menu = true }) else null
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        fullDisplay,
                        Modifier
                            .padding(horizontal = 2.dp, vertical = if (textSpec.maxLines > 1) 1.dp else 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (first) accent.copy(alpha = 0.12f) else Color.Transparent)
                            .padding(horizontal = 5.dp, vertical = if (textSpec.maxLines > 1) 1.dp else 2.dp),
                        style = TextStyle(
                            fontSize = textSpec.fontSizeSp.sp,
                            lineHeight = textSpec.lineHeightSp.sp,
                            fontWeight = if (first) FontWeight.Bold else FontWeight.Normal,
                            color = if (first) accent else palette.keyTextPrimary,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = textSpec.maxLines,
                        overflow = TextOverflow.Ellipsis
                    )
                    CandidateActionDropdownMenu(
                        menu,
                        text in state.pinnedWordsForCurrentCode,
                        { menu = false },
                        { onAction(ImeUiAction.PinCandidate(text)) },
                        { onAction(ImeUiAction.UnpinCandidate(text)) },
                        { onAction(ImeUiAction.BlockCandidate(text)) }
                    )
                }
            }
        }
    }
}

@Composable
private fun Flypy14EmptyState(
    spec: Flypy14EmptyStateSpec,
    onUndoStroke: () -> Unit,
    onShowAll: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .semantics { contentDescription = spec.semanticsDescription }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        val superCompact = maxHeight < 68.dp
        val compact = maxHeight < 112.dp
        val titleColor = if (spec.isLoading) palette.keyTextMuted else palette.keyTextPrimary

        if (superCompact) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = spec.title,
                    color = titleColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (spec.actions.isNotEmpty()) {
                    Flypy14EmptyActionRow(
                        actions = spec.actions,
                        compact = true,
                        onUndoStroke = onUndoStroke,
                        onShowAll = onShowAll,
                        onRetry = onRetry
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
            ) {
                Text(
                    text = spec.title,
                    color = titleColor,
                    fontSize = if (compact) 13.sp else 14.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!compact && spec.subtitle != null) {
                    Text(
                        text = spec.subtitle,
                        color = palette.keyTextMuted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (spec.actions.isNotEmpty()) {
                    Flypy14EmptyActionRow(
                        actions = spec.actions,
                        compact = compact,
                        onUndoStroke = onUndoStroke,
                        onShowAll = onShowAll,
                        onRetry = onRetry
                    )
                }
            }
        }
    }
}

@Composable
private fun Flypy14EmptyActionRow(
    actions: List<Flypy14EmptyActionSpec>,
    compact: Boolean,
    onUndoStroke: () -> Unit,
    onShowAll: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val shape = RoundedCornerShape(10.dp)
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        actions.forEach { action ->
            val bgColor = if (action.isPrimary) {
                accent.copy(alpha = if (palette.isDark) 0.18f else 0.12f)
            } else {
                palette.keyboardCanvas
            }
            val borderColor = if (action.isPrimary) {
                accent.copy(alpha = if (palette.isDark) 0.42f else 0.30f)
            } else {
                palette.keyBorder
            }
            val textColor = if (action.isPrimary) accent else palette.keyTextPrimary
            val onClick = when (action.type) {
                Flypy14EmptyActionType.UNDO_STROKE -> onUndoStroke
                Flypy14EmptyActionType.SHOW_ALL -> onShowAll
                Flypy14EmptyActionType.RETRY_LOAD -> onRetry
            }
            Box(
                modifier = Modifier
                    .heightIn(min = if (compact) 30.dp else 34.dp)
                    .clip(shape)
                    .background(bgColor)
                    .border(1.dp, borderColor, shape)
                    .semantics { contentDescription = action.contentDescription }
                    .clickable(role = Role.Button, onClick = onClick)
                    .padding(
                        horizontal = if (compact) 11.dp else 14.dp,
                        vertical = if (compact) 4.dp else 6.dp
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = action.label,
                    color = textColor,
                    fontSize = if (compact) 13.sp else 13.5.sp,
                    fontWeight = if (action.isPrimary) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}
