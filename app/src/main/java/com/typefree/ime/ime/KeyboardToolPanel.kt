package com.typefree.ime.ime

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.KeyboardHeightMode
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.components.rememberLocalModelRegistrySnapshot
import com.typefree.ime.ui.components.resolveCompletionBackendCompactLabel
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import com.typefree.ime.ui.theme.TypeFreeEmerald

/**
 * 4x2 Quick Tool Panel rendered inside the key area while keeping the 34.dp Top Bar stationary.
 *
 * Top Strip: 无痕模式 · 轻声耳语模式 · AI 帮写直达 (or Inline Height Adjust Strip when expanded)
 * Row 1: 剪贴板 · 键盘高度 · 输入方案 · 文风
 * Row 2: AI 补全 · 实时写入 · 词库 · 设置
 */
@Composable
fun KeyboardToolPanel(
    uiState: ImeUiState,
    settings: AppSettings,
    activeStyle: ToneStyle,
    clipboardCount: Int,
    onOpenClipboard: () -> Unit,
    onToggleHeightExpanded: () -> Unit,
    onSelectHeightLevel: (Int) -> Unit,
    onSelectHeightMode: (KeyboardHeightMode) -> Unit = {},
    onSelectLiftLevel: (Int) -> Unit = {},
    onCycleInputScheme: () -> Unit,
    onOpenStylePicker: () -> Unit,
    onToggleAiCompletion: () -> Unit,
    onToggleLiveWrite: () -> Unit,
    onToggleWhisperMode: () -> Unit = {},
    onOpenHelpMeWrite: () -> Unit = {},
    onOpenJevCopilot: () -> Unit = {},
    onToggleManualIncognito: () -> Unit = {},
    onToggleSingleCharMode: () -> Unit = {},
    onOpenDictionary: () -> Unit,
    onOpenSettings: () -> Unit,
    showLanguageTogglePill: Boolean = false,
    onToggleLanguageMode: () -> Unit = {},
    isPhraseRecording: Boolean = false,
    onTogglePhraseRecording: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val metrics = LocalKeyboardMetrics.current
    val palette = LocalTypeFreeKeyboardPalette.current
    val appLang = LocalAppLanguage.current
    val s = metrics.elementScale

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isCompactLandscape = metrics.isLandscape || (maxHeight > 0.dp && maxHeight < 175.dp)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(if (isCompactLandscape) 4.dp else (5f * s).dp)
    ) {
        // Inline 5-Level Height Adjustment Strip when "键盘高度" is expanded,
        // or Compact Privacy / Whisper / HelpMeWrite Quick Strip otherwise
        AnimatedVisibility(
            visible = uiState.isToolPanelHeightExpanded,
            enter = fadeIn(tween(120)) + expandVertically(tween(140)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(120))
        ) {
            ToolPanelHeightAdjustStrip(
                heightMode = uiState.activeHeightMode,
                activeLevel = uiState.activeHeightLevel,
                activeLiftLevel = uiState.activeLiftLevel,
                isCompactLandscape = isCompactLandscape,
                onSelectMode = onSelectHeightMode,
                onSelectLevel = onSelectHeightLevel,
                onSelectLiftLevel = onSelectLiftLevel
            )
        }

        if (!uiState.isToolPanelHeightExpanded) {
            val isManualIncognito = settings.manualIncognitoMode
            val isEffectiveIncognito = uiState.isIncognitoMode || isManualIncognito
            val whisperEnabled = settings.whisperModeEnabled
            val activeAccent = if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)

            val topStripScroll = rememberScrollState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isCompactLandscape) 24.dp else 28.dp)
                    .horizontalScroll(topStripScroll),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                // 1. Incognito Mode Pill (`TypeFreeIcons.IncognitoMask`)
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (isEffectiveIncognito) {
                                TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f)
                            } else {
                                palette.capsuleTrackBg
                            }
                        )
                        .border(
                            width = 1.dp,
                            color = if (isEffectiveIncognito) {
                                TypeFreeEmerald.copy(alpha = 0.65f)
                            } else {
                                palette.keyBorder
                            },
                            shape = RoundedCornerShape(9.dp)
                        )
                        .clickable(onClick = onToggleManualIncognito)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = TypeFreeIcons.IncognitoMask,
                        contentDescription = null,
                        tint = if (isEffectiveIncognito) activeAccent else palette.keyTextMuted,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = when {
                            isManualIncognito -> tr("无痕已开启", "Incognito On", "無痕已開啟")
                            uiState.isIncognitoMode -> tr("输入框自动无痕", "Auto Incognito", "輸入框自動無痕")
                            else -> tr("无痕模式", "Incognito", "無痕模式")
                        },
                        color = if (isEffectiveIncognito) activeAccent else palette.keyTextMuted,
                        fontSize = 10.5.sp,
                        fontWeight = if (isEffectiveIncognito) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // 2. Whisper Mode Toggle Pill (`TypeFreeIcons.WhisperWave`)
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (whisperEnabled) {
                                TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f)
                            } else {
                                palette.capsuleTrackBg
                            }
                        )
                        .border(
                            width = 1.dp,
                            color = if (whisperEnabled) {
                                TypeFreeEmerald.copy(alpha = 0.65f)
                            } else {
                                palette.keyBorder
                            },
                            shape = RoundedCornerShape(9.dp)
                        )
                        .clickable(onClick = onToggleWhisperMode)
                        .padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = TypeFreeIcons.WhisperWave,
                        contentDescription = null,
                        tint = if (whisperEnabled) activeAccent else palette.keyTextMuted,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = if (whisperEnabled) tr("轻声开", "Whisper On", "輕聲開") else tr("轻声模式", "Whisper", "輕聲模式"),
                        color = if (whisperEnabled) activeAccent else palette.keyTextMuted,
                        fontSize = 10.5.sp,
                        fontWeight = if (whisperEnabled) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1
                    )
                }

                // 3. Direct AI Help-Me-Write Pill (`TypeFreeIcons.VoicePen`)
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.capsuleTrackBg)
                        .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
                        .clickable(onClick = onOpenHelpMeWrite)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.5.dp)
                ) {
                    Icon(
                        imageVector = TypeFreeIcons.VoicePen,
                        contentDescription = null,
                        tint = palette.keyTextPrimary,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = tr("帮写", "Help Write", "幫寫"),
                        color = palette.keyTextPrimary,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                // 4. Direct Jev Copilot Pill (`TypeFreeIcons.CopilotStar`)
                if (settings.jevCopilotEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.capsuleTrackBg)
                            .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
                            .clickable(onClick = onOpenJevCopilot)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp)
                    ) {
                        Icon(
                            imageVector = TypeFreeIcons.CopilotStar,
                            contentDescription = tr("Jev 军师", "Jev Copilot", "Jev 軍師"),
                            tint = palette.keyTextPrimary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = tr("军师", "Copilot", "軍師"),
                            color = palette.keyTextPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                // 5. Codetable Single-Char Mode Toggle Pill (`单字`)
                if (uiState.codetableEnhancerActive) {
                    val singleCharEnabled = uiState.singleCharModeEnabled
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(9.dp))
                            .background(
                                if (singleCharEnabled) {
                                    TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f)
                                } else {
                                    palette.capsuleTrackBg
                                }
                            )
                            .border(
                                width = 1.dp,
                                color = if (singleCharEnabled) {
                                    TypeFreeEmerald.copy(alpha = 0.65f)
                                } else {
                                    palette.keyBorder
                                },
                                shape = RoundedCornerShape(9.dp)
                            )
                            .clickable(onClick = onToggleSingleCharMode)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = tr("单字", "1-Char", "單字"),
                            color = if (singleCharEnabled) activeAccent else palette.keyTextMuted,
                            fontSize = 10.5.sp,
                            fontWeight = if (singleCharEnabled) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }

                    // 6. Codetable Phrase Recording Toggle Pill (`造词`)
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(9.dp))
                            .background(
                                if (isPhraseRecording) {
                                    TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.18f else 0.14f)
                                } else {
                                    palette.capsuleTrackBg
                                }
                            )
                            .border(
                                width = 1.dp,
                                color = if (isPhraseRecording) {
                                    TypeFreeEmerald.copy(alpha = 0.72f)
                                } else {
                                    palette.keyBorder
                                },
                                shape = RoundedCornerShape(9.dp)
                            )
                            .clickable(onClick = onTogglePhraseRecording)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (isPhraseRecording) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(TypeFreeEmerald)
                            )
                        }
                        Text(
                            text = if (isPhraseRecording) tr("造词中", "Recording…", "造詞中") else tr("造词", "Add Phrase", "造詞"),
                            color = if (isPhraseRecording) activeAccent else palette.keyTextMuted,
                            fontSize = 10.5.sp,
                            fontWeight = if (isPhraseRecording) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }

                // 7. Compact Language Toggle Pill (`中/英`), e.g. when 5-key bottom row hides 🌐
                if (showLanguageTogglePill) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.capsuleTrackBg)
                            .border(1.dp, palette.keyBorder, RoundedCornerShape(9.dp))
                            .clickable(onClick = onToggleLanguageMode)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = tr("中/英", "CN/EN", "中/英"),
                            color = palette.keyTextPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Row 1: 剪贴板 · 键盘高度 · 输入方案 · 文风
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            ToolPanelTile(
                icon = TypeFreeIcons.Clipboard,
                title = tr("剪贴板", "Clipboard", "剪貼簿"),
                subtitle = if (clipboardCount > 0) {
                    tr("$clipboardCount 条记录", "$clipboardCount items", "$clipboardCount 筆紀錄")
                } else {
                    tr("常用语", "Snippets", "常用語")
                },
                badgeDot = uiState.freshClipboardBannerItem != null,
                onClick = onOpenClipboard,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.Tune,
                title = tr("键盘高度", "Height", "鍵盤高度"),
                subtitle = "${tr("垫高", "Lift", "墊高")} · ${KeyboardMetrics.labelForLiftLevel(uiState.activeLiftLevel)}",
                isExpandedActive = uiState.isToolPanelHeightExpanded,
                onClick = onToggleHeightExpanded,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.KeyboardGrid,
                title = tr("输入方案", "Scheme", "輸入方案"),
                subtitle = if (appLang == AppLang.EN) {
                    AppStrings.inputSchemeLabel(uiState.activeInputScheme, appLang)
                } else {
                    shortInputSchemeLabel(uiState.activeInputScheme)
                },
                onClick = onCycleInputScheme,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.Sparkles,
                title = tr("文风", "Tone", "文風"),
                subtitle = AppStrings.toneStyleName(activeStyle, appLang),
                onClick = onOpenStylePicker,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }

        // Row 2: AI 补全 · 实时写入 · 词库 · 设置
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            val localRegistrySnapshot = rememberLocalModelRegistrySnapshot()
            ToolPanelTile(
                icon = TypeFreeIcons.VoicePen,
                title = tr("AI 补全", "AI Complete", "AI 補全"),
                subtitle = resolveCompletionBackendCompactLabel(settings, localRegistrySnapshot),
                isToggleEnabled = settings.aiCompletionEnabled,
                onClick = onToggleAiCompletion,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.VoiceWaveform,
                title = tr("实时写入", "Live Write", "即時寫入"),
                subtitle = if (settings.liveWriteToEditor) tr("已开启", "On", "已開啟") else tr("已关闭", "Off", "已關閉"),
                isToggleEnabled = settings.liveWriteToEditor,
                onClick = onToggleLiveWrite,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.Book,
                title = tr("词库", "Dictionary", "詞庫"),
                subtitle = tr("词典与方案", "Words & Rime", "詞典與方案"),
                onClick = onOpenDictionary,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            ToolPanelTile(
                icon = TypeFreeIcons.Tune,
                title = tr("设置", "Settings", "設定"),
                subtitle = tr("偏好与模型", "AI & Prefs", "偏好與模型"),
                onClick = onOpenSettings,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }
    }
    }
}

