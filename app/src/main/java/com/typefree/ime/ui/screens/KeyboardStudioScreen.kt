package com.typefree.ime.ui.screens

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.profile.SchemaArchetype
import com.typefree.core.ime.profile.SchemaProfile
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.EngineCoreMode
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.KeyboardHeightMode
import com.typefree.ime.data.KeycapBadgeMode
import com.typefree.ime.data.stats.SchemeStatsKeys
import com.typefree.ime.data.stats.StatsTimeRange
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.KeyboardMetrics
import com.typefree.ime.ime.engine.Flypy14GrammarMode
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.NeuralRerankerPolicy
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.ime.ui.AppDestinations
import com.typefree.ime.ui.components.ContinuousRoundedCornerShape
import com.typefree.ime.ui.components.SpringSegmentedControl
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.theme.TypeFreeAmber
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SchemeIsolationKind {
    XIAOHE_YINXING,
    CUSTOM_CODETABLE,
    PINYIN_OR_DOUBLE_PINYIN
}

fun resolveSchemeIsolationKind(
    inputScheme: InputScheme,
    archetype: SchemaArchetype,
    hasCustomSchema: Boolean = false
): SchemeIsolationKind {
    return when (inputScheme) {
        InputScheme.RIME_PINYIN,
        InputScheme.RIME_T9_PINYIN,
        InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
        InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN
    }
}

