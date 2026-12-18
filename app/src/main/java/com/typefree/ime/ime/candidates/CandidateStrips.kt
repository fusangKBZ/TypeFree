package com.typefree.ime.ime.candidates

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.data.InputScheme
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.Flypy14Ux
import com.typefree.ime.ime.ImeLogic
import com.typefree.ime.ime.LocalKeyboardMetrics
import com.typefree.ime.ime.chrome.TopBarAskAiPill
import com.typefree.ime.ime.chrome.TopBarToolPanelButton
import com.typefree.ime.ime.chrome.TopBarVoicePenPill
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import com.typefree.ime.ime.engine.Flypy14Timing
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import com.typefree.ime.ui.theme.TypeFreeEmerald
import com.typefree.ime.ui.theme.TypeFreeRose
import kotlin.math.ceil

/**
 * Shared pointer-down snapshot validator for candidate strips across ALL schemes (14-key,
 * 26-key Flypy, Full Pinyin, T9) and the post-commit prediction strip (ADR-009).
 * Captures the composing/candidate snapshot on pointer-down so a release after an async reorder
 * or composition change never commits a different candidate than the one under the user's finger.
 */
internal class StripTouchSnapshotGuard {
    data class Snapshot(
        val composingCode: String,
        val preeditDisplay: String,
        val activeSyllable: String,
        val candidateTexts: List<String>
    )

    private var downSnapshot: Snapshot? = null

    fun onPointerDown(
        composingCode: String,
        preeditDisplay: String,
        activeSyllable: String,
        candidates: List<FlypyCandidate>
    ) {
        downSnapshot = Snapshot(
            composingCode = composingCode,
            preeditDisplay = preeditDisplay,
            activeSyllable = activeSyllable,
            candidateTexts = candidates.map { it.text }
        )
    }

    fun clear() {
        downSnapshot = null
    }

    fun shouldAcceptClick(
        index: Int,
        clickedText: String,
        currentComposingCode: String,
        currentPreeditDisplay: String,
        currentActiveSyllable: String,
        currentCandidates: List<FlypyCandidate>
    ): Boolean {
        val snap = downSnapshot
        downSnapshot = null
        if (index < 0 || clickedText.isEmpty()) return false
        if (currentCandidates.getOrNull(index)?.text != clickedText) return false
        if (snap == null) return true // Accessibility activation without preceding pointer-down
        if (snap.composingCode != currentComposingCode ||
            snap.preeditDisplay != currentPreeditDisplay ||
            snap.activeSyllable != currentActiveSyllable
        ) {
            return false
        }
        return snap.candidateTexts.getOrNull(index) == clickedText
    }
}

/**
 * 34.dp Prediction & AI Completion Strip reusing the Top Bar slot:
 * `[28.dp Expand Button ⊞] [Scrollable L1/L2 Prediction Chips...] [✦ AI Completion Chip (<=12 chars)] [×]`
 */