@Composable
private fun ToolPanelHeightAdjustStrip(
    heightMode: KeyboardHeightMode,
    activeLevel: Int,
    activeLiftLevel: Int,
    isCompactLandscape: Boolean = false,
    onSelectMode: (KeyboardHeightMode) -> Unit,
    onSelectLevel: (Int) -> Unit,
    onSelectLiftLevel: (Int) -> Unit
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val isDefault = activeLiftLevel == KeyboardMetrics.DEFAULT_LIFT_LEVEL
    val levels = KeyboardMetrics.ALL_LIFT_LEVELS

    // Unified 34.dp (28.dp in landscape) row: 底部垫高 (0dp / 8dp / 16dp / 24dp / 32dp) + 默认
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (isCompactLandscape) 28.dp else 34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.capsuleTrackBg)
            .border(1.dp, palette.keyBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = tr("底部垫高", "Bottom Lift", "底部墊高"),
            color = palette.keyTextMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        levels.forEach { level ->
            val selected = activeLiftLevel == level
            val label = KeyboardMetrics.labelForLiftLevel(level)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(7.dp))
                    .background(
                        if (selected) palette.primaryMicSolid else Color.Transparent
                    )
                    .clickable {
                        if (heightMode != KeyboardHeightMode.LIFT) {
                            onSelectMode(KeyboardHeightMode.LIFT)
                        }
                        onSelectLiftLevel(level)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = if (selected) palette.onPrimaryMic else palette.keyTextPrimary,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clip(RoundedCornerShape(7.dp))
                .background(palette.keyCapBg)
                .border(1.dp, palette.keyBorder, RoundedCornerShape(7.dp))
                .clickable(enabled = !isDefault) {
                    if (heightMode != KeyboardHeightMode.LIFT) {
                        onSelectMode(KeyboardHeightMode.LIFT)
                    }
                    onSelectLiftLevel(KeyboardMetrics.DEFAULT_LIFT_LEVEL)
                }
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = tr("默认", "Reset", "預設"),
                color = if (isDefault) palette.keyTextMuted.copy(alpha = 0.5f) else palette.keyTextPrimary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun ToolPanelTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isToggleEnabled: Boolean = false,
    isExpandedActive: Boolean = false,
    badgeDot: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalTypeFreeKeyboardPalette.current
    val metrics = LocalKeyboardMetrics.current
    val s = metrics.elementScale

    val bgColor = when {
        isToggleEnabled -> TypeFreeEmerald.copy(alpha = if (palette.isDark) 0.16f else 0.12f)
        isExpandedActive -> palette.capsuleSelectedBg
        else -> palette.keyCapBg
    }
    val borderColor = when {
        isToggleEnabled -> TypeFreeEmerald.copy(alpha = 0.78f)
        isExpandedActive -> palette.keyTextPrimary.copy(alpha = 0.42f)
        else -> palette.keyBorder
    }
    val borderWidth = if (isToggleEnabled || isExpandedActive) 1.25.dp else 1.dp
    val iconTint = when {
        isToggleEnabled -> if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
        else -> palette.keyTextPrimary
    }
    val subtitleColor = when {
        isToggleEnabled -> if (palette.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
        else -> palette.keyTextMuted
    }

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .border(borderWidth, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        val useHorizontalTile = metrics.isLandscape || (maxHeight > 0.dp && maxHeight < 64.dp)
        if (badgeDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(TypeFreeEmerald)
            )
        }

        if (useHorizontalTile) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                Column(
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = title,
                        style = TextStyle(
                            color = palette.keyTextPrimary,
                            fontSize = 12.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = TextStyle(
                            color = subtitleColor,
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontWeight = if (isToggleEnabled) FontWeight.SemiBold else FontWeight.Normal,
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = iconTint,
                    modifier = Modifier.size((18f * s).dp)
                )
                Spacer(modifier = Modifier.height((3f * s).dp))
                Text(
                    text = title,
                    style = TextStyle(
                        color = palette.keyTextPrimary,
                        fontSize = 12.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = TextStyle(
                        color = subtitleColor,
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = if (isToggleEnabled) FontWeight.SemiBold else FontWeight.Normal,
                        platformStyle = PlatformTextStyle(includeFontPadding = false)
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

fun shortInputSchemeLabel(scheme: InputScheme): String = when (scheme) {
    InputScheme.RIME_PINYIN -> "雾凇全拼"
    InputScheme.RIME_T9_PINYIN -> "九键拼音"
    InputScheme.RIME_DOUBLE_PINYIN_FLYPY -> "小鹤双拼"
    InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> "小鹤14键"
}

fun nextCycledInputScheme(
    current: InputScheme,
    hasCustomSchema: Boolean = false
): InputScheme = when (current) {
    InputScheme.RIME_PINYIN -> InputScheme.RIME_T9_PINYIN
    InputScheme.RIME_T9_PINYIN -> InputScheme.RIME_DOUBLE_PINYIN_FLYPY
    InputScheme.RIME_DOUBLE_PINYIN_FLYPY -> InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> InputScheme.RIME_PINYIN
}