@Composable
fun KeyboardStudioScreen(
    repository: AppRepository,
    initialSubTab: Int = AppDestinations.SUBTAB_KB_SCHEME,
    onSubTabChanged: ((Int) -> Unit)? = null
) {
    val context = LocalContext.current
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by repository.settings.collectAsStateWithLifecycle()
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val rimeDeployState by rimeDataManager.deploymentState.collectAsStateWithLifecycle()
    val metadataVersion by rimeDataManager.metadataVersion.collectAsStateWithLifecycle()
    val flypy14GrammarMode by rimeDataManager.flypy14GrammarMode.collectAsStateWithLifecycle()

    val activeProfile = remember(rimeDeployState, settings.inputScheme, metadataVersion) {
        rimeDataManager.activeSchemaProfile
    }

    val isolationKind = SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN

    var resumeRefreshTick by remember { mutableIntStateOf(0) }
    var runtimeStateTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var activeSubTab by rememberSaveable {
        mutableIntStateOf(
            initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        )
    }
    LaunchedEffect(initialSubTab) {
        val coerced = initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        if (activeSubTab != coerced) activeSubTab = coerced
    }

    var statusDiskSnapshot by remember { mutableStateOf<KeyboardStatusDiskSnapshot?>(null) }
    LaunchedEffect(activeSubTab, metadataVersion, rimeDeployState, resumeRefreshTick) {
        if (activeSubTab == AppDestinations.SUBTAB_KB_SCHEME) {
            statusDiskSnapshot = withContext(Dispatchers.IO) {
                readKeyboardStatusDiskSnapshot(rimeDataManager)
            }
        }
    }

    val neuralModelGen = NeuralRerankerBridge.modelGeneration
    val slotCharIndexLoaded = Flypy14SlotCharIndex.shared.isLoaded
    val statusSummary = remember(
        activeSubTab,
        settings.inputScheme,
        settings.fixedCandidateOrder,
        settings.manualIncognitoMode,
        rimeDeployState,
        flypy14GrammarMode,
        statusDiskSnapshot,
        metadataVersion,
        resumeRefreshTick,
        runtimeStateTick,
        neuralModelGen,
        slotCharIndexLoaded
    ) {
        val engine = runCatching { TypeFreeApp.instance.rimeInputEngine }.getOrNull()
        buildKeyboardStatusSummary(
            KeyboardStatusSummaryInput(
                inputScheme = settings.inputScheme,
                fixedCandidateOrder = settings.fixedCandidateOrder,
                manualIncognitoMode = settings.manualIncognitoMode,
                engineIncognitoMode = engine?.isIncognito,
                selectionHistoryInitialized = engine?.let { it.selectionHistory != null },
                deploymentState = rimeDeployState,
                flypy14GrammarMode = flypy14GrammarMode,
                isNeuralRuntimeLoaded = runCatching { NeuralRerankerBridge.isLoaded() }.getOrNull(),
                isSlotCharIndexLoaded = slotCharIndexLoaded,
                diskSnapshot = statusDiskSnapshot,
                runtimeActiveSchemaId = runCatching { engine?.rimeBridge?.activeSchemaId }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
            )
        )
    }

    fun selectSubTab(idx: Int) {
        val coerced = idx.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        activeSubTab = coerced
        onSubTabChanged?.invoke(coerced)
    }

    val schemeDisplayBadge = remember(settings.inputScheme, appLang, settings.lastQwertyIsChinese) {
        if (!settings.lastQwertyIsChinese && appLang == com.typefree.ime.i18n.AppLang.EN) {
            "English QWERTY"
        } else {
            AppStrings.inputSchemeLabel(settings.inputScheme, appLang)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Pinned Header + 3-Segment Switcher
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tr("键盘", "Keyboard", "鍵盤"),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
                ) {
                    Text(
                        text = schemeDisplayBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            SpringSegmentedControl(
                options = listOf(
                    tr("方案与布局", "Layouts & English", "方案與佈局"),
                    tr("手势", "Gestures", "手勢"),
                    tr("词库管理", "Dictionaries", "詞庫管理")
                ),
                selectedIndex = activeSubTab,
                onSelect = ::selectSubTab,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            when (activeSubTab) {
                AppDestinations.SUBTAB_KB_SCHEME -> {
                    KeyboardSchemeAndLayoutPane(
                        repository = repository,
                        settings = settings,
                        isolationKind = isolationKind,
                        statusSummary = statusSummary,
                        resumeRefreshTick = resumeRefreshTick,
                        onSwitchScheme = { nextScheme ->
                            repository.updateSettings { it.copy(inputScheme = nextScheme) }
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        TypeFreeApp.instance.rimeInputEngine.setInputScheme(nextScheme)
                                    }
                                }
                                runtimeStateTick++
                            }
                        }
                    )
                }

                AppDestinations.SUBTAB_KB_GESTURE -> {
                    KeyboardGestureAndSnippetsPane(
                        repository = repository,
                        settings = settings,
                        activeSchemaId = settings.inputScheme.rimeSchemaId.ifBlank { "rime_ice" }
                    )
                }

                AppDestinations.SUBTAB_KB_DICT -> {
                    KeyboardDictionaryPane(
                        repository = repository,
                        settings = settings,
                        rimeDeployState = rimeDeployState,
                        metadataVersion = metadataVersion
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyboardSchemeAndLayoutPane(
    repository: AppRepository,
    settings: AppSettings,
    isolationKind: SchemeIsolationKind,
    statusSummary: KeyboardStatusSummary,
    resumeRefreshTick: Int = 0,
    onSwitchScheme: (InputScheme) -> Unit
) {
    val context = LocalContext.current
    val appLang = LocalAppLanguage.current
    var showCheatSheetDialog by remember { mutableStateOf(false) }
    var showClearSelectionHistoryDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        KeyboardStatusSummaryCard(
            summary = statusSummary,
            appLang = appLang
        )

        // 卡片 1：输入方案与专属设置（严格按方案隔离）
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = tr("输入方案与专属设置", "Bilingual / Rime Input Scheme", "輸入方案與專屬設定"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = tr(
                                "仅保留全拼、九键 T9 与小鹤双拼（26 键 / 14 键）",
                                "Configure Full Pinyin, 9-Key T9, and Flypy Shuangpin alongside English QWERTY",
                                "僅保留全拼、九鍵 T9 與小鶴雙拼（26 鍵 / 14 鍵）"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = { showCheatSheetDialog = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = when (isolationKind) {
                                SchemeIsolationKind.XIAOHE_YINXING -> tr("小鹤手势速查", "Cheat Sheet", "小鶴手勢速查")
                                SchemeIsolationKind.CUSTOM_CODETABLE -> tr("码表手势速查", "Cheat Sheet", "碼表手勢速查")
                                SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN -> tr("拼音手势速查", "Cheat Sheet", "拼音手勢速查")
                            },
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                // 顶部方案选择器（全拼 / 九键拼音 / 小鹤双拼 26键 / 小鹤双拼 14键）
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val builtinItems = listOf(
                        InputScheme.RIME_PINYIN to tr("全拼", "Full Pinyin", "全拼"),
                        InputScheme.RIME_T9_PINYIN to tr("九键拼音", "9-Key T9", "九鍵拼音"),
                        InputScheme.RIME_DOUBLE_PINYIN_FLYPY to tr("小鹤双拼", "Double Pinyin", "小鶴雙拼"),
                        InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 to tr("小鹤14键", "14-Key Flypy", "小鶴14鍵")
                    )
                    builtinItems.forEach { (scheme, label) ->
                        val selected = settings.inputScheme == scheme
                        FilterChip(
                            selected = selected,
                            onClick = { onSwitchScheme(scheme) },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                            )
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))

                PreferenceSwitchRow(
                    title = "智能词频动态调频",
                    subtitle = "根据日常选词习惯自动提升常用词句权重，整句连打更顺手",
                    checked = !(settings.fixedCandidateOrder ?: false),
                    onCheckedChange = { dynamicFreq ->
                        repository.updateSettings { it.copy(fixedCandidateOrder = !dynamicFreq) }
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tr(
                            "仅清除本地选词偏好，不删除已导入词库",
                            "Clears local selection preferences only; imported dictionaries stay intact",
                            "僅清除本機選詞偏好，不刪除已匯入詞庫"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    OutlinedButton(
                        onClick = { showClearSelectionHistoryDialog = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = tr("清除选词偏好", "Clear Preferences", "清除選詞偏好"),
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = "智能下一词联想预测",
                    subtitle = "上屏中文词句后在候选条展示高概率后续词汇与常用搭配",
                    checked = settings.predictionEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(predictionEnabled = enabled) }
                    }
                )

                if (settings.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                    Flypy14TimingPanel(refreshTick = resumeRefreshTick)
                }
            }
        }

        // 卡片 1.5：引擎内核 A/B 切换与 Engine v2 高级能力
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr(
                            "引擎内核 · ${settings.engineCoreMode.label}",
                            "Engine Core · ${settings.engineCoreMode.label}",
                            "引擎核心 · ${settings.engineCoreMode.label}"
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = settings.engineCoreMode.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    EngineCoreMode.entries.forEach { mode ->
                        val selected = settings.engineCoreMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = {
                                repository.updateSettings { it.copy(engineCoreMode = mode) }
                            },
                            label = {
                                Text(
                                    text = mode.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                            )
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("低置信空间纠错", "Low-Confidence Spatial Correction", "低信心空間糾錯"),
                    subtitle = tr(
                        "仅在 14 键边缘误触或低置信度时启用邻键热区纠错，防止高碰撞噪声",
                        "Enable adjacent-key spatial fallback only on edge taps or low confidence",
                        "僅在 14 鍵邊緣誤觸或低信心度時啟用鄰鍵熱區糾錯，避免高碰撞雜訊"
                    ),
                    checked = settings.v2SpatialCorrectionEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(v2SpatialCorrectionEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("模糊音", "Fuzzy Pinyin", "模糊音"),
                    subtitle = tr(
                        "支持平翘舌（zh/z、ch/c、sh/s）、前后鼻音与 n/l 模糊匹配",
                        "Match common fuzzy initials/finals (z/zh, c/ch, s/sh, n/l, an/ang, en/eng, in/ing)",
                        "支援平翹舌、前後鼻音與 n/l 模糊比對"
                    ),
                    checked = settings.v2FuzzyPinyinEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings {
                            it.copy(
                                v2FuzzyPinyinEnabled = enabled,
                                v2FuzzyPinyinMask = if (enabled && it.v2FuzzyPinyinMask == 0) 0x7F else if (!enabled) 0 else it.v2FuzzyPinyinMask
                            )
                        }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("Qwen3.5 L2 深语义仲裁", "Qwen3.5 L2 Semantic Arbiter", "Qwen3.5 L2 深語意仲裁"),
                    subtitle = tr(
                        "仅 4 字以上长句且首选分差接近时调用本地 Qwen3.5 批打分，默认落第 2 位防跳动",
                        "Invoke local Qwen3.5 batch log-prob arbiter on ambiguous 4+ char sentences (slot-1 safe)",
                        "僅 4 字以上長句且首選分差接近時呼叫本機 Qwen3.5 批打分，預設落第 2 位防跳動"
                    ),
                    checked = settings.v2L2ArbiterEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(v2L2ArbiterEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("本地脱敏错例飞轮", "Local Sanitized Replay Flywheel", "本機去識別錯例飛輪"),
                    subtitle = tr(
                        "仅在本地脱敏记录翻页选词与 5 秒撤回改错样本，无痕/密码框严格零采集",
                        "Record sanitized local correction samples for evaluation; strictly blocked in incognito/passwords",
                        "僅於本機去識別記錄翻頁選詞與 5 秒復原改錯樣本，無痕/密碼欄嚴格零採集"
                    ),
                    checked = settings.v2ReplayCollectorEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(v2ReplayCollectorEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("可选云候选（默认关）", "Optional Cloud Candidates (Off)", "可選雲候選（預設關）"),
                    subtitle = tr(
                        "仅发送脱敏拼音串，180ms 超时兜底，无痕与密码框硬件级阻断",
                        "Opt-in sanitized pinyin-only cloud fallback (180ms timeout; hard-blocked in incognito/passwords)",
                        "僅傳送去識別拼音串，180ms 逾時兜底，無痕與密碼欄嚴格阻斷"
                    ),
                    checked = settings.v2CloudCandidatesEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(v2CloudCandidatesEnabled = enabled) }
                    }
                )
            }
        }

        // 卡片 2：通用打字键盘
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val cardLang = LocalAppLanguage.current
                Text(
                    text = tr("通用打字键盘与英文智能输入", "General Typing & Smart English", "一般打字鍵盤與英文智慧輸入"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                PreferenceSwitchRow(
                    title = tr("EN 英文句首与 I 自动大写", "English Smart Auto-Capitalization", "EN 英文句首與 I 自動大寫"),
                    subtitle = tr(
                        "在普通文本输入框首、换行后及「. / ! / ? 」后自动启用单次大写（自动跳过密码/网址/邮箱/代码框）",
                        "Auto-enable one-shot Shift at the start of text fields, new lines, and after \". \", \"! \", or \"? \" (skips URLs, emails & code)",
                        "在一般文字輸入框首、換行後及「. / ! / ? 」後自動啟用單次大寫（自動跳過密碼/網址/信箱/程式碼框）"
                    ),
                    checked = settings.englishAutoCap,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(englishAutoCap = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("EN 英文缩写与高频拼写纠错", "English Contractions & Typo Autocorrect", "EN 英文縮寫與高頻拼寫糾錯"),
                    subtitle = tr(
                        "空格自动补全 im→I'm、dont→don't、i→I 及 teh→the 等错词；误改后紧按一次退格立即还原",
                        "Auto-fix contractions (im→I'm, dont→don't, i→I) & common typos (teh→the) on Space; press Backspace once to undo immediately",
                        "空白鍵自動補全 im→I'm、dont→don't、i→I 及 teh→the 等錯詞；誤改後緊按一次退格立即還原"
                    ),
                    checked = settings.englishAutoCorrect,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(englishAutoCorrect = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("EN 英文模式词库联想", "English Word Suggestions", "EN 英文模式詞庫聯想"),
                    subtitle = tr(
                        "切换至英文模式输入 ≥2 个字母时，预测栏自动提供常用英文单词补全",
                        "Show instant English word completions in the suggestion strip as you type",
                        "切換至英文模式輸入 ≥2 個字母時，預測欄自動提供常用英文單字補全"
                    ),
                    checked = settings.englishModeWordSuggestionEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(englishModeWordSuggestionEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("打字面板默认开启中文", "Default QWERTY to Chinese Mode", "打字面板預設開啟中文"),
                    subtitle = tr(
                        "未开启“记忆上一次键盘模式”时默认进入中文状态（长按空格或顶栏中/英可随时切换）",
                        "Start QWERTY in Chinese when mode memory is off (tap EN/中 or hold Space anytime to toggle)",
                        "未開啟「記憶上一次鍵盤模式」時預設進入中文狀態（長按空白鍵或頂欄中/英可隨時切換）"
                    ),
                    checked = settings.flypyEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(flypyEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("顶部独立数字行 (1–0)", "Dedicated Top Number Row (1–0)", "頂部獨立數字列 (1–0)"),
                    subtitle = tr(
                        "默认关闭（Q–P 长按直输 1–0）；开启后在字母区上方显示独立数字行",
                        "Show a 5th row of number keys above Q–P (when off, swipe up or hold Q–P for 1–0)",
                        "預設關閉（Q–P 長按直輸 1–0）；開啟後在字母區上方顯示獨立數字列"
                    ),
                    checked = settings.qwertyShowNumberRow,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(qwertyShowNumberRow = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("上滑回退键清空输入框", "Swipe Up on Backspace to Clear All", "上滑退格鍵清空輸入框"),
                    subtitle = tr(
                        "默认关闭（上滑回退键为撤回上屏）；开启后在 26 键与九键回退键上滑直接清空当前输入框，清空后仍可撤回",
                        "When off, swiping up on Backspace undoes last commit; when on, clears the input box (still undoable)",
                        "預設關閉（上滑退格鍵為復原上屏）；開啟後在退格鍵上滑直接清空輸入框"
                    ),
                    checked = settings.backspaceSwipeUpClearEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(backspaceSwipeUpClearEnabled = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                val currentLiftLevel = settings.keyboardLiftLevel.coerceIn(
                    KeyboardMetrics.MIN_LIFT_LEVEL,
                    KeyboardMetrics.MAX_LIFT_LEVEL
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "${tr("底部垫高", "Bottom Cushion Lift", "底部墊高")} · ${KeyboardMetrics.labelForLiftLevel(currentLiftLevel)}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = tr(
                                    "在键盘底部增加防误触留白托起按键区，所有面板同步生效",
                                    "Raise the keyboard comfortably above your chin bezel without stretching keys",
                                    "在鍵盤底部增加防誤觸留白托起按鍵區，所有面板同步生效"
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (currentLiftLevel != KeyboardMetrics.DEFAULT_LIFT_LEVEL) {
                            TextButton(
                                onClick = {
                                    repository.updateSettings {
                                        it.copy(
                                            keyboardHeightMode = KeyboardHeightMode.LIFT,
                                            keyboardLiftLevel = KeyboardMetrics.DEFAULT_LIFT_LEVEL
                                        )
                                    }
                                }
                            ) { Text(tr("恢复默认", "Reset", "恢復預設"), fontSize = 12.sp) }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        KeyboardMetrics.ALL_LIFT_LEVELS.forEach { level ->
                            val selected = level == currentLiftLevel
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    repository.updateSettings {
                                        it.copy(
                                            keyboardHeightMode = KeyboardHeightMode.LIFT,
                                            keyboardLiftLevel = level
                                        )
                                    }
                                },
                                label = { Text(KeyboardMetrics.labelForLiftLevel(level), fontSize = 12.sp, maxLines = 1) },
                                modifier = Modifier.weight(1f),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("按键按下气泡放大预览", "Key-Press Magnifier Popup", "按鍵按下氣泡放大預覽"),
                    subtitle = tr(
                        "按下字母或符号键时在键帽上方浮现放大预览气泡",
                        "Show tactile callout bubble above keys on press",
                        "按下字母或符號鍵時在鍵帽上方浮現放大預覽氣泡"
                    ),
                    checked = settings.qwertyKeyPopupPreview,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(qwertyKeyPopupPreview = enabled) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "${tr("键帽角标显示", "Secondary Keycap Badges", "鍵帽角標顯示")}（${AppStrings.keycapBadgeModeLabel(settings.keycapBadgeMode, cardLang)}）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = tr(
                            "自定义键帽顶部提示内容；选择「隐藏角标」后字母自动居中复原，不留顶空",
                            "Choose whether secondary symbols show on keycaps or hide for ultra-clean centered letters",
                            "自訂鍵帽頂部提示內容；選擇「隱藏角標」後字母自動置中復原"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        KeycapBadgeMode.entries.forEach { mode ->
                            val selected = settings.keycapBadgeMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    repository.updateSettings { it.copy(keycapBadgeMode = mode) }
                                },
                                label = { Text(AppStrings.keycapBadgeModeLabel(mode, cardLang), fontSize = 12.sp, maxLines = 1) },
                                modifier = Modifier.weight(1f),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = tr("输入框算式自动提示", "Inline Math Calculator", "輸入框算式自動提示"),
                    subtitle = tr(
                        "在光标前输入如 125*8= 等合法算式时，预测栏自动浮现计算结果，点击直出",
                        "Type an expression like 125*8= to see and insert the instant math result",
                        "在游標前輸入如 125*8= 等算式時，預測欄自動浮現計算結果，點擊直出"
                    ),
                    checked = settings.passiveCalculatorEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(passiveCalculatorEnabled = enabled) }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
    }

    if (showCheatSheetDialog) {
        val (dialogTitle, tips) = "${settings.inputScheme.label} 手势速查" to listOf(
            "整句连打：连续输入全拼、九键 T9 或小鹤双拼（26 键 / 14 键），空格上屏首选",
            "14 键精准输入：点按双键由引擎整句消歧，左滑/右滑直接输入左/右精确字母",
            "空格滑移与中英：长按空格切中/英，左右滑动空格移动光标",
            "26 键上滑 / 长按：上滑字母键出快捷符号，长按 Q–P 出数字 1–0",
            "编辑与撤回：长按 A/X/C/V 全选/剪切/复制/粘贴；上滑 I 撤回上屏"
        )
        AlertDialog(
            onDismissRequest = { showCheatSheetDialog = false },
            title = { Text(dialogTitle) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    tips.forEach { tip ->
                        Text(
                            text = "• $tip",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 18.sp
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCheatSheetDialog = false }) { Text("知道了") }
            }
        )
    }

    if (showClearSelectionHistoryDialog) {
        val clearedToast = tr(
            "已清除本地选词偏好",
            "Local selection preferences cleared",
            "已清除本機選詞偏好"
        )
        val notReadyToast = tr(
            "选词历史尚未初始化，请稍后重试",
            "Selection history is not initialized yet. Please try again later.",
            "選詞歷史尚未初始化，請稍後重試"
        )
        AlertDialog(
            onDismissRequest = { showClearSelectionHistoryDialog = false },
            title = {
                Text(tr("清除选词偏好", "Clear Selection Preferences", "清除選詞偏好"))
            },
            text = {
                Text(
                    text = tr(
                        "确定要清除本地记录的选词偏好与调频历史吗？此操作仅重置自学习选词偏好，不会删除已导入的通讯录、Gboard 或其他自定义词库。",
                        "Clear locally learned selection preferences? This only resets learned candidate preferences and will not delete imported contacts, Gboard, or custom dictionaries.",
                        "確定要清除本機記錄的選詞偏好與調頻歷史嗎？此操作僅重設自學習選詞偏好，不會刪除已匯入的通訊錄、Gboard 或其他自訂詞庫。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearSelectionHistoryDialog = false
                        val cleared = runCatching {
                            val engine = TypeFreeApp.instance.rimeInputEngine
                            val history = engine.selectionHistory
                            if (history != null) {
                                history.clear()
                                engine.freezeCandidates()
                                true
                            } else {
                                false
                            }
                        }.getOrDefault(false)
                        Toast.makeText(
                            context,
                            if (cleared) clearedToast else notReadyToast,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Text(tr("确认清除", "Clear", "確認清除"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearSelectionHistoryDialog = false }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }
}

@Composable
private fun KeyboardGestureAndSnippetsPane(
    repository: AppRepository,
    settings: AppSettings,
    activeSchemaId: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 26 键上滑 / 长按自定义
        KeyGestureCustomizerCard(
            repository = repository,
            settings = settings
        )

        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun KeyboardDictionaryPane(
    repository: AppRepository,
    settings: AppSettings,
    rimeDeployState: RimeDeploymentState,
    metadataVersion: Long
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val statsRev by repository.dailyStatsRevision.collectAsStateWithLifecycle()
    val allSnapshot = remember(settings, statsRev) {
        repository.computeInsightsSnapshot(StatsTimeRange.ALL)
    }
    val activeSchemeKey = remember(settings.inputScheme) {
        SchemeStatsKeys.fromInputScheme(settings.inputScheme, isChineseMode = true)
    }
    val mainSchemeStat = remember(allSnapshot.schemeShares, activeSchemeKey) {
        allSnapshot.schemeShares.firstOrNull { it.key == activeSchemeKey && it.chars > 0 }
            ?: allSnapshot.schemeShares.maxByOrNull { it.chars }
    }
    val primarySchemeLabel = mainSchemeStat?.displayName ?: SchemeStatsKeys.displayNameForKey(activeSchemeKey)
    val primarySchemeChars = mainSchemeStat?.chars ?: allSnapshot.keyChars
    val personalPredictionCount = allSnapshot.personalBigramCount + allSnapshot.personalTrigramCount
    val isDeployingRime = rimeDeployState is RimeDeploymentState.Deploying
    val readyRimeState = rimeDeployState as? RimeDeploymentState.Ready
    val hasFullIce = readyRimeState?.hasFullRimeIce ?: rimeDataManager.hasFullRimeIceDictionary()
    val hasExtIce = readyRimeState?.hasExtRimeIce ?: rimeDataManager.hasExtRimeIceDictionary()
    val hasTencentIce = readyRimeState?.hasTencentRimeIce ?: rimeDataManager.hasTencentRimeIceDictionary()
    val activeGrammarId = readyRimeState?.activeGrammarModelId ?: rimeDataManager.installedGrammarModelId()
    val hasInstalledGrammar = !activeGrammarId.isNullOrBlank()
    val installedGrammarDisplayName = remember(activeGrammarId) {
        activeGrammarId?.let { id ->
            RimeDataManager.GRAMMAR_MODEL_PRESETS.firstOrNull { it.id == id }?.displayName ?: id
        }
    }
    val flypy14GrammarMode by rimeDataManager.flypy14GrammarMode.collectAsStateWithLifecycle()
    var isUpdatingFlypy14GrammarMode by remember { mutableStateOf(false) }
    var flypy14GrammarError by remember { mutableStateOf<String?>(null) }
    var pendingGrammarUninstallName by remember { mutableStateOf<String?>(null) }
    var pendingNeuralUninstallName by remember { mutableStateOf<String?>(null) }
    var showConfirmRemoveTencentDialog by remember { mutableStateOf(false) }
    var showConfirmRestoreDefaultRimeDialog by remember { mutableStateOf(false) }
    val isGrammarBusy = isDeployingRime || isUpdatingFlypy14GrammarMode
    LaunchedEffect(hasInstalledGrammar) {
        if (!hasInstalledGrammar) {
            flypy14GrammarError = null
        }
    }
    val activeNeuralId = readyRimeState?.activeNeuralModelId ?: rimeDataManager.installedNeuralModelId()
    val installedNeuralDisplayName = remember(activeNeuralId) {
        activeNeuralId?.let { id ->
            RimeDataManager.NEURAL_MODEL_PRESETS.firstOrNull { it.id == id }?.displayName ?: id
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 扩展词库导入器（Gboard / .scel / .dict.yaml / .txt）与纯本地通讯录人名
        UserLexiconManagementCard(
            repository = repository,
            rimeDeployState = rimeDeployState,
            metadataVersion = metadataVersion
        )

        // 轻量级端侧输入资产卡（主方案累计字数 / 私人 L2 联想记忆 / 短语省字）
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = ContinuousRoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.52f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "本机输入资产",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "端侧纯数字累计",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    KeyboardAssetMetricTile(
                        label = "${primarySchemeLabel}累计",
                        value = SetupStatsHelper.formatCharCount(primarySchemeChars),
                        unit = "字",
                        modifier = Modifier.weight(1f)
                    )
                    KeyboardAssetMetricTile(
                        label = "L2 私人联想",
                        value = SetupStatsHelper.formatCharCount(personalPredictionCount),
                        unit = "条",
                        modifier = Modifier.weight(1f)
                    )
                    KeyboardAssetMetricTile(
                        label = "短语省字",
                        value = SetupStatsHelper.formatCharCount(allSnapshot.snippetSavedChars),
                        unit = "字",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // 离线语法模型卡片 (librime-octagram)
        val recommendedGrammar = RimeDataManager.GRAMMAR_MODEL_PRESETS.first()
        val recommendedPartial = remember(metadataVersion, rimeDeployState, recommendedGrammar.id) {
            rimeDataManager.grammarPartialProgress(recommendedGrammar)
        }
        val grammarDeployingState = (rimeDeployState as? RimeDeploymentState.Deploying)?.takeIf {
            isUpdatingFlypy14GrammarMode ||
                it.message.contains("语法") ||
                it.message.contains("八元组") ||
                it.message.contains("14键") ||
                it.message.contains("14 键")
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.dp,
                if (hasInstalledGrammar) {
                    TypeFreeEmerald.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.52f)
                }
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "离线语法模型 (librime-octagram)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (hasInstalledGrammar) {
                                when (flypy14GrammarMode) {
                                    Flypy14GrammarMode.STANDARD ->
                                        "全拼 / 26键 / 14键(标准) / T9 已启用离线语法模型"
                                    Flypy14GrammarMode.LIGHT ->
                                        "全拼 / 26键 / 14键(轻干预) / T9 已启用离线语法模型"
                                    Flypy14GrammarMode.OFF ->
                                        "全拼 / 26键 / T9 已启用离线语法模型（14键已停用）"
                                }
                            } else {
                                "本地离线运行，用于全拼 / 26键 / 14键 / T9 整句选词与多键消歧"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (hasInstalledGrammar) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = TypeFreeEmerald.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = "已启用",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = TypeFreeEmerald,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                if (grammarDeployingState != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Text(
                                    text = grammarDeployingState.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            LinearProgressIndicator(
                                progress = { grammarDeployingState.progress.coerceIn(0.02f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                if (!hasInstalledGrammar) {
                    Button(
                        onClick = {
                            scope.launch {
                                try {
                                    rimeDataManager.downloadGrammarModel(recommendedGrammar)
                                    Toast.makeText(
                                        context,
                                        "✓ 已启用「${recommendedGrammar.displayName}」",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    Toast.makeText(
                                        context,
                                        "语法模型下载失败: ${e.message ?: "请检查网络"}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        },
                        enabled = !isGrammarBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        val quickLabel = if (recommendedPartial != null) {
                            "继续启用推荐轻量模型 (${recommendedGrammar.sizeLabel} · ${(recommendedPartial * 100).toInt()}%)"
                        } else {
                            "一键启用推荐轻量模型 (${recommendedGrammar.sizeLabel} · 秒装体验)"
                        }
                        Text(
                            text = quickLabel,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                } else {
                    Flypy14GrammarModeControl(
                        selectedMode = flypy14GrammarMode,
                        enabled = !isGrammarBusy,
                        isUpdating = isUpdatingFlypy14GrammarMode && grammarDeployingState == null,
                        errorMessage = flypy14GrammarError,
                        onSelectMode = { targetMode ->
                            if (targetMode == flypy14GrammarMode || isGrammarBusy) return@Flypy14GrammarModeControl
                            scope.launch {
                                isUpdatingFlypy14GrammarMode = true
                                flypy14GrammarError = null
                                try {
                                    when (val result = rimeDataManager.setFlypy14GrammarMode(targetMode)) {
                                        is RimeDeploymentState.Ready -> {
                                            Toast.makeText(
                                                context,
                                                "✓ 小鹤双拼 14 键语法已设为「${flypy14GrammarModeLabel(targetMode)}」",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }

                                        is RimeDeploymentState.Error -> {
                                            val reason = result.message.ifBlank { "配置未生效，请重试" }
                                            flypy14GrammarError = "切换失败：$reason"
                                            Toast.makeText(context, "14 键语法切换失败：$reason", Toast.LENGTH_LONG).show()
                                        }

                                        else -> {
                                            val reason = "引擎尚未就绪，请稍后重试"
                                            flypy14GrammarError = "切换未完成：$reason"
                                            Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    val reason = e.message?.takeIf { it.isNotBlank() } ?: "请稍后重试"
                                    flypy14GrammarError = "切换失败：$reason"
                                    Toast.makeText(context, "14 键语法切换失败：$reason", Toast.LENGTH_LONG).show()
                                } finally {
                                    isUpdatingFlypy14GrammarMode = false
                                }
                            }
                        }
                    )
                }

                if (hasInstalledGrammar) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                    Text(
                        text = tr("全局语法模型（全方案共用）", "Global Grammar Models (All Schemes)", "全域語法模型（全方案共用）"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                RimeDataManager.GRAMMAR_MODEL_PRESETS.forEach { preset ->
                    val isInstalled = activeGrammarId == preset.id
                    val partialProgress = remember(metadataVersion, rimeDeployState, preset.id) {
                        if (isInstalled) null else rimeDataManager.grammarPartialProgress(preset)
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (isInstalled) {
                            TypeFreeEmerald.copy(alpha = 0.08f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isInstalled) TypeFreeEmerald.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = preset.sizeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (preset.badge.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        ) {
                                            Text(
                                                text = preset.badge,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 10.sp,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = preset.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 16.sp
                                )
                            }
                            if (isInstalled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = TypeFreeEmerald.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = tr("已安装", "Installed", "已安裝"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = TypeFreeEmerald,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    )
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                rimeDataManager.downloadGrammarModel(preset)
                                                Toast.makeText(
                                                    context,
                                                    "✓ 已启用「${preset.displayName}」",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } catch (e: Exception) {
                                                if (e is CancellationException) throw e
                                                Toast.makeText(
                                                    context,
                                                    "语法模型下载失败: ${e.message ?: "请检查网络"}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    },
                                    enabled = !isGrammarBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    val actionLabel = if (partialProgress != null) {
                                        "继续 ${(partialProgress * 100).toInt()}%"
                                    } else {
                                        "安装"
                                    }
                                    Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                if (hasInstalledGrammar) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.28f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = tr("全局卸载语法模型", "Global Grammar Uninstall", "全域解除安裝語法模型"),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = tr(
                                        "将删除本地模型文件并影响全拼 / 26 键 / 14 键 / T9；仅需关闭 14 键请在上方选「停用」",
                                        "Deletes the local model for all schemes. To disable 14-key only, select Off above.",
                                        "將刪除本機模型檔並影響全拼 / 26 鍵 / 14 鍵 / T9；僅需關閉 14 鍵請在上方選「停用」"
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 15.sp
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    pendingGrammarUninstallName = installedGrammarDisplayName ?: activeGrammarId
                                },
                                enabled = !isGrammarBusy,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = tr("全局卸载", "Uninstall", "全域移除"),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }

        // 端侧神经整句重排模型 (chinese-ime-lm · Apache-2.0 · 纯 C++17 ARM64 NEON)
        val recommendedNeural = RimeDataManager.NEURAL_MODEL_PRESETS.first()
        var neuralReloadTick by remember { mutableIntStateOf(0) }
        val isNeuralRuntimeLoaded = remember(activeNeuralId, metadataVersion, rimeDeployState, neuralReloadTick) {
            NeuralRerankerBridge.isLoaded()
        }
        val isSlotIndexLoaded = remember(activeNeuralId, metadataVersion, neuralReloadTick) {
            Flypy14SlotCharIndex.shared.isLoaded
        }
        val neuralLoadError = remember(activeNeuralId, isNeuralRuntimeLoaded, neuralReloadTick) {
            if (isNeuralRuntimeLoaded) "" else NeuralRerankerBridge.lastLoadError()
        }
        val neuralDiag = remember(activeNeuralId, metadataVersion, neuralReloadTick) {
            TypeFreeApp.instance.rimeInputEngine.neuralDiagnostics
        }
        val isDynamicFreqPaused = settings.fixedCandidateOrder == true
        val recommendedNeuralPartial = remember(metadataVersion, rimeDeployState, recommendedNeural.id) {
            rimeDataManager.neuralPartialProgress(recommendedNeural)
        }
        val neuralDeployingState = (rimeDeployState as? RimeDeploymentState.Deploying)?.takeIf {
            it.message.contains("神经重排模型")
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.dp,
                if (!activeNeuralId.isNullOrBlank() && isNeuralRuntimeLoaded && !isDynamicFreqPaused) {
                    TypeFreeEmerald.copy(alpha = 0.45f)
                } else if (!activeNeuralId.isNullOrBlank()) {
                    TypeFreeAmber.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.52f)
                }
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "端侧神经整句重排模型 (Apache-2.0)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when {
                                activeNeuralId.isNullOrBlank() ->
                                    "仅 8 MB 即可专治 14 键/T9 长句语义不通（搭配 10 MB 八股文，无需 365 MB 万象），纯离线零上传"
                                isDynamicFreqPaused ->
                                    "已关闭「智能词频动态调频」，神经整句重排已按固定顺序策略暂停；重新开启即可恢复生效"
                                !isNeuralRuntimeLoaded -> {
                                    val errSuffix = if (neuralLoadError.isNotBlank()) "（$neuralLoadError）" else ""
                                    "模型文件已就绪但尚未加载到内存$errSuffix，点击下方「重新加载」立即激活"
                                }
                                else -> {
                                    val slotHint = if (isSlotIndexLoaded) "14键字表就绪" else "14键字表加载中"
                                    val hitHint = if (neuralDiag.beamSuccessCount > 0) {
                                        " · 已纠偏 ${neuralDiag.beamSuccessCount} 次 (${neuralDiag.lastBeamLatencyMs}ms)"
                                    } else {
                                        ""
                                    }
                                    "ARM64 NEON 运行中 · $slotHint$hitHint · 仅重排整句，100% 保护词典热词"
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!activeNeuralId.isNullOrBlank()) {
                        val badgeColor = if (isNeuralRuntimeLoaded && !isDynamicFreqPaused) TypeFreeEmerald else TypeFreeAmber
                        val badgeLabel = when {
                            isDynamicFreqPaused -> "已暂停"
                            isNeuralRuntimeLoaded -> "运行中"
                            else -> "未加载"
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = badgeColor.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                if (!activeNeuralId.isNullOrBlank() && (!isNeuralRuntimeLoaded || !isSlotIndexLoaded)) {
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                val (slotOk, modelOk) = withContext(Dispatchers.IO) {
                                    val s = Flypy14SlotCharIndex.shared.loadFromContextAssets(context)
                                    val m = rimeDataManager.syncNeuralRerankerRuntime()
                                    s to m
                                }
                                neuralReloadTick++
                                val err = NeuralRerankerBridge.lastLoadError()
                                Toast.makeText(
                                    context,
                                    if (modelOk && slotOk) "✓ 神经重排与 14 键字表已重新加载"
                                    else "重载状态: 模型=$modelOk 字表=$slotOk ${err.take(40)}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("重新加载神经重排运行态", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                if (neuralDeployingState != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Text(
                                    text = neuralDeployingState.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            LinearProgressIndicator(
                                progress = { neuralDeployingState.progress.coerceIn(0.02f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                if (activeNeuralId.isNullOrBlank()) {
                    Button(
                        onClick = {
                            scope.launch {
                                try {
                                    rimeDataManager.downloadNeuralModel(recommendedNeural)
                                    Toast.makeText(
                                        context,
                                        "✓ 已启用「${recommendedNeural.displayName}」",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } catch (e: Exception) {
                                    Toast.makeText(
                                        context,
                                        "神经重排模型下载失败: ${e.message ?: "请检查网络"}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        val quickLabel = if (recommendedNeuralPartial != null) {
                            "继续启用推荐神经重排 (${recommendedNeural.sizeLabel} · ${(recommendedNeuralPartial * 100).toInt()}%)"
                        } else {
                            "一键启用推荐神经重排 (${recommendedNeural.sizeLabel} · 秒装免重编译)"
                        }
                        Text(
                            text = quickLabel,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                RimeDataManager.NEURAL_MODEL_PRESETS.forEach { preset ->
                    val isInstalled = activeNeuralId == preset.id
                    val partialProgress = remember(metadataVersion, rimeDeployState, preset.id) {
                        if (isInstalled) null else rimeDataManager.neuralPartialProgress(preset)
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (isInstalled) {
                            TypeFreeEmerald.copy(alpha = 0.08f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isInstalled) TypeFreeEmerald.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = preset.sizeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (preset.badge.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        ) {
                                            Text(
                                                text = preset.badge,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 10.sp,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = preset.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 16.sp
                                )
                            }
                            if (isInstalled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = TypeFreeEmerald.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = tr("已安装", "Installed", "已安裝"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = TypeFreeEmerald,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    )
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                rimeDataManager.downloadNeuralModel(preset)
                                                Toast.makeText(
                                                    context,
                                                    "✓ 已启用「${preset.displayName}」",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    context,
                                                    "神经重排模型下载失败: ${e.message ?: "请检查网络"}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    },
                                    enabled = !isDeployingRime,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    val actionLabel = if (partialProgress != null) {
                                        "继续 ${(partialProgress * 100).toInt()}%"
                                    } else {
                                        "安装"
                                    }
                                    Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                if (!activeNeuralId.isNullOrBlank()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.28f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = tr("全局卸载神经模型", "Global Neural Uninstall", "全域解除安裝神經模型"),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = tr(
                                        "将停用并删除本地神经重排权重文件，需重新下载才能恢复",
                                        "Disables and deletes the local neural reranker model file.",
                                        "將停用並刪除本機神經重排權重檔，需重新下載才能恢復"
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 15.sp
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    pendingNeuralUninstallName = installedNeuralDisplayName ?: activeNeuralId
                                },
                                enabled = !isDeployingRime,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = tr("全局卸载", "Uninstall", "全域移除"),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }

                Text(
                    text = NeuralRerankerPolicy.DEFAULT_ATTRIBUTION,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                    fontSize = 10.sp,
                    lineHeight = 14.sp
                )
            }
        }

        // 全拼 / 九键拼音 / 小鹤双拼(26键/14键)：雾凇拼音词库管理
        Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.52f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "雾凇拼音词库管理 (rime-ice)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "已内置中英混输与 8,200+ 本地高频联想；按需下载完整雾凇扩展词库与腾讯词向量",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        val statusText = when (val st = rimeDeployState) {
                            is RimeDeploymentState.Idle -> "Rime 引擎：待部署"
                            is RimeDeploymentState.Deploying -> st.message
                            is RimeDeploymentState.Ready -> {
                                val parts = buildList {
                                    add(
                                        when {
                                            st.hasFullRimeIce && st.hasExtRimeIce -> "完整雾凇 (base+ext+others)"
                                            st.hasFullRimeIce -> "雾凇基础完整版"
                                            else -> "内置精简词库"
                                        }
                                    )
                                    if (st.hasTencentRimeIce) add("腾讯词库")
                                    if (!st.activeGrammarModelId.isNullOrBlank()) {
                                        val gName = RimeDataManager.GRAMMAR_MODEL_PRESETS
                                            .firstOrNull { it.id == st.activeGrammarModelId }
                                            ?.displayName ?: st.activeGrammarModelId
                                        val flypy14Tag = when (flypy14GrammarMode) {
                                            Flypy14GrammarMode.STANDARD -> " · 14键标准"
                                            Flypy14GrammarMode.LIGHT -> " · 14键轻干预"
                                            Flypy14GrammarMode.OFF -> " · 14键停用"
                                        }
                                        add("语法:$gName$flypy14Tag")
                                    }
                                }
                                "Rime 就绪：${parts.joinToString(" · ")} (${st.wordCount} 词条)"
                            }
                            is RimeDeploymentState.Error -> "Rime 状态：${st.message}"
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (isDeployingRime) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (rimeDeployState is RimeDeploymentState.Error) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                            if (rimeDeployState is RimeDeploymentState.Deploying) {
                                LinearProgressIndicator(
                                    progress = { rimeDeployState.progress.coerceIn(0.02f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                try {
                                    val ready = rimeDataManager.downloadFullRimeIceDictionary()
                                    val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                    Toast.makeText(context, "✓ 完整雾凇扩展词库已部署 ($count 词条)", Toast.LENGTH_LONG).show()
                                } catch (e: Exception) {
                                    Toast.makeText(context, "雾凇词库下载失败: ${e.message ?: "请检查网络"}", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = if (hasFullIce && hasExtIce) {
                                "更新完整雾凇扩展词库 (${RimeDataManager.RIME_ICE_RELEASE_TAG} · base + ext + others)"
                            } else {
                                "下载完整雾凇扩展词库 (${RimeDataManager.RIME_ICE_RELEASE_TAG} · base + ext + others)"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            if (hasTencentIce) {
                                showConfirmRemoveTencentDialog = true
                            } else {
                                scope.launch {
                                    try {
                                        val ready = rimeDataManager.downloadTencentRimeIceDictionary()
                                        val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                        Toast.makeText(context, "✓ 腾讯词向量扩展库已部署 ($count 词条)", Toast.LENGTH_LONG).show()
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "腾讯词库操作失败: ${e.message ?: "请检查网络"}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = if (hasTencentIce) {
                                "已安装腾讯词向量扩展库 · 点击卸载"
                            } else {
                                "可选追加：腾讯词向量扩展库 (tencent · ~17 MB，含海量口语词)"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                    OutlinedButton(
                        onClick = { showConfirmRestoreDefaultRimeDialog = true },
                        enabled = !isDeployingRime,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = tr(
                                "恢复默认雾凇词库（清空自定义扩展词库）",
                                "Restore Default Rime-Ice (Clears Custom Lexicons)",
                                "恢復預設霧凇詞庫（清空自訂擴充詞庫）"
                            ),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

        Spacer(modifier = Modifier.height(10.dp))
    }

    pendingGrammarUninstallName?.let { modelName ->
        AlertDialog(
            onDismissRequest = { pendingGrammarUninstallName = null },
            title = { Text(tr("确认全局卸载语法模型", "Uninstall Grammar Model?", "確認全域解除安裝語法模型")) },
            text = {
                Text(
                    text = tr(
                        "确定要删除「$modelName」吗？此操作会全局停用全拼、26 键、14 键与 T9 的离线语法模型。若只想在 14 键停用，请改用「小鹤双拼 14 键 · 语法强度」中的「停用」。",
                        "Delete \"$modelName\"? This removes the offline grammar model globally for all schemes. To disable 14-key only, select Off in the 14-Key Grammar Strength section.",
                        "確定要刪除「$modelName」嗎？此操作會全域停用全拼、26 鍵、14 鍵與 T9 的離線語法模型。若只想在 14 鍵停用，請改用「停用」檔位。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingGrammarUninstallName = null
                        scope.launch {
                            runCatching { rimeDataManager.removeGrammarModel() }
                                .onSuccess {
                                    flypy14GrammarError = null
                                    Toast.makeText(
                                        context,
                                        "已全局卸载语法模型（全部方案均已停用）",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    Toast.makeText(context, "卸载失败: ${it.message}", Toast.LENGTH_SHORT).show()
                                }
                        }
                    }
                ) {
                    Text(
                        text = tr("确认全局卸载", "Uninstall", "確認全域移除"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingGrammarUninstallName = null }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }

    pendingNeuralUninstallName?.let { modelName ->
        AlertDialog(
            onDismissRequest = { pendingNeuralUninstallName = null },
            title = { Text(tr("确认全局卸载神经模型", "Uninstall Neural Model?", "確認全域解除安裝神經模型")) },
            text = {
                Text(
                    text = tr(
                        "确定要停用并删除「$modelName」吗？删除后本地权重文件将被移除，所有方案都将停止使用神经整句重排，后续需重新下载。",
                        "Disable and delete \"$modelName\"? The local weights file will be removed globally and must be downloaded again to re-enable.",
                        "確定要停用並刪除「$modelName」嗎？刪除後本機權重檔將被移除，所有方案都將停止使用神經整句重排。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingNeuralUninstallName = null
                        scope.launch {
                            runCatching { rimeDataManager.removeNeuralModel() }
                                .onSuccess {
                                    Toast.makeText(context, "已停用并删除神经重排模型", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    Toast.makeText(context, "停用失败: ${it.message}", Toast.LENGTH_SHORT).show()
                                }
                        }
                    }
                ) {
                    Text(
                        text = tr("确认全局卸载", "Uninstall", "確認全域移除"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingNeuralUninstallName = null }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }

    if (showConfirmRemoveTencentDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmRemoveTencentDialog = false },
            title = { Text(tr("确认卸载腾讯词库", "Uninstall Tencent Dictionary?", "確認解除安裝騰訊詞庫")) },
            text = {
                Text(
                    text = tr(
                        "确定要卸载腾讯词向量扩展库吗？卸载后将重新部署雾凇词库，其他已导入词库保持不变。",
                        "Remove the Tencent word-vector extension dictionary? Rime-Ice will redeploy while keeping your other imported lexicons.",
                        "確定要解除安裝騰訊詞向量擴充庫嗎？移除後將重新部署霧凇詞庫，其他已匯入詞庫保持不變。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmRemoveTencentDialog = false
                        scope.launch {
                            runCatching { rimeDataManager.removeTencentRimeIceDictionary() }
                                .onSuccess {
                                    Toast.makeText(context, "已卸载腾讯词向量扩展库", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    Toast.makeText(context, "腾讯词库卸载失败: ${it.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    }
                ) {
                    Text(
                        text = tr("确认卸载", "Uninstall", "確認移除"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRemoveTencentDialog = false }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }

    if (showConfirmRestoreDefaultRimeDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmRestoreDefaultRimeDialog = false },
            title = { Text(tr("确认恢复默认词库", "Restore Default Dictionary?", "確認恢復預設詞庫")) },
            text = {
                Text(
                    text = tr(
                        "确定要恢复默认雾凇词库吗？此操作会清空所有已导入的自定义扩展词库与已下载的扩展词库文件，且无法撤销。",
                        "Restore the default Rime-Ice dictionary? This clears custom imported lexicons and downloaded extension dictionary files and cannot be undone.",
                        "確定要恢復預設霧凇詞庫嗎？此操作會清空所有已匯入的自訂擴充詞庫與已下載的擴充詞庫檔，且無法復原。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmRestoreDefaultRimeDialog = false
                        scope.launch {
                            runCatching { rimeDataManager.restoreDefaultRimeData(settings.inputScheme) }
                                .onSuccess { Toast.makeText(context, "已恢复默认雾凇词库", Toast.LENGTH_SHORT).show() }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    Toast.makeText(context, "恢复失败: ${it.message}", Toast.LENGTH_SHORT).show()
                                }
                        }
                    }
                ) {
                    Text(
                        text = tr("确认恢复", "Restore", "確認恢復"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRestoreDefaultRimeDialog = false }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }
}

private fun flypy14GrammarModeLabel(mode: Flypy14GrammarMode): String = when (mode) {
    Flypy14GrammarMode.STANDARD -> "标准"
    Flypy14GrammarMode.LIGHT -> "轻干预"
    Flypy14GrammarMode.OFF -> "停用"
}

private fun flypy14GrammarModeSummary(mode: Flypy14GrammarMode): String = when (mode) {
    Flypy14GrammarMode.STANDARD -> "仅影响 14 键：完整语法纠偏，优先整句流畅与多键消歧"
    Flypy14GrammarMode.LIGHT -> "仅影响 14 键：温和辅助消歧，更多保留词典原序"
    Flypy14GrammarMode.OFF -> "仅影响 14 键：停用 14 键语法，保留模型与全拼/26键/T9"
}

@Composable
private fun Flypy14GrammarModeControl(
    selectedMode: Flypy14GrammarMode,
    enabled: Boolean,
    isUpdating: Boolean,
    errorMessage: String?,
    onSelectMode: (Flypy14GrammarMode) -> Unit
) {
    val options = listOf(
        Flypy14GrammarMode.STANDARD,
        Flypy14GrammarMode.LIGHT,
        Flypy14GrammarMode.OFF
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "小鹤双拼 14 键 · 语法强度",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                options.forEach { mode ->
                    val selected = mode == selectedMode
                    val containerColor = when {
                        selected && enabled -> MaterialTheme.colorScheme.primary
                        selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val contentColor = when {
                        selected -> MaterialTheme.colorScheme.onPrimary
                        enabled -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    }
                    val borderColor = when {
                        selected -> containerColor
                        enabled -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                    }
                    Surface(
                        onClick = { onSelectMode(mode) },
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        color = containerColor,
                        border = BorderStroke(1.dp, borderColor)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = flypy14GrammarModeLabel(mode),
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = contentColor,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Text(
                text = flypy14GrammarModeSummary(selectedMode),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isUpdating) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.8.dp)
                    Text(
                        text = "正在应用 14 键语法强度设置…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = "$errorMessage（可重新点选恢复）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

@Composable
private fun KeyboardStatusSummaryCard(
    summary: KeyboardStatusSummary,
    appLang: AppLang
) {
    val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val activeStatusColor = if (isDarkSurface) TypeFreeEmerald else Color(0xFF0F766E)
    val warningStatusColor = if (isDarkSurface) TypeFreeAmber else Color(0xFFB45309)

    val personalizationColor = when (summary.personalizationStatus) {
        PersonalizationStatusKind.ACTIVE -> activeStatusColor
        PersonalizationStatusKind.PAUSED_INCOGNITO,
        PersonalizationStatusKind.PENDING_INIT,
        PersonalizationStatusKind.UNKNOWN -> warningStatusColor
        PersonalizationStatusKind.DISABLED_FIXED_ORDER -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val grammarColor = when (summary.grammar.kind) {
        EffectiveGrammarStatusKind.ACTIVE -> activeStatusColor
        EffectiveGrammarStatusKind.INSTALLED_DISABLED_FOR_SCHEME,
        EffectiveGrammarStatusKind.INSTALLED_DEPLOYING,
        EffectiveGrammarStatusKind.INSTALLED_NOT_READY,
        EffectiveGrammarStatusKind.PENDING_CONFIRMATION -> warningStatusColor
        EffectiveGrammarStatusKind.NOT_INSTALLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val neuralColor = when (summary.neural.kind) {
        EffectiveNeuralStatusKind.ACTIVE -> activeStatusColor
        EffectiveNeuralStatusKind.INSTALLED_PAUSED_FIXED_ORDER,
        EffectiveNeuralStatusKind.INSTALLED_ENGINE_NOT_READY,
        EffectiveNeuralStatusKind.PENDING_CONFIRMATION -> warningStatusColor
        EffectiveNeuralStatusKind.NOT_INSTALLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val labelWidth = if (appLang == AppLang.EN) 88.dp else 56.dp

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text(
                text = tr("输入状态", "Input Status", "輸入狀態"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

            KeyboardStatusSummaryRow(
                label = tr("个性化", "Personalization", "個人化"),
                value = formatPersonalizationSummary(summary.personalizationStatus, appLang),
                labelWidth = labelWidth,
                valueColor = personalizationColor
            )
            KeyboardStatusSummaryRow(
                label = tr("词库更新", "Dictionary", "詞庫更新"),
                value = formatDictionarySummary(summary.dictionary, appLang),
                labelWidth = labelWidth
            )
            KeyboardStatusSummaryRow(
                label = tr("语法模型", "Grammar", "語法模型"),
                value = formatGrammarSummary(summary.grammar, summary.inputScheme, appLang),
                labelWidth = labelWidth,
                valueColor = grammarColor
            )
            KeyboardStatusSummaryRow(
                label = tr("神经重排", "Neural", "神經重排"),
                value = formatNeuralSummary(summary.neural, appLang),
                labelWidth = labelWidth,
                valueColor = neuralColor
            )
            KeyboardStatusSummaryRow(
                label = tr("导入来源", "Sources", "匯入來源"),
                value = formatImportedSourcesSummary(summary.contacts, summary.gboard, appLang),
                labelWidth = labelWidth
            )
        }
    }
}

@Composable
private fun KeyboardStatusSummaryRow(
    label: String,
    value: String,
    labelWidth: androidx.compose.ui.unit.Dp,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(labelWidth),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun KeyboardAssetMetricTile(
    label: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.width(3.dp))
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 1.dp)
                )
            }
        }
    }
}
