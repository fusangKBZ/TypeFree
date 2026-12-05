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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.KeyboardHeightMode
import com.typefree.ime.data.KeycapBadgeMode
import com.typefree.ime.data.stats.SchemeStatsKeys
import com.typefree.ime.data.stats.StatsTimeRange
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.KeyboardMetrics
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
    val settings by repository.settings.collectAsState()
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val rimeDeployState by rimeDataManager.deploymentState.collectAsState()
    val metadataVersion by rimeDataManager.metadataVersion.collectAsState()

    val activeProfile = remember(rimeDeployState, settings.inputScheme, metadataVersion) {
        rimeDataManager.activeSchemaProfile
    }

    val isolationKind = SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN

    var activeSubTab by rememberSaveable {
        mutableIntStateOf(
            initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        )
    }
    LaunchedEffect(initialSubTab) {
        val coerced = initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        if (activeSubTab != coerced) activeSubTab = coerced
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
                        onSwitchScheme = { nextScheme ->
                            repository.updateSettings { it.copy(inputScheme = nextScheme) }
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    TypeFreeApp.instance.rimeInputEngine.setInputScheme(nextScheme)
                                }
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
    onSwitchScheme: (InputScheme) -> Unit
) {
    var showCheatSheetDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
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

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                ) {
                    Text(
                        text = "当前拼音方案：${settings.inputScheme.label}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                PreferenceSwitchRow(
                    title = "智能词频动态调频",
                    subtitle = "根据日常选词习惯自动提升常用词句权重，整句连打更顺手",
                    checked = !(settings.fixedCandidateOrder ?: false),
                    onCheckedChange = { dynamicFreq ->
                        repository.updateSettings { it.copy(fixedCandidateOrder = !dynamicFreq) }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))

                PreferenceSwitchRow(
                    title = "智能下一词联想预测",
                    subtitle = "上屏中文词句后在候选条展示高概率后续词汇与常用搭配",
                    checked = settings.predictionEnabled,
                    onCheckedChange = { enabled ->
                        repository.updateSettings { it.copy(predictionEnabled = enabled) }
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
    val statsRev by repository.dailyStatsRevision.collectAsState()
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
    val activeNeuralId = readyRimeState?.activeNeuralModelId ?: rimeDataManager.installedNeuralModelId()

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

        // 八元组语法模型卡片 (librime-octagram) —— 前置展示，10 MB 即可显著提升四方案整句准确度
        val recommendedGrammar = RimeDataManager.GRAMMAR_MODEL_PRESETS.first()
        val recommendedPartial = remember(metadataVersion, rimeDeployState, recommendedGrammar.id) {
            rimeDataManager.grammarPartialProgress(recommendedGrammar)
        }
        val grammarDeployingState = (rimeDeployState as? RimeDeploymentState.Deploying)?.takeIf {
            it.message.contains("语法模型") || it.message.contains("八元组")
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.dp,
                if (!activeGrammarId.isNullOrBlank()) {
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
                            text = "八元组语法模型 (librime-octagram)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (!activeGrammarId.isNullOrBlank()) {
                                "已针对全拼 / 26键 / 14键 / T9 独立调优参数 · 离线 mmap 零内存负担"
                            } else {
                                "离线大幅提升全拼 / 26键 / 14键 / T9 长句连打准确率（的/地/得、在/再、多键消歧）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!activeGrammarId.isNullOrBlank()) {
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

                if (activeGrammarId.isNullOrBlank()) {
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
                                    Toast.makeText(
                                        context,
                                        "语法模型下载失败: ${e.message ?: "请检查网络"}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        },
                        enabled = !isDeployingRime,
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
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            runCatching { rimeDataManager.removeGrammarModel() }
                                                .onSuccess {
                                                    Toast.makeText(context, "已停用并删除语法模型", Toast.LENGTH_SHORT).show()
                                                }
                                                .onFailure {
                                                    Toast.makeText(context, "停用失败: ${it.message}", Toast.LENGTH_SHORT).show()
                                                }
                                        }
                                    },
                                    enabled = !isDeployingRime,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("卸载", fontSize = 12.sp)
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
                                                Toast.makeText(
                                                    context,
                                                    "语法模型下载失败: ${e.message ?: "请检查网络"}",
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
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            runCatching { rimeDataManager.removeNeuralModel() }
                                                .onSuccess {
                                                    Toast.makeText(context, "已停用并删除神经重排模型", Toast.LENGTH_SHORT).show()
                                                }
                                                .onFailure {
                                                    Toast.makeText(context, "停用失败: ${it.message}", Toast.LENGTH_SHORT).show()
                                                }
                                        }
                                    },
                                    enabled = !isDeployingRime,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("卸载", fontSize = 12.sp)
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
                                        add("语法:$gName")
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
                            scope.launch {
                                try {
                                    if (hasTencentIce) {
                                        rimeDataManager.removeTencentRimeIceDictionary()
                                        Toast.makeText(context, "已卸载腾讯词向量扩展库", Toast.LENGTH_SHORT).show()
                                    } else {
                                        val ready = rimeDataManager.downloadTencentRimeIceDictionary()
                                        val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                        Toast.makeText(context, "✓ 腾讯词向量扩展库已部署 ($count 词条)", Toast.LENGTH_LONG).show()
                                    }
                                } catch (e: Exception) {
                                    Toast.makeText(context, "腾讯词库操作失败: ${e.message ?: "请检查网络"}", Toast.LENGTH_LONG).show()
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

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCatching { rimeDataManager.restoreDefaultRimeData(settings.inputScheme) }
                                    .onSuccess { Toast.makeText(context, "已恢复默认雾凇词库", Toast.LENGTH_SHORT).show() }
                                    .onFailure { Toast.makeText(context, "恢复失败: ${it.message}", Toast.LENGTH_SHORT).show() }
                            }
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("恢复默认雾凇词库（清空自定义扩展词库）", fontSize = 12.sp)
                    }
                }
            }

        Spacer(modifier = Modifier.height(10.dp))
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