@Composable
fun PredictionCandidateBar(
    isToolPanelOpen: Boolean,
    predictions: List<FlypyCandidate>,
    aiCompletion: String?,
    onToggleToolPanel: () -> Unit,
    onSelectPrediction: (Int) -> Unit,
    onSelectAiCompletion: (String) -> Unit,
    onDismiss: () -> Unit,
    passiveMathResult: String? = null,
    onSelectPassiveMath: ((String) -> Unit)? = null,
    phraseSuggestionLabel: String? = null,
    onAcceptPhraseSuggestion: (() -> Unit)? = null,
    onDismissPhraseSuggestion: (() -> Unit)? = null,
    englishSuggestions: List<String> = emptyList(),
    onSelectEnglishSuggestion: ((String) -> Unit)? = null,
    showAskAiPill: Boolean = false,
    isAskAiFollowUp: Boolean = false,
    onOpenAskAiCard: () -> Unit = {},
    showHelpWritePill: Boolean = false,
    onOpenHelpMeWrite: () -> Unit = {},
    onFreezePredictions: () -> Unit = { PredictionCoordinator.notifyStripTouched() }
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val metrics = LocalKeyboardMetrics.current
    val scrollState = rememberScrollState()
    val emeraldAccentText = if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
    val predictionTouchGuard = remember { StripTouchSnapshotGuard() }
    val currentPredictions by rememberUpdatedState(predictions)
    val currentOnFreezePredictions by rememberUpdatedState(onFreezePredictions)
    val predictionTouchModifier = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            predictionTouchGuard.onPointerDown(
                composingCode = "",
                preeditDisplay = "",
                activeSyllable = "",
                candidates = currentPredictions
            )
            if (currentPredictions.isNotEmpty()) {
                currentOnFreezePredictions()
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.topBarHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Stationary 34.dp Settings Gear Button (identical position to TypeFreeTopBar)
        TopBarToolPanelButton(
            isOpen = isToolPanelOpen,
            onClick = onToggleToolPanel
        )

        // 2. Scrollable Passive Math / L2 Phrase / EN Suggestions / L1-L2 Prediction Chips
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(predictionTouchModifier)
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val cleanMath = passiveMathResult?.trim().orEmpty()
            if (cleanMath.isNotEmpty()) {
                val mathDisplay = if (cleanMath.startsWith("=")) cleanMath else "= $cleanMath"
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f))
                        .border(1.dp, TypeFreeEmerald.copy(alpha = 0.72f), RoundedCornerShape(9.dp))
                        .clickable { onSelectPassiveMath?.invoke(cleanMath) }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = mathDisplay,
                        color = emeraldAccentText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
            }

            val cleanPhraseLabel = phraseSuggestionLabel?.trim().orEmpty()
            if (cleanPhraseLabel.isNotEmpty()) {
                val displayPhrase = if (
                    cleanPhraseLabel.startsWith("+") ||
                    cleanPhraseLabel.startsWith("录入")
                ) {
                    cleanPhraseLabel
                } else {
                    "+ 录入: $cleanPhraseLabel"
                }
                Row(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.capsuleSelectedBg)
                        .border(1.dp, TypeFreeEmerald.copy(alpha = 0.72f), RoundedCornerShape(9.dp))
                        .padding(start = 10.dp, end = if (onDismissPhraseSuggestion != null) 4.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = displayPhrase,
                        color = emeraldAccentText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.clickable { onAcceptPhraseSuggestion?.invoke() }
                    )
                    if (onDismissPhraseSuggestion != null) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(palette.keyCapSecondaryBg.copy(alpha = 0.72f))
                                .clickable(onClick = onDismissPhraseSuggestion),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "×",
                                color = palette.keyTextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            englishSuggestions.forEach { word ->
                if (word.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.keyCapBg)
                            .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
                            .clickable { onSelectEnglishSuggestion?.invoke(word) }
                            .padding(horizontal = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = word,
                            color = palette.keyTextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            }

            predictions.forEachIndexed { idx, cand ->
                val isFirstPrediction = idx == 0
                val visualText = if (cand.text.length > 16 || cand.text.contains('\n')) {
                    cand.text.replace('\n', '↵').take(16) + "…"
                } else {
                    cand.text
                }
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (isFirstPrediction) palette.capsuleSelectedBg else palette.keyCapBg)
                        .border(
                            width = 1.dp,
                            color = if (isFirstPrediction) TypeFreeEmerald.copy(alpha = 0.45f) else palette.keyBorder,
                            shape = RoundedCornerShape(9.dp)
                        )
                        .clickable {
                            if (predictionTouchGuard.shouldAcceptClick(
                                    index = idx,
                                    clickedText = cand.text,
                                    currentComposingCode = "",
                                    currentPreeditDisplay = "",
                                    currentActiveSyllable = "",
                                    currentCandidates = currentPredictions
                                )
                            ) {
                                onSelectPrediction(idx)
                            }
                        }
                        .padding(horizontal = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = visualText,
                        color = palette.keyTextPrimary,
                        fontSize = 15.sp,
                        fontWeight = if (isFirstPrediction) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }

        // 3. Pinned Right-Side L3 AI Completion Chip (TypeFreeEmerald border + `✦` prefix + max 12 chars)
        val cleanAiText = aiCompletion?.trim().orEmpty()
        if (cleanAiText.isNotEmpty()) {
            val singleLineAi = cleanAiText.replace('\n', '↵')
            val truncatedAi = if (singleLineAi.length > 12) {
                singleLineAi.take(12) + "…"
            } else {
                singleLineAi
            }
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f))
                    .border(1.dp, TypeFreeEmerald.copy(alpha = 0.72f), RoundedCornerShape(9.dp))
                    .clickable { onSelectAiCompletion(cleanAiText) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "✦ $truncatedAi",
                    color = if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        if (showAskAiPill) {
            TopBarAskAiPill(onClick = onOpenAskAiCard, isFollowUp = isAskAiFollowUp)
        }
        if (showHelpWritePill) {
            TopBarVoicePenPill(
                label = tr("帮写", "Write", "幫寫"),
                isHighlighted = false,
                onClick = onOpenHelpMeWrite
            )
        }

        // 4. Dismiss Predictions (`×`)
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(palette.keyCapSecondaryBg)
                .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
            .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = TypeFreeIcons.Close,
                contentDescription = "关闭联想词",
                tint = palette.keyTextMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * Lightweight Floating Preedit Capsule rendered in the `28.dp` transparent overhang right above
 * the keyboard's `1.dp` top divider (zero host viewport resize via `contentTopInsets`):
 * - Displays segmented pinyin / Flypy code (`yz`, `wo'men'ming'tian`) in a crisp `22.dp` elevated pill
 *   floating `4.dp` above the keyboard top edge.
 * - Frees the `34.dp` top bar slot inside the keyboard for a spacious, uncramped single-row candidate strip
 *   while keeping Candidate #1 permanently riveted at `X = 12.dp` (`0px` horizontal shift).
 */
@Composable
fun FloatingPreeditCapsule(
    composingCode: String,
    preeditDisplay: String = composingCode,
    inputScheme: InputScheme = InputScheme.RIME_PINYIN
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val displayPreedit = remember(preeditDisplay, composingCode, inputScheme) {
        ImeLogic.formatPreeditDisplay(
            preedit = preeditDisplay,
            rawCode = composingCode,
            scheme = inputScheme,
            maxVisibleChars = 38
        )
    }
    if (displayPreedit.isBlank()) return

    val pillShape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .height(22.dp)
            .shadow(elevation = 2.dp, shape = pillShape, clip = false)
            .clip(pillShape)
            .background(palette.keyCapBg)
            .border(1.dp, palette.keyBorder, pillShape)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = displayPreedit,
            style = TextStyle(
                color = palette.keyTextPrimary,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = if (inputScheme.usesRime) FontFamily.Default else FontFamily.Monospace,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            ),
            maxLines = 1,
            overflow = TextOverflow.Clip
        )
        Box(
            modifier = Modifier
                .width(1.5.dp)
                .height(11.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(TypeFreeEmerald)
        )
    }
}

/**
 * Dedicated top-row Pinyin selector bar above the 1.dp keyboard divider for 14-key Xiaohe:
 * displays locked syllables (`[zhong ×]` clickable to unlock/re-pick) + remaining syllable options
 * (`guo`, `huo`, `luo`...) across the full width so the main candidate row below is 100% words.
 */
@Composable
fun Flypy14PinyinOverhangBar(
    lockedSyllables: List<String>,
    syllableOptions: List<String>,
    onSelectSyllable: (String) -> Unit,
    onUnlockSyllable: (Int) -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val emeraldText = if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
    val rowScroll = rememberScrollState()
    LaunchedEffect(lockedSyllables, syllableOptions) {
        rowScroll.scrollTo(0)
    }

    val barShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .shadow(elevation = 2.dp, shape = barShape, clip = false)
            .clip(barShape)
            .background(palette.keyboardCanvas)
            .border(1.dp, palette.keyBorder, barShape)
            .horizontalScroll(rowScroll)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        lockedSyllables.forEachIndexed { idx, syl ->
            Row(
                modifier = Modifier
                    .height(24.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(palette.capsuleSelectedBg)
                    .border(1.dp, TypeFreeEmerald.copy(alpha = 0.78f), RoundedCornerShape(7.dp))
                    .clickable { onUnlockSyllable(idx) }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = syl,
                    style = TextStyle(
                        color = emeraldText,
                        fontSize = 13.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    maxLines = 1
                )
                Text(
                    text = "×",
                    style = TextStyle(
                        color = emeraldText.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    maxLines = 1
                )
            }
        }

        if (lockedSyllables.isNotEmpty() && syllableOptions.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(16.dp)
                    .background(palette.keyBorder)
            )
        }

        val hasLeadCombo = syllableOptions.size > 1 && syllableOptions.first().contains(' ')

        syllableOptions.forEachIndexed { idx, syl ->
            if (hasLeadCombo && idx == 1) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(14.dp)
                        .background(palette.keyBorder.copy(alpha = 0.85f))
                )
            }
            val isCombo = syl.contains(' ')
            val isLead = lockedSyllables.isEmpty() && idx == 0
            val displayLabel = Flypy14KeyHelper.formatSyllableOptionLabel(syl)
            Box(
                modifier = Modifier
                    .height(24.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (isLead) palette.capsuleSelectedBg else palette.keyCapBg)
                    .border(
                        width = 1.dp,
                        color = if (isLead) TypeFreeEmerald.copy(alpha = 0.45f) else palette.keyBorder,
                        shape = RoundedCornerShape(7.dp)
                    )
                    .clickable { onSelectSyllable(syl) }
                    .padding(horizontal = if (isCombo) 9.dp else 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = displayLabel,
                    style = TextStyle(
                        color = if (isLead) emeraldText else palette.keyTextPrimary,
                        fontSize = if (isCombo && displayLabel.length >= 9) 12.5.sp else 13.5.sp,
                        lineHeight = 15.sp,
                        fontWeight = if (isLead) FontWeight.Bold else FontWeight.SemiBold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    maxLines = 1
                )
            }
        }

        if (syllableOptions.isEmpty() && lockedSyllables.isNotEmpty()) {
            Text(
                text = "点击拼音可重选",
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

/**
 * Spacious single-row `34.dp` Candidate Strip inside the constant `42.dp` top chrome slot
 * (paired with [FloatingPreeditCapsule] floating above the keyboard top edge):
 * - 1st candidate riveted at `X = 12.dp` (never pushed right by long pinyin),
 * - Comfortable `29.dp` pill height with generous vertical breathing room,
 * - Followed by scrollable 2..N candidates, right-side `[▾]` expand sheet button and `[×]` clear button.
 */
@Composable
fun CandidateStrip(
    composingCode: String,
    preeditDisplay: String = composingCode,
    inputScheme: InputScheme = InputScheme.RIME_PINYIN,
    candidates: List<FlypyCandidate>,
    hasMoreCandidates: Boolean = false,
    isSheetExpanded: Boolean,
    onSelectCandidate: (Int) -> Unit,
    onToggleSheet: () -> Unit,
    onClearCode: () -> Unit,
    onRequestMoreCandidates: () -> Unit = {},
    codetableEnhancerActive: Boolean = false,
    pinnedWordsForCurrentCode: Set<String> = emptySet(),
    onPinCandidate: (String) -> Unit = {},
    onUnpinCandidate: (String) -> Unit = {},
    onBlockCandidate: (String) -> Unit = {},
    isOrqDateActive: Boolean = false,
    orqDateOffsetDays: Int = 0,
    onStepOrqDate: ((Int) -> Unit)? = null,
    syllableFilterOptions: List<String> = emptyList(),
    activeSyllable: String = "",
    onStartBrowsing: () -> Unit = {},
    onSelectSyllable: (String) -> Unit = {}
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val metrics = LocalKeyboardMetrics.current
    val listState = rememberLazyListState()
    var expandedMenuIndex by remember { mutableStateOf<Int?>(null) }
    val currentOnStartBrowsing by rememberUpdatedState(onStartBrowsing)
    val stripTouchGuard = remember { StripTouchSnapshotGuard() }
    val currentComposingCode by rememberUpdatedState(composingCode)
    val currentPreeditDisplay by rememberUpdatedState(preeditDisplay)
    val currentActiveSyllable by rememberUpdatedState(activeSyllable)
    val currentCandidatesAll by rememberUpdatedState(candidates)
    val selectCandidateSafely: (Int, String) -> Unit = { idx, clickedText ->
        if (stripTouchGuard.shouldAcceptClick(
                index = idx,
                clickedText = clickedText,
                currentComposingCode = currentComposingCode,
                currentPreeditDisplay = currentPreeditDisplay,
                currentActiveSyllable = currentActiveSyllable,
                currentCandidates = currentCandidatesAll
            )
        ) {
            onSelectCandidate(idx)
        }
    }
    val tailCandidates = remember(candidates) {
        if (candidates.size > 1) candidates.subList(1, candidates.size) else emptyList()
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) currentOnStartBrowsing()
    }
    LaunchedEffect(composingCode, preeditDisplay, activeSyllable) {
        expandedMenuIndex = null
        if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
            listState.scrollToItem(0)
        }
    }

    val nearEnd by remember(hasMoreCandidates) {
        derivedStateOf {
            if (!hasMoreCandidates) false
            else {
                val layout = listState.layoutInfo
                val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                layout.totalItemsCount > 0 && lastVisible >= layout.totalItemsCount - 3
            }
        }
    }
    LaunchedEffect(nearEnd, candidates.size) {
        if (nearEnd) {
            onRequestMoreCandidates()
        }
    }

    if (inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer(cacheSize = 64)
        val alwaysShowExpand = candidates.size > 2 || hasMoreCandidates || syllableFilterOptions.size > 1
        val useFlatVisual = Flypy14Ux.VISUAL
        val useTouchBrowse = Flypy14Ux.BROWSE
        val isComposing14 = composingCode.isNotEmpty() || preeditDisplay.isNotEmpty()
        val currentIsComposing14 by rememberUpdatedState(isComposing14)
        val currentCandidates by rememberUpdatedState(candidates)
        val candidateRegionTouchModifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial
                )
                // Immediately snapshot & freeze candidates on pointer-down without consuming so
                // taps, long-presses, and LazyRow horizontal drags remain uninterrupted.
                stripTouchGuard.onPointerDown(
                    composingCode = currentComposingCode,
                    preeditDisplay = currentPreeditDisplay,
                    activeSyllable = currentActiveSyllable,
                    candidates = currentCandidates
                )
                if (currentIsComposing14 && currentCandidates.isNotEmpty()) {
                    Flypy14Timing.touch()
                }
                if (useTouchBrowse || currentIsComposing14) {
                    currentOnStartBrowsing()
                }
            }
        }
        val drawnTimingModifier = if (isComposing14 && candidates.isNotEmpty()) {
            Modifier.drawWithContent {
                drawContent()
                Flypy14Timing.drawn(candidates)
                RimeInputEngine.notifyUiFrameRendered(composingCode, candidates)
            }
        } else {
            Modifier
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (useFlatVisual) Flypy14WidthPolicy.FLAT_ROW_HEIGHT_DP.dp else metrics.topBarHeight)
                .then(drawnTimingModifier)
        ) {
            val totalWidthPx = constraints.maxWidth.toFloat()
            val orqControlsWidthPx = remember(isOrqDateActive, density.density, density.fontScale, textMeasurer) {
                if (!isOrqDateActive) {
                    0f
                } else {
                    val orqStyle = TextStyle(
                        fontSize = 12.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    )
                    val btnPadAndBorderPx = 18f * density.density
                    val minusPx = textMeasurer.measure("-1天", style = orqStyle, maxLines = 1, softWrap = false).size.width + btnPadAndBorderPx
                    val plusPx = textMeasurer.measure("+1天", style = orqStyle, maxLines = 1, softWrap = false).size.width + btnPadAndBorderPx
                    minusPx + plusPx + 6f * density.density
                }
            }

            if (useFlatVisual) {
                val stripPlan = remember(
                    candidates,
                    totalWidthPx,
                    density.density,
                    density.fontScale,
                    alwaysShowExpand,
                    orqControlsWidthPx,
                    textMeasurer
                ) {
                    Flypy14WidthPolicy.planFlat(
                        candidates = candidates,
                        totalWidthPx = totalWidthPx,
                        density = density.density,
                        fontScale = density.fontScale,
                        orqControlsWidthPx = orqControlsWidthPx,
                        alwaysShowExpandButton = alwaysShowExpand,
                        measureTextPx = { text, isPrimary, stripMetrics ->
                            textMeasurer.measure(
                                text = text,
                                style = TextStyle(
                                    fontSize = stripMetrics.textFontSp.sp,
                                    lineHeight = stripMetrics.lineHeightSp.sp,
                                    fontWeight = if (isPrimary) FontWeight.Bold else FontWeight.Medium,
                                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                                ),
                                maxLines = 1,
                                softWrap = false
                            ).size.width.toFloat()
                        },
                        measureHintPx = { hintText, stripMetrics ->
                            textMeasurer.measure(
                                text = hintText,
                                style = TextStyle(
                                    fontSize = stripMetrics.hintFontSp.sp,
                                    lineHeight = (stripMetrics.hintFontSp + 2f).sp,
                                    fontFamily = FontFamily.Monospace,
                                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                                ),
                                maxLines = 1,
                                softWrap = false
                            ).size.width.toFloat()
                        }
                    )
                }

                val stripMetrics = stripPlan.metrics
                val itemSpacing = stripMetrics.itemSpacingDp.dp
                val primaryMinWidthDp = if (stripMetrics.minChipWidthDp >= Flypy14WidthPolicy.FLAT_SECONDARY_MIN_WIDTH_DP) {
                    Flypy14WidthPolicy.FLAT_PRIMARY_MIN_WIDTH_DP
                } else {
                    stripMetrics.minChipWidthDp
                }
                val primaryFlatBg = if (palette.isDark) {
                    TypeFreeEmerald.copy(alpha = 0.22f)
                } else {
                    TypeFreeEmerald.copy(alpha = 0.14f)
                }

                // Exact integer-pixel allocation across primary + first-screen tail items so the
                // next off-screen item starts at or past the LazyRow viewport edge (zero half-words at rest).
                val itemSpacingIntPx = with(density) { itemSpacing.roundToPx() }
                val expandWidthIntPx = if (stripPlan.showExpandButton) {
                    with(density) { stripMetrics.expandButtonWidthDp.dp.roundToPx() }
                } else {
                    0
                }
                val orqReservedIntPx = if (isOrqDateActive) {
                    ceil(orqControlsWidthPx + 4f * density.density).toInt()
                } else {
                    0
                }
                val availIntPx = (constraints.maxWidth - expandWidthIntPx - orqReservedIntPx).coerceAtLeast(0)
                val primaryPlan = stripPlan.primaryChip
                val tailFirstCount = (stripPlan.firstScreenCount - if (primaryPlan != null) 1 else 0)
                    .coerceIn(0, stripPlan.tailChips.size)
                val firstCount = (if (primaryPlan != null) 1 else 0) + tailFirstCount
                val hasOverflowTail = tailFirstCount < stripPlan.tailChips.size
                val primaryMinIntPx = with(density) { primaryMinWidthDp.dp.roundToPx() }
                val secondaryMinIntPx = with(density) { stripMetrics.minChipWidthDp.dp.roundToPx() }
                val maxBonusPerItemPx = with(density) { 24.dp.roundToPx() }

                val allocatedWidthsPx: IntArray
                val spacerAfterFirstScreenPx: Int
                if (firstCount == 0 || primaryPlan == null || availIntPx <= 0) {
                    allocatedWidthsPx = IntArray(0)
                    spacerAfterFirstScreenPx = 0
                } else {
                    val base = IntArray(firstCount)
                    base[0] = ceil(primaryPlan.estimatedWidthPx).toInt().coerceAtLeast(primaryMinIntPx)
                    for (k in 0 until tailFirstCount) {
                        base[k + 1] = ceil(stripPlan.tailChips[k].estimatedWidthPx).toInt().coerceAtLeast(secondaryMinIntPx)
                    }
                    val totalGapsPx = (firstCount - 1).coerceAtLeast(0) * itemSpacingIntPx
                    var baseSum = 0
                    for (w in base) baseSum += w

                    // Guard against any 1-2px float->int ceil overshoot when falling back to P4 widths.
                    if (baseSum + totalGapsPx > availIntPx) {
                        var excess = (baseSum + totalGapsPx) - availIntPx
                        for (i in firstCount - 1 downTo 0) {
                            if (excess <= 0) break
                            val minFloor = if (i == 0) primaryMinIntPx else secondaryMinIntPx
                            val reducible = (base[i] - minFloor).coerceAtLeast(0)
                            val take = minOf(excess, reducible)
                            base[i] -= take
                            baseSum -= take
                            excess -= take
                        }
                        if (excess > 0) {
                            for (i in firstCount - 1 downTo 0) {
                                if (excess <= 0) break
                                val take = minOf(excess, (base[i] - 1).coerceAtLeast(0))
                                base[i] -= take
                                baseSum -= take
                                excess -= take
                            }
                        }
                    }

                    val leftoverPx = (availIntPx - baseSum - totalGapsPx).coerceAtLeast(0)
                    if (!hasOverflowTail || leftoverPx == 0) {
                        allocatedWidthsPx = base
                        spacerAfterFirstScreenPx = 0
                    } else if (tailFirstCount == 0) {
                        // Only primary fits on first screen while overflow tail exists:
                        // keep primary compact so LazyRow remains wide & draggable, fill gap with non-clickable Spacer.
                        allocatedWidthsPx = base
                        spacerAfterFirstScreenPx = (availIntPx - base[0] - itemSpacingIntPx).coerceAtLeast(0)
                    } else {
                        val maxDistributable = maxBonusPerItemPx * firstCount
                        val toDistribute = minOf(leftoverPx, maxDistributable)
                        val share = toDistribute / firstCount
                        val rem = toDistribute % firstCount
                        for (i in 0 until firstCount) {
                            base[i] += share
                        }
                        // Last first-screen item eats the exact pixel remainder.
                        base[firstCount - 1] += rem
                        val remainingUnallocated = leftoverPx - toDistribute
                        allocatedWidthsPx = base
                        spacerAfterFirstScreenPx = if (remainingUnallocated > itemSpacingIntPx) {
                            remainingUnallocated - itemSpacingIntPx
                        } else {
                            0
                        }
                    }
                }

                val firstScreenTailChips = remember(stripPlan.tailChips, tailFirstCount) {
                    if (tailFirstCount > 0) stripPlan.tailChips.subList(0, tailFirstCount) else emptyList()
                }
                val overflowTailChips = remember(stripPlan.tailChips, tailFirstCount) {
                    if (tailFirstCount < stripPlan.tailChips.size) {
                        stripPlan.tailChips.subList(tailFirstCount, stripPlan.tailChips.size)
                    } else {
                        emptyList()
                    }
                }

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (candidates.isEmpty()) {
                        val emptyHint = when {
                            composingCode.all { it == '`' } -> "反查：输双拼查形(如 ji`) 或 输双形查音(如 `bo)"
                            inputScheme.usesRime -> "无匹配候选 · 按回车上屏编码或空格清屏"
                            else -> "空码 · 第五码或空格自动清屏"
                        }
                        Text(
                            text = emptyHint,
                            style = TextStyle(
                                color = if (composingCode.all { it == '`' }) palette.keyTextMuted else TypeFreeRose,
                                fontSize = 12.5.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Medium,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 6.dp)
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(candidateRegionTouchModifier),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(itemSpacing)
                        ) {
                            if (primaryPlan != null) {
                                val firstCand = candidates[primaryPlan.originalIndex]
                                val primaryExactWidth = allocatedWidthsPx.getOrNull(0)?.let {
                                    with(density) { it.toDp() }
                                }
                                key(primaryPlan.originalIndex, firstCand.text, firstCand.codeHint) {
                                    FlatCandidateItem(
                                        cand = firstCand,
                                        isFirst = true,
                                        codetableEnhancerActive = codetableEnhancerActive,
                                        isPinned = firstCand.text in pinnedWordsForCurrentCode,
                                        menuExpanded = expandedMenuIndex == primaryPlan.originalIndex,
                                        onOpenMenu = { expandedMenuIndex = primaryPlan.originalIndex },
                                        onDismissMenu = { expandedMenuIndex = null },
                                        onClick = { selectCandidateSafely(primaryPlan.originalIndex, firstCand.text) },
                                        onPin = { onPinCandidate(firstCand.text) },
                                        onUnpin = { onUnpinCandidate(firstCand.text) },
                                        onBlock = { onBlockCandidate(firstCand.text) },
                                        displayTextOverride = primaryPlan.displayText,
                                        accessibilityFullText = if (primaryPlan.isTruncated) primaryPlan.fullText else null,
                                        horizontalPadding = primaryPlan.horizontalPaddingDp.dp,
                                        exactWidth = primaryExactWidth,
                                        minWidth = primaryMinWidthDp.dp,
                                        maxWidth = primaryPlan.maxWidthPx?.let { with(density) { it.toDp() } },
                                        textFontSize = stripMetrics.textFontSp.sp,
                                        textLineHeight = stripMetrics.lineHeightSp.sp,
                                        hintFontSize = stripMetrics.hintFontSp.sp,
                                        hintSpacing = stripMetrics.hintGapDp.dp
                                    )
                                }
                            }

                            LazyRow(
                                state = listState,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(itemSpacing)
                            ) {
                                if (tailFirstCount == 0 && spacerAfterFirstScreenPx > 0) {
                                    item(
                                        key = "flat_first_screen_spacer",
                                        contentType = "flat_spacer"
                                    ) {
                                        Spacer(
                                            modifier = Modifier
                                                .width(with(density) { spacerAfterFirstScreenPx.toDp() })
                                                .fillMaxHeight()
                                        )
                                    }
                                }

                                itemsIndexed(
                                    items = firstScreenTailChips,
                                    key = { _, chip ->
                                        val c = candidates.getOrNull(chip.originalIndex)
                                        "${chip.originalIndex}_${c?.text.orEmpty()}_${c?.codeHint.orEmpty()}"
                                    },
                                    contentType = { _, _ -> "flat_candidate_item" }
                                ) { offsetIdx, chip ->
                                    val actualIdx = chip.originalIndex
                                    val cand = candidates.getOrNull(actualIdx) ?: return@itemsIndexed
                                    val exactWidth = allocatedWidthsPx.getOrNull(offsetIdx + 1)?.let {
                                        with(density) { it.toDp() }
                                    }
                                    FlatCandidateItem(
                                        cand = cand,
                                        isFirst = false,
                                        codetableEnhancerActive = codetableEnhancerActive,
                                        isPinned = cand.text in pinnedWordsForCurrentCode,
                                        menuExpanded = expandedMenuIndex == actualIdx,
                                        onOpenMenu = { expandedMenuIndex = actualIdx },
                                        onDismissMenu = { expandedMenuIndex = null },
                                        onClick = { selectCandidateSafely(actualIdx, cand.text) },
                                        onPin = { onPinCandidate(cand.text) },
                                        onUnpin = { onUnpinCandidate(cand.text) },
                                        onBlock = { onBlockCandidate(cand.text) },
                                        displayTextOverride = chip.displayText,
                                        accessibilityFullText = if (chip.isTruncated) chip.fullText else null,
                                        horizontalPadding = chip.horizontalPaddingDp.dp,
                                        exactWidth = exactWidth,
                                        minWidth = stripMetrics.minChipWidthDp.dp,
                                        maxWidth = chip.maxWidthPx?.let { with(density) { it.toDp() } },
                                        textFontSize = stripMetrics.textFontSp.sp,
                                        textLineHeight = stripMetrics.lineHeightSp.sp,
                                        hintFontSize = stripMetrics.hintFontSp.sp,
                                        hintSpacing = stripMetrics.hintGapDp.dp
                                    )
                                }

                                if (tailFirstCount > 0 && spacerAfterFirstScreenPx > 0) {
                                    item(
                                        key = "flat_first_screen_spacer",
                                        contentType = "flat_spacer"
                                    ) {
                                        Spacer(
                                            modifier = Modifier
                                                .width(with(density) { spacerAfterFirstScreenPx.toDp() })
                                                .fillMaxHeight()
                                        )
                                    }
                                }

                                itemsIndexed(
                                    items = overflowTailChips,
                                    key = { _, chip ->
                                        val c = candidates.getOrNull(chip.originalIndex)
                                        "${chip.originalIndex}_${c?.text.orEmpty()}_${c?.codeHint.orEmpty()}"
                                    },
                                    contentType = { _, _ -> "flat_candidate_item" }
                                ) { _, chip ->
                                    val actualIdx = chip.originalIndex
                                    val cand = candidates.getOrNull(actualIdx) ?: return@itemsIndexed
                                    FlatCandidateItem(
                                        cand = cand,
                                        isFirst = false,
                                        codetableEnhancerActive = codetableEnhancerActive,
                                        isPinned = cand.text in pinnedWordsForCurrentCode,
                                        menuExpanded = expandedMenuIndex == actualIdx,
                                        onOpenMenu = { expandedMenuIndex = actualIdx },
                                        onDismissMenu = { expandedMenuIndex = null },
                                        onClick = { selectCandidateSafely(actualIdx, cand.text) },
                                        onPin = { onPinCandidate(cand.text) },
                                        onUnpin = { onUnpinCandidate(cand.text) },
                                        onBlock = { onBlockCandidate(cand.text) },
                                        displayTextOverride = chip.displayText,
                                        accessibilityFullText = if (chip.isTruncated) chip.fullText else null,
                                        horizontalPadding = chip.horizontalPaddingDp.dp,
                                        exactWidth = null,
                                        minWidth = stripMetrics.minChipWidthDp.dp,
                                        maxWidth = chip.maxWidthPx?.let { with(density) { it.toDp() } },
                                        textFontSize = stripMetrics.textFontSp.sp,
                                        textLineHeight = stripMetrics.lineHeightSp.sp,
                                        hintFontSize = stripMetrics.hintFontSp.sp,
                                        hintSpacing = stripMetrics.hintGapDp.dp
                                    )
                                }
                            }
                        }
                    }

                    if (isOrqDateActive) {
                        val stepActiveBorder = if (orqDateOffsetDays != 0) {
                            TypeFreeEmerald.copy(alpha = 0.72f)
                        } else {
                            palette.keyBorder
                        }
                        Row(
                            modifier = Modifier.padding(start = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(-1 to "-1天", 1 to "+1天").forEach { (delta, label) ->
                                Box(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(palette.keyCapSecondaryBg)
                                        .border(1.dp, stepActiveBorder, RoundedCornerShape(9.dp))
                                        .clickable { onStepOrqDate?.invoke(delta) }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = label,
                                        style = TextStyle(
                                            color = palette.keyTextPrimary,
                                            fontSize = 12.sp,
                                            lineHeight = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                                        ),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    if (stripPlan.showExpandButton) {
                        Box(
                            modifier = Modifier
                                .width(stripMetrics.expandButtonWidthDp.dp)
                                .height(Flypy14WidthPolicy.FLAT_ROW_HEIGHT_DP.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSheetExpanded) primaryFlatBg else Color.Transparent)
                                .clickable(onClick = onToggleSheet),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = TypeFreeIcons.ChevronDown,
                                contentDescription = if (isSheetExpanded) "收起候选" else "展开更多候选",
                                tint = if (isSheetExpanded) TypeFreeEmerald else palette.keyTextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                return@BoxWithConstraints
            }

            val stripPlan = remember(
                candidates,
                totalWidthPx,
                density.density,
                density.fontScale,
                alwaysShowExpand,
                orqControlsWidthPx,
                textMeasurer
            ) {
                Flypy14WidthPolicy.plan(
                    candidates = candidates,
                    totalWidthPx = totalWidthPx,
                    density = density.density,
                    fontScale = density.fontScale,
                    orqControlsWidthPx = orqControlsWidthPx,
                    alwaysShowExpandButton = alwaysShowExpand,
                    measureTextPx = { text, isPrimary, stripMetrics ->
                        textMeasurer.measure(
                            text = text,
                            style = TextStyle(
                                fontSize = stripMetrics.textFontSp.sp,
                                lineHeight = stripMetrics.lineHeightSp.sp,
                                fontWeight = if (isPrimary) FontWeight.Bold else FontWeight.Medium,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            maxLines = 1,
                            softWrap = false
                        ).size.width.toFloat()
                    },
                    measureHintPx = { hintText, stripMetrics ->
                        textMeasurer.measure(
                            text = hintText,
                            style = TextStyle(
                                fontSize = stripMetrics.hintFontSp.sp,
                                lineHeight = (stripMetrics.hintFontSp + 2f).sp,
                                fontFamily = FontFamily.Monospace,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            maxLines = 1,
                            softWrap = false
                        ).size.width.toFloat()
                    }
                )
            }

            val stripMetrics = stripPlan.metrics
            val itemSpacing = stripMetrics.itemSpacingDp.dp

            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(itemSpacing)
            ) {
                if (candidates.isEmpty()) {
                    val emptyHint = when {
                        composingCode.all { it == '`' } -> "反查：输双拼查形(如 ji`) 或 输双形查音(如 `bo)"
                        inputScheme.usesRime -> "无匹配候选 · 按回车上屏编码或空格清屏"
                        else -> "空码 · 第五码或空格自动清屏"
                    }
                    Text(
                        text = emptyHint,
                        style = TextStyle(
                            color = if (composingCode.all { it == '`' }) palette.keyTextMuted else TypeFreeRose,
                            fontSize = 12.5.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    // Dedicated weighted region guarantees candidates can never occlude right-side controls / expand button.
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .then(candidateRegionTouchModifier),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(itemSpacing)
                    ) {
                        val primaryPlan = stripPlan.primaryChip
                        if (primaryPlan != null) {
                            val firstCand = candidates[primaryPlan.originalIndex]
                            key(primaryPlan.originalIndex, firstCand.text, firstCand.codeHint) {
                                CandidateChipItem(
                                    cand = firstCand,
                                    isFirst = true,
                                    codetableEnhancerActive = codetableEnhancerActive,
                                    isPinned = firstCand.text in pinnedWordsForCurrentCode,
                                    menuExpanded = expandedMenuIndex == primaryPlan.originalIndex,
                                    onOpenMenu = { expandedMenuIndex = primaryPlan.originalIndex },
                                    onDismissMenu = { expandedMenuIndex = null },
                                    onClick = { selectCandidateSafely(primaryPlan.originalIndex, firstCand.text) },
                                    onPin = { onPinCandidate(firstCand.text) },
                                    onUnpin = { onUnpinCandidate(firstCand.text) },
                                    onBlock = { onBlockCandidate(firstCand.text) },
                                    displayTextOverride = primaryPlan.displayText,
                                    accessibilityFullText = if (primaryPlan.isTruncated) primaryPlan.fullText else null,
                                    horizontalPadding = primaryPlan.horizontalPaddingDp.dp,
                                    minWidth = stripMetrics.minChipWidthDp.dp,
                                    maxWidth = primaryPlan.maxWidthPx?.let { with(density) { it.toDp() } },
                                    textFontSize = stripMetrics.textFontSp.sp,
                                    textLineHeight = stripMetrics.lineHeightSp.sp,
                                    hintFontSize = stripMetrics.hintFontSp.sp,
                                    hintSpacing = stripMetrics.hintGapDp.dp
                                )
                            }
                        }

                        LazyRow(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(itemSpacing)
                        ) {
                            itemsIndexed(
                                items = stripPlan.tailChips,
                                key = { _, chip ->
                                    val c = candidates.getOrNull(chip.originalIndex)
                                    "${chip.originalIndex}_${c?.text.orEmpty()}_${c?.codeHint.orEmpty()}"
                                },
                                contentType = { _, _ -> "candidate_chip" }
                            ) { _, chip ->
                                val actualIdx = chip.originalIndex
                                val cand = candidates.getOrNull(actualIdx) ?: return@itemsIndexed
                                CandidateChipItem(
                                    cand = cand,
                                    isFirst = false,
                                    codetableEnhancerActive = codetableEnhancerActive,
                                    isPinned = cand.text in pinnedWordsForCurrentCode,
                                    menuExpanded = expandedMenuIndex == actualIdx,
                                    onOpenMenu = { expandedMenuIndex = actualIdx },
                                    onDismissMenu = { expandedMenuIndex = null },
                                    onClick = { selectCandidateSafely(actualIdx, cand.text) },
                                    onPin = { onPinCandidate(cand.text) },
                                    onUnpin = { onUnpinCandidate(cand.text) },
                                    onBlock = { onBlockCandidate(cand.text) },
                                    displayTextOverride = chip.displayText,
                                    accessibilityFullText = if (chip.isTruncated) chip.fullText else null,
                                    horizontalPadding = chip.horizontalPaddingDp.dp,
                                    minWidth = stripMetrics.minChipWidthDp.dp,
                                    maxWidth = chip.maxWidthPx?.let { with(density) { it.toDp() } },
                                    textFontSize = stripMetrics.textFontSp.sp,
                                    textLineHeight = stripMetrics.lineHeightSp.sp,
                                    hintFontSize = stripMetrics.hintFontSp.sp,
                                    hintSpacing = stripMetrics.hintGapDp.dp
                                )
                            }
                        }
                    }
                }

                if (isOrqDateActive) {
                    val stepActiveBorder = if (orqDateOffsetDays != 0) {
                        TypeFreeEmerald.copy(alpha = 0.72f)
                    } else {
                        palette.keyBorder
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(-1 to "-1天", 1 to "+1天").forEach { (delta, label) ->
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(palette.keyCapSecondaryBg)
                                    .border(1.dp, stepActiveBorder, RoundedCornerShape(9.dp))
                                    .clickable { onStepOrqDate?.invoke(delta) }
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    style = TextStyle(
                                        color = palette.keyTextPrimary,
                                        fontSize = 12.sp,
                                        lineHeight = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                                    ),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }

                if (stripPlan.showExpandButton) {
                    Box(
                        modifier = Modifier
                            .width(stripMetrics.expandButtonWidthDp.dp)
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (isSheetExpanded) palette.capsuleSelectedBg else palette.keyCapSecondaryBg)
                            .border(
                                width = 1.dp,
                                color = if (isSheetExpanded) TypeFreeEmerald.copy(alpha = 0.72f) else palette.keyBorder,
                                shape = RoundedCornerShape(9.dp)
                            )
                            .clickable(onClick = onToggleSheet),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = TypeFreeIcons.ChevronDown,
                            contentDescription = if (isSheetExpanded) "收起候选" else "展开更多候选",
                            tint = palette.keyTextPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
        return
    }

    val non14TouchModifier = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            stripTouchGuard.onPointerDown(
                composingCode = currentComposingCode,
                preeditDisplay = currentPreeditDisplay,
                activeSyllable = currentActiveSyllable,
                candidates = currentCandidatesAll
            )
            currentOnStartBrowsing()
        }
    }
    val non14DrawnModifier = if (composingCode.isNotEmpty() && candidates.isNotEmpty()) {
        Modifier.drawWithContent {
            drawContent()
            RimeInputEngine.notifyUiFrameRendered(composingCode, candidates)
        }
    } else {
        Modifier
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.topBarHeight)
            .then(non14DrawnModifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 100% full row dedicated to word/character candidates (Pinyin row sits separately above the divider)
        if (candidates.isEmpty()) {
            val emptyHint = when {
                composingCode.all { it == '`' } -> "反查：输双拼查形(如 ji`) 或 输双形查音(如 `bo)"
                inputScheme.usesRime -> "无匹配候选 · 按回车上屏编码或空格清屏"
                else -> "空码 · 第五码或空格自动清屏"
            }
            Text(
                text = emptyHint,
                style = TextStyle(
                    color = if (composingCode.all { it == '`' }) palette.keyTextMuted else TypeFreeRose,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } else {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(non14TouchModifier),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // 1. Primary 1st candidate riveted at X = 12.dp (0px horizontal shift regardless of pinyin length)
                val firstCand = candidates.first()
                CandidateChipItem(
                    cand = firstCand,
                    isFirst = true,
                    codetableEnhancerActive = codetableEnhancerActive,
                    isPinned = firstCand.text in pinnedWordsForCurrentCode,
                    menuExpanded = expandedMenuIndex == 0,
                    onOpenMenu = { expandedMenuIndex = 0 },
                    onDismissMenu = { expandedMenuIndex = null },
                    onClick = { selectCandidateSafely(0, firstCand.text) },
                    onPin = { onPinCandidate(firstCand.text) },
                    onUnpin = { onUnpinCandidate(firstCand.text) },
                    onBlock = { onBlockCandidate(firstCand.text) }
                )

                // 2. Lazily composed 2..N candidates across remaining full width (only visible ~6-8 items laid out per keystroke)
                LazyRow(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(
                        items = tailCandidates,
                        key = { idx, cand -> "${idx + 1}_${cand.text}_${cand.codeHint}" },
                        contentType = { _, _ -> "candidate_chip" }
                    ) { offsetIdx, cand ->
                        val actualIdx = offsetIdx + 1
                        CandidateChipItem(
                            cand = cand,
                            isFirst = false,
                            codetableEnhancerActive = codetableEnhancerActive,
                            isPinned = cand.text in pinnedWordsForCurrentCode,
                            menuExpanded = expandedMenuIndex == actualIdx,
                            onOpenMenu = { expandedMenuIndex = actualIdx },
                            onDismissMenu = { expandedMenuIndex = null },
                            onClick = { selectCandidateSafely(actualIdx, cand.text) },
                            onPin = { onPinCandidate(cand.text) },
                            onUnpin = { onUnpinCandidate(cand.text) },
                            onBlock = { onBlockCandidate(cand.text) }
                        )
                    }
                }
            }
        }

        // 2.5 Optional `orq` Date Offset Stepper Buttons (`[-1天]` `[+1天]`)
        if (isOrqDateActive) {
            val stepActiveBorder = if (orqDateOffsetDays != 0) {
                TypeFreeEmerald.copy(alpha = 0.72f)
            } else {
                palette.keyBorder
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(-1 to "-1天", 1 to "+1天").forEach { (delta, label) ->
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.keyCapSecondaryBg)
                            .border(1.dp, stepActiveBorder, RoundedCornerShape(9.dp))
                            .clickable { onStepOrqDate?.invoke(delta) }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            style = TextStyle(
                                color = palette.keyTextPrimary,
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // 3. Large Expand All Candidates Grid Button (`[⌄]`)
        if (candidates.size > 2 || hasMoreCandidates || syllableFilterOptions.size > 1) {
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (isSheetExpanded) palette.capsuleSelectedBg else palette.keyCapSecondaryBg)
                    .border(
                        width = 1.dp,
                        color = if (isSheetExpanded) TypeFreeEmerald.copy(alpha = 0.72f) else palette.keyBorder,
                        shape = RoundedCornerShape(9.dp)
                    )
                    .clickable(onClick = onToggleSheet),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = TypeFreeIcons.ChevronDown,
                    contentDescription = if (isSheetExpanded) "收起候选" else "展开更多候选",
                    tint = palette.keyTextPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // 4. 1-Tap Clear Code (`[×]`) — omitted in 14-key mode where Row 4 right already provides [清除]
        if (inputScheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(palette.keyCapSecondaryBg)
                    .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
                    .clickable(onClick = onClearCode),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = TypeFreeIcons.Close,
                    contentDescription = "清空编码",
                    tint = palette.keyTextMuted,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FlatCandidateItem(
    cand: FlypyCandidate,
    isFirst: Boolean,
    codetableEnhancerActive: Boolean = false,
    isPinned: Boolean = false,
    menuExpanded: Boolean = false,
    onOpenMenu: () -> Unit = {},
    onDismissMenu: () -> Unit = {},
    onClick: () -> Unit,
    onPin: () -> Unit = {},
    onUnpin: () -> Unit = {},
    onBlock: () -> Unit = {},
    displayTextOverride: String? = null,
    accessibilityFullText: String? = null,
    horizontalPadding: Dp = 9.dp,
    exactWidth: Dp? = null,
    minWidth: Dp = 40.dp,
    maxWidth: Dp? = null,
    textFontSize: TextUnit = 16.sp,
    textLineHeight: TextUnit = 19.sp,
    hintFontSize: TextUnit = 10.sp,
    hintSpacing: Dp = 3.dp
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val longPressEnabled = codetableEnhancerActive && cand.text.isNotBlank() && !cand.text.startsWith("[")
    val widthModifier = when {
        exactWidth != null -> Modifier.width(exactWidth)
        maxWidth != null -> Modifier.widthIn(min = minWidth, max = maxWidth)
        minWidth != Dp.Unspecified -> Modifier.widthIn(min = minWidth)
        else -> Modifier
    }
    val primaryFlatBg = if (palette.isDark) {
        TypeFreeEmerald.copy(alpha = 0.22f)
    } else {
        TypeFreeEmerald.copy(alpha = 0.14f)
    }
    val semanticsModifier = if (accessibilityFullText != null) {
        val fullAccessible = if (cand.codeHint.isNotEmpty()) {
            "$accessibilityFullText 〔${cand.codeHint}〕"
        } else {
            accessibilityFullText
        }
        Modifier.semantics(mergeDescendants = true) {
            contentDescription = fullAccessible
        }
    } else {
        Modifier
    }

    Box {
        Row(
            modifier = Modifier
                .then(semanticsModifier)
                .then(widthModifier)
                .height(Flypy14WidthPolicy.FLAT_ROW_HEIGHT_DP.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (isFirst) primaryFlatBg else Color.Transparent)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (longPressEnabled) onOpenMenu else null
                )
                .padding(horizontal = if (exactWidth != null) 2.dp else horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(hintSpacing, Alignment.CenterHorizontally)
        ) {
            val rawDisplay = cand.displayText.ifEmpty { cand.text }
            val visualCandText = displayTextOverride ?: if (rawDisplay.length > 16 || rawDisplay.contains('\n')) {
                rawDisplay.replace('\n', '↵').take(16) + "…"
            } else {
                rawDisplay
            }
            Text(
                text = visualCandText,
                modifier = if (maxWidth != null) Modifier.weight(1f, fill = false) else Modifier,
                style = TextStyle(
                    color = palette.keyTextPrimary,
                    fontSize = textFontSize,
                    lineHeight = textLineHeight,
                    fontWeight = if (isFirst) FontWeight.Bold else FontWeight.Medium,
                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (cand.codeHint.isNotEmpty()) {
                Text(
                    text = "〔${cand.codeHint}〕",
                    style = TextStyle(
                        color = palette.keyTextMuted,
                        fontSize = hintFontSize,
                        lineHeight = (hintFontSize.value + 2f).sp,
                        fontFamily = FontFamily.Monospace,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    maxLines = 1
                )
            }
        }

        if (menuExpanded) {
            CandidateActionDropdownMenu(
                expanded = true,
                isPinned = isPinned,
                onDismiss = onDismissMenu,
                onPin = onPin,
                onUnpin = onUnpin,
                onBlock = onBlock
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CandidateChipItem(
    cand: FlypyCandidate,
    isFirst: Boolean,
    codetableEnhancerActive: Boolean = false,
    isPinned: Boolean = false,
    menuExpanded: Boolean = false,
    onOpenMenu: () -> Unit = {},
    onDismissMenu: () -> Unit = {},
    onClick: () -> Unit,
    onPin: () -> Unit = {},
    onUnpin: () -> Unit = {},
    onBlock: () -> Unit = {},
    displayTextOverride: String? = null,
    accessibilityFullText: String? = null,
    horizontalPadding: Dp = 12.dp,
    minWidth: Dp = Dp.Unspecified,
    maxWidth: Dp? = null,
    textFontSize: TextUnit = 15.5.sp,
    textLineHeight: TextUnit = 18.sp,
    hintFontSize: TextUnit = 10.sp,
    hintSpacing: Dp = 4.dp
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val longPressEnabled = codetableEnhancerActive && cand.text.isNotBlank() && !cand.text.startsWith("[")
    val widthModifier = when {
        maxWidth != null -> Modifier.widthIn(min = minWidth, max = maxWidth)
        minWidth != Dp.Unspecified -> Modifier.widthIn(min = minWidth)
        else -> Modifier
    }
    val semanticsModifier = if (accessibilityFullText != null) {
        val fullAccessible = if (cand.codeHint.isNotEmpty()) {
            "$accessibilityFullText 〔${cand.codeHint}〕"
        } else {
            accessibilityFullText
        }
        Modifier.semantics(mergeDescendants = true) {
            contentDescription = fullAccessible
        }
    } else {
        Modifier
    }

    Box {
        Row(
            modifier = Modifier
                .then(semanticsModifier)
                .then(widthModifier)
                .height(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (isFirst) palette.capsuleSelectedBg else palette.keyCapBg)
                .border(
                    width = 1.dp,
                    color = if (isFirst) palette.keyTextPrimary.copy(alpha = 0.28f) else palette.keyBorder,
                    shape = RoundedCornerShape(9.dp)
                )
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (longPressEnabled) onOpenMenu else null
                )
                .padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(hintSpacing, Alignment.CenterHorizontally)
        ) {
            val rawDisplay = cand.displayText.ifEmpty { cand.text }
            val visualCandText = displayTextOverride ?: if (rawDisplay.length > 16 || rawDisplay.contains('\n')) {
                rawDisplay.replace('\n', '↵').take(16) + "…"
            } else {
                rawDisplay
            }
            Text(
                text = visualCandText,
                modifier = if (maxWidth != null) Modifier.weight(1f, fill = false) else Modifier,
                style = TextStyle(
                    color = palette.keyTextPrimary,
                    fontSize = textFontSize,
                    lineHeight = textLineHeight,
                    fontWeight = if (isFirst) FontWeight.Bold else FontWeight.Medium,
                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (cand.codeHint.isNotEmpty()) {
                Text(
                    text = "〔${cand.codeHint}〕",
                    style = TextStyle(
                        color = palette.keyTextMuted,
                        fontSize = hintFontSize,
                        lineHeight = (hintFontSize.value + 2f).sp,
                        fontFamily = FontFamily.Monospace,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    maxLines = 1
                )
            }
        }

        if (menuExpanded) {
            CandidateActionDropdownMenu(
                expanded = true,
                isPinned = isPinned,
                onDismiss = onDismissMenu,
                onPin = onPin,
                onUnpin = onUnpin,
                onBlock = onBlock
            )
        }
    }
}

@Composable
internal fun CandidateActionDropdownMenu(
    expanded: Boolean,
    isPinned: Boolean,
    onDismiss: () -> Unit,
    onPin: () -> Unit,
    onUnpin: () -> Unit,
    onBlock: () -> Unit
) {
    if (!expanded) return
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        if (isPinned) {
            DropdownMenuItem(
                text = { Text("取消置顶", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    onUnpin()
                }
            )
        } else {
            DropdownMenuItem(
                text = { Text("置顶首选", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    onPin()
                }
            )
        }
        DropdownMenuItem(
            text = { Text("屏蔽该词", fontSize = 13.sp, color = TypeFreeRose) },
            onClick = {
                onDismiss()
                onBlock()
            }
        )
    }
}

@Composable
fun FlypyComposingCandidateBar(
    composingCode: String,
    candidates: List<FlypyCandidate>,
    isSheetExpanded: Boolean,
    onSelectCandidate: (Int) -> Unit,
    onToggleSheet: () -> Unit,
    onClearCode: () -> Unit
) {
    CandidateStrip(
        composingCode = composingCode,
        preeditDisplay = composingCode,
        inputScheme = InputScheme.RIME_PINYIN,
        candidates = candidates,
        isSheetExpanded = isSheetExpanded,
        onSelectCandidate = onSelectCandidate,
        onToggleSheet = onToggleSheet,
        onClearCode = onClearCode
    )
}
