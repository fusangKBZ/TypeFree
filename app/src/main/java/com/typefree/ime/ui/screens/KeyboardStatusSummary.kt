package com.typefree.ime.ui.screens

import com.typefree.core.ime.lexicon.UserLexiconDescriptor
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import com.typefree.ime.data.InputScheme
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.ime.engine.Flypy14GrammarMode
import com.typefree.ime.ime.engine.GrammarModelPolicy
import com.typefree.ime.ime.engine.NeuralRerankerPolicy
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class KeyboardDeploymentKind {
    IDLE,
    DEPLOYING,
    READY,
    ERROR
}

enum class PersonalizationStatusKind {
    ACTIVE,
    PAUSED_INCOGNITO,
    DISABLED_FIXED_ORDER,
    PENDING_INIT,
    UNKNOWN
}

enum class DictionaryTier {
    FULL_WITH_EXT,
    FULL_BASE,
    BUILTIN_COMPACT,
    UNKNOWN
}

enum class EffectiveGrammarStatusKind {
    NOT_INSTALLED,
    ACTIVE,
    INSTALLED_DISABLED_FOR_SCHEME,
    INSTALLED_DEPLOYING,
    INSTALLED_NOT_READY,
    PENDING_CONFIRMATION
}

enum class EffectiveNeuralStatusKind {
    NOT_INSTALLED,
    ACTIVE,
    INSTALLED_PAUSED_FIXED_ORDER,
    INSTALLED_ENGINE_NOT_READY,
    PENDING_CONFIRMATION
}

/**
 * Privacy-safe aggregate counts for a single imported lexicon source.
 * Never carries contact names, word samples, file paths, or lexicon titles.
 */
data class LexiconSourceAggregate(
    val lexiconCount: Int = 0,
    val enabledLexiconCount: Int = 0,
    val totalWordCount: Int = 0,
    val enabledWordCount: Int = 0
) {
    val hasAny: Boolean
        get() = lexiconCount > 0 || totalWordCount > 0

    val isEnabled: Boolean
        get() = enabledLexiconCount > 0 && enabledWordCount > 0
}

/**
 * Snapshot of existing disk metadata read on `Dispatchers.IO`.
 * Only aggregates existing Rime/lexicon metadata without reading contacts or personal text.
 */
data class KeyboardStatusDiskSnapshot(
    val hasFullRimeIce: Boolean = false,
    val hasExtRimeIce: Boolean = false,
    val hasTencentRimeIce: Boolean = false,
    val builtinAssetsVersion: String? = null,
    val dictionaryUpdatedAtMs: Long? = null,
    val installedGrammarModelId: String? = null,
    val installedNeuralModelId: String? = null,
    val contactsAggregate: LexiconSourceAggregate = LexiconSourceAggregate(),
    val gboardAggregate: LexiconSourceAggregate = LexiconSourceAggregate(),
    val fullRimeIceMarkerSha256: String? = null
)

data class KeyboardStatusSummaryInput(
    val inputScheme: InputScheme,
    val fixedCandidateOrder: Boolean?,
    val manualIncognitoMode: Boolean,
    val engineIncognitoMode: Boolean? = null,
    val selectionHistoryInitialized: Boolean? = null,
    val deploymentState: RimeDeploymentState = RimeDeploymentState.Idle,
    val flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD,
    val isNeuralRuntimeLoaded: Boolean? = null,
    val isSlotCharIndexLoaded: Boolean? = null,
    val diskSnapshot: KeyboardStatusDiskSnapshot? = null,
    val rimeIceReleaseTag: String = RimeDataManager.RIME_ICE_RELEASE_TAG,
    val runtimeActiveSchemaId: String? = null,
    val expectedFullRimeIceSha256: String = RimeDataManager.RIME_ICE_BASE_DICT_SHA256
)

data class DictionaryStatusSummary(
    val tier: DictionaryTier,
    val hasTencentRimeIce: Boolean,
    val versionTag: String?,
    val lastUpdatedAtMs: Long?,
    val wordCount: Int?
)

data class GrammarStatusSummary(
    val kind: EffectiveGrammarStatusKind,
    val installedModelId: String?,
    val installedModelName: String?,
    val flypy14Mode: Flypy14GrammarMode
)

data class NeuralStatusSummary(
    val kind: EffectiveNeuralStatusKind,
    val installedModelId: String?,
    val installedModelName: String?
)

data class KeyboardStatusSummary(
    val inputScheme: InputScheme,
    val deploymentKind: KeyboardDeploymentKind,
    val personalizationStatus: PersonalizationStatusKind,
    val dictionary: DictionaryStatusSummary,
    val grammar: GrammarStatusSummary,
    val neural: NeuralStatusSummary,
    val contacts: LexiconSourceAggregate?,
    val gboard: LexiconSourceAggregate?
)

fun RimeDeploymentState.toDeploymentKind(): KeyboardDeploymentKind = when (this) {
    is RimeDeploymentState.Idle -> KeyboardDeploymentKind.IDLE
    is RimeDeploymentState.Deploying -> KeyboardDeploymentKind.DEPLOYING
    is RimeDeploymentState.Ready -> KeyboardDeploymentKind.READY
    is RimeDeploymentState.Error -> KeyboardDeploymentKind.ERROR
}

fun aggregateLexiconSource(
    lexicons: List<UserLexiconDescriptor>,
    source: UserLexiconSource
): LexiconSourceAggregate {
    var count = 0
    var enabledCount = 0
    var totalWords = 0
    var enabledWords = 0
    for (item in lexicons) {
        val matches = when (source) {
            UserLexiconSource.CONTACTS ->
                item.source == UserLexiconSource.CONTACTS || item.id == UserRimeLexiconManager.CONTACTS_LEXICON_ID
            else -> item.source == source
        }
        if (!matches) continue
        val words = item.wordCount.coerceAtLeast(0)
        count++
        totalWords += words
        if (item.enabled) {
            enabledCount++
            enabledWords += words
        }
    }
    return LexiconSourceAggregate(
        lexiconCount = count,
        enabledLexiconCount = enabledCount,
        totalWordCount = totalWords,
        enabledWordCount = enabledWords
    )
}

fun buildKeyboardStatusSummary(input: KeyboardStatusSummaryInput): KeyboardStatusSummary {
    val deploymentKind = input.deploymentState.toDeploymentKind()
    val readyState = input.deploymentState as? RimeDeploymentState.Ready
    val disk = input.diskSnapshot

    val expectedSchemaId = input.inputScheme.rimeSchemaId.trim()
    val effectiveActiveSchemaId = input.runtimeActiveSchemaId?.trim()?.takeIf { it.isNotEmpty() }
        ?: readyState?.activeSchemaId?.trim().orEmpty()
    val isSchemaAligned = deploymentKind == KeyboardDeploymentKind.READY &&
        expectedSchemaId.isNotEmpty() &&
        effectiveActiveSchemaId == expectedSchemaId

    val effectiveFixedOrder = input.fixedCandidateOrder ?: input.inputScheme.defaultFixedOrder
    val isIncognito = input.manualIncognitoMode || input.engineIncognitoMode == true

    val personalizationStatus = when {
        isIncognito -> PersonalizationStatusKind.PAUSED_INCOGNITO
        effectiveFixedOrder -> PersonalizationStatusKind.DISABLED_FIXED_ORDER
        input.selectionHistoryInitialized == true -> PersonalizationStatusKind.ACTIVE
        input.selectionHistoryInitialized == false -> PersonalizationStatusKind.PENDING_INIT
        else -> PersonalizationStatusKind.UNKNOWN
    }

    val hasFull = readyState?.hasFullRimeIce ?: disk?.hasFullRimeIce
    val hasExt = readyState?.hasExtRimeIce ?: disk?.hasExtRimeIce
    val hasTencent = readyState?.hasTencentRimeIce ?: disk?.hasTencentRimeIce ?: false
    val dictionaryTier = when {
        hasFull == null -> DictionaryTier.UNKNOWN
        hasFull && hasExt == true -> DictionaryTier.FULL_WITH_EXT
        hasFull -> DictionaryTier.FULL_BASE
        else -> DictionaryTier.BUILTIN_COMPACT
    }
    val actualFullSha256 = disk?.fullRimeIceMarkerSha256?.trim()?.takeIf { it.isNotEmpty() }
    val expectedFullSha256 = input.expectedFullRimeIceSha256.trim().takeIf { it.isNotEmpty() }
    val isFullReleaseVersionConfirmed = actualFullSha256 != null &&
        expectedFullSha256 != null &&
        actualFullSha256.equals(expectedFullSha256, ignoreCase = true)
    val versionTag = when (dictionaryTier) {
        DictionaryTier.FULL_WITH_EXT, DictionaryTier.FULL_BASE ->
            if (isFullReleaseVersionConfirmed) {
                input.rimeIceReleaseTag.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        DictionaryTier.BUILTIN_COMPACT ->
            disk?.builtinAssetsVersion?.trim()?.takeIf { it.isNotEmpty() }
        DictionaryTier.UNKNOWN -> null
    }
    val dictionarySummary = DictionaryStatusSummary(
        tier = dictionaryTier,
        hasTencentRimeIce = hasTencent,
        versionTag = versionTag,
        lastUpdatedAtMs = disk?.dictionaryUpdatedAtMs?.takeIf { it > 0L },
        wordCount = readyState?.wordCount?.takeIf { it > 0 }
    )

    val installedGrammarId = readyState?.activeGrammarModelId?.trim()?.takeIf { it.isNotEmpty() }
        ?: disk?.installedGrammarModelId?.trim()?.takeIf { it.isNotEmpty() }
    val installedGrammarName = installedGrammarId?.let { id ->
        GrammarModelPolicy.findPresetById(id)?.displayName ?: id
    }
    val grammarKind = when {
        readyState == null && disk == null -> EffectiveGrammarStatusKind.PENDING_CONFIRMATION
        installedGrammarId == null -> EffectiveGrammarStatusKind.NOT_INSTALLED
        input.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            input.flypy14GrammarMode == Flypy14GrammarMode.OFF ->
            EffectiveGrammarStatusKind.INSTALLED_DISABLED_FOR_SCHEME
        deploymentKind == KeyboardDeploymentKind.DEPLOYING ->
            EffectiveGrammarStatusKind.INSTALLED_DEPLOYING
        !isSchemaAligned ->
            EffectiveGrammarStatusKind.INSTALLED_NOT_READY
        else -> EffectiveGrammarStatusKind.ACTIVE
    }
    val grammarSummary = GrammarStatusSummary(
        kind = grammarKind,
        installedModelId = installedGrammarId,
        installedModelName = installedGrammarName,
        flypy14Mode = input.flypy14GrammarMode
    )

    val installedNeuralId = readyState?.activeNeuralModelId?.trim()?.takeIf { it.isNotEmpty() }
        ?: disk?.installedNeuralModelId?.trim()?.takeIf { it.isNotEmpty() }
    val installedNeuralName = installedNeuralId?.let { id ->
        NeuralRerankerPolicy.findPresetById(id)?.displayName ?: id
    }
    val neuralKind = when {
        readyState == null && disk == null -> EffectiveNeuralStatusKind.PENDING_CONFIRMATION
        installedNeuralId == null -> EffectiveNeuralStatusKind.NOT_INSTALLED
        effectiveFixedOrder -> EffectiveNeuralStatusKind.INSTALLED_PAUSED_FIXED_ORDER
        input.isNeuralRuntimeLoaded == null -> EffectiveNeuralStatusKind.PENDING_CONFIRMATION
        !input.isNeuralRuntimeLoaded -> EffectiveNeuralStatusKind.INSTALLED_ENGINE_NOT_READY
        !isSchemaAligned -> EffectiveNeuralStatusKind.INSTALLED_ENGINE_NOT_READY
        input.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            input.isSlotCharIndexLoaded == null ->
            EffectiveNeuralStatusKind.PENDING_CONFIRMATION
        input.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            input.isSlotCharIndexLoaded == false ->
            EffectiveNeuralStatusKind.INSTALLED_ENGINE_NOT_READY
        else -> EffectiveNeuralStatusKind.ACTIVE
    }
    val neuralSummary = NeuralStatusSummary(
        kind = neuralKind,
        installedModelId = installedNeuralId,
        installedModelName = installedNeuralName
    )

    return KeyboardStatusSummary(
        inputScheme = input.inputScheme,
        deploymentKind = deploymentKind,
        personalizationStatus = personalizationStatus,
        dictionary = dictionarySummary,
        grammar = grammarSummary,
        neural = neuralSummary,
        contacts = disk?.contactsAggregate,
        gboard = disk?.gboardAggregate
    )
}

fun formatPersonalizationSummary(
    status: PersonalizationStatusKind,
    lang: AppLang
): String = when (status) {
    PersonalizationStatusKind.ACTIVE ->
        AppStrings.pick(lang, "已启用", "Active", "已啟用")
    PersonalizationStatusKind.PAUSED_INCOGNITO ->
        AppStrings.pick(lang, "已暂停（无痕模式）", "Paused (Incognito)", "已暫停（無痕模式）")
    PersonalizationStatusKind.DISABLED_FIXED_ORDER ->
        AppStrings.pick(lang, "未启用（动态调频已关闭）", "Off (Fixed Order)", "未啟用（動態調頻已關閉）")
    PersonalizationStatusKind.PENDING_INIT ->
        AppStrings.pick(lang, "待确认（引擎初始化中）", "Pending (Initializing)", "待確認（引擎初始化中）")
    PersonalizationStatusKind.UNKNOWN ->
        AppStrings.pick(lang, "待确认", "Pending", "待確認")
}

fun formatDictionaryTimestamp(
    updatedAtMs: Long?,
    lang: AppLang,
    timeZone: TimeZone = TimeZone.getDefault()
): String {
    if (updatedAtMs == null || updatedAtMs <= 0L) {
        return AppStrings.pick(lang, "未记录", "Not recorded", "未記錄")
    }
    val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
        this.timeZone = timeZone
    }
    return formatter.format(Date(updatedAtMs))
}

fun formatDictionarySummary(
    dictionary: DictionaryStatusSummary,
    lang: AppLang,
    timeZone: TimeZone = TimeZone.getDefault()
): String {
    if (dictionary.tier == DictionaryTier.UNKNOWN) {
        return AppStrings.pick(lang, "待确认", "Pending", "待確認")
    }
    val tierLabel = when (dictionary.tier) {
        DictionaryTier.FULL_WITH_EXT -> AppStrings.pick(lang, "完整雾凇", "Full Rime-Ice", "完整霧凇")
        DictionaryTier.FULL_BASE -> AppStrings.pick(lang, "雾凇基础完整版", "Rime-Ice Base", "霧凇基礎完整版")
        DictionaryTier.BUILTIN_COMPACT -> AppStrings.pick(lang, "内置精简词库", "Built-in Compact", "內建精簡詞庫")
        DictionaryTier.UNKNOWN -> AppStrings.pick(lang, "待确认", "Pending", "待確認")
    }
    val tencentSuffix = if (dictionary.hasTencentRimeIce) {
        AppStrings.pick(lang, " + 腾讯词库", " + Tencent", " + 騰訊詞庫")
    } else {
        ""
    }
    val timePart = formatDictionaryTimestamp(dictionary.lastUpdatedAtMs, lang, timeZone)
    return if (dictionary.tier == DictionaryTier.BUILTIN_COMPACT) {
        "$tierLabel$tencentSuffix · $timePart"
    } else {
        val versionPart = dictionary.versionTag?.trim()?.takeIf { it.isNotEmpty() }
        if (versionPart != null) {
            "$tierLabel$tencentSuffix ($versionPart) · $timePart"
        } else {
            "$tierLabel$tencentSuffix · $timePart"
        }
    }
}

fun formatGrammarSummary(
    grammar: GrammarStatusSummary,
    inputScheme: InputScheme,
    lang: AppLang
): String {
    val name = grammar.installedModelName.orEmpty()
    return when (grammar.kind) {
        EffectiveGrammarStatusKind.NOT_INSTALLED ->
            AppStrings.pick(lang, "未安装", "Not installed", "未安裝")
        EffectiveGrammarStatusKind.PENDING_CONFIRMATION ->
            AppStrings.pick(lang, "待确认", "Pending", "待確認")
        EffectiveGrammarStatusKind.INSTALLED_DISABLED_FOR_SCHEME ->
            AppStrings.pick(
                lang,
                "14 键已停用（已全局安装：$name）",
                "Off for 14-Key (Installed: $name)",
                "14 鍵已停用（已全域安裝：$name）"
            )
        EffectiveGrammarStatusKind.INSTALLED_DEPLOYING ->
            AppStrings.pick(
                lang,
                "部署中（已安装：$name）",
                "Deploying (Installed: $name)",
                "部署中（已安裝：$name）"
            )
        EffectiveGrammarStatusKind.INSTALLED_NOT_READY ->
            AppStrings.pick(
                lang,
                "待确认（已安装：$name，引擎未就绪）",
                "Pending (Installed: $name, engine not ready)",
                "待確認（已安裝：$name，引擎未就緒）"
            )
        EffectiveGrammarStatusKind.ACTIVE -> {
            if (inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
                val modeTag = when (grammar.flypy14Mode) {
                    Flypy14GrammarMode.STANDARD -> AppStrings.pick(lang, "14键标准", "14-Key Standard", "14鍵標準")
                    Flypy14GrammarMode.LIGHT -> AppStrings.pick(lang, "14键轻干预", "14-Key Light", "14鍵輕干預")
                    Flypy14GrammarMode.OFF -> AppStrings.pick(lang, "14键停用", "14-Key Off", "14鍵停用")
                }
                AppStrings.pick(
                    lang,
                    "生效中 · $name（$modeTag）",
                    "Active · $name ($modeTag)",
                    "生效中 · $name（$modeTag）"
                )
            } else {
                AppStrings.pick(
                    lang,
                    "生效中 · $name",
                    "Active · $name",
                    "生效中 · $name"
                )
            }
        }
    }
}

fun formatNeuralSummary(
    neural: NeuralStatusSummary,
    lang: AppLang
): String {
    val name = neural.installedModelName.orEmpty()
    return when (neural.kind) {
        EffectiveNeuralStatusKind.NOT_INSTALLED ->
            AppStrings.pick(lang, "未安装", "Not installed", "未安裝")
        EffectiveNeuralStatusKind.PENDING_CONFIRMATION ->
            if (name.isNotEmpty()) {
                AppStrings.pick(lang, "待确认（已安装：$name）", "Pending (Installed: $name)", "待確認（已安裝：$name）")
            } else {
                AppStrings.pick(lang, "待确认", "Pending", "待確認")
            }
        EffectiveNeuralStatusKind.INSTALLED_PAUSED_FIXED_ORDER ->
            AppStrings.pick(
                lang,
                "已暂停（已安装：$name · 固定候选序）",
                "Paused (Installed: $name · Fixed Order)",
                "已暫停（已安裝：$name · 固定候選序）"
            )
        EffectiveNeuralStatusKind.INSTALLED_ENGINE_NOT_READY ->
            AppStrings.pick(
                lang,
                "未生效（已安装：$name · 引擎未就绪）",
                "Inactive (Installed: $name · Engine not ready)",
                "未生效（已安裝：$name · 引擎未就緒）"
            )
        EffectiveNeuralStatusKind.ACTIVE ->
            AppStrings.pick(
                lang,
                "生效中 · $name",
                "Active · $name",
                "生效中 · $name"
            )
    }
}

fun formatContactsSourceSummary(
    aggregate: LexiconSourceAggregate?,
    lang: AppLang
): String {
    if (aggregate == null) {
        return AppStrings.pick(lang, "通讯录：待确认", "Contacts: Pending", "通訊錄：待確認")
    }
    if (!aggregate.hasAny) {
        return AppStrings.pick(lang, "通讯录：0 条", "Contacts: 0", "通訊錄：0 條")
    }
    return if (aggregate.isEnabled) {
        AppStrings.pick(
            lang,
            "通讯录：${aggregate.enabledWordCount} 条",
            "Contacts: ${aggregate.enabledWordCount}",
            "通訊錄：${aggregate.enabledWordCount} 條"
        )
    } else {
        AppStrings.pick(
            lang,
            "通讯录：${aggregate.totalWordCount} 条（已停用）",
            "Contacts: ${aggregate.totalWordCount} (Off)",
            "通訊錄：${aggregate.totalWordCount} 條（已停用）"
        )
    }
}

fun formatGboardSourceSummary(
    aggregate: LexiconSourceAggregate?,
    lang: AppLang
): String {
    if (aggregate == null) {
        return AppStrings.pick(lang, "Gboard：待确认", "Gboard: Pending", "Gboard：待確認")
    }
    if (!aggregate.hasAny) {
        return AppStrings.pick(lang, "Gboard：0 条", "Gboard: 0", "Gboard：0 條")
    }
    return if (aggregate.isEnabled) {
        AppStrings.pick(
            lang,
            "Gboard：${aggregate.enabledWordCount} 条",
            "Gboard: ${aggregate.enabledWordCount}",
            "Gboard：${aggregate.enabledWordCount} 條"
        )
    } else {
        AppStrings.pick(
            lang,
            "Gboard：${aggregate.totalWordCount} 条（已停用）",
            "Gboard: ${aggregate.totalWordCount} (Off)",
            "Gboard：${aggregate.totalWordCount} 條（已停用）"
        )
    }
}

fun formatImportedSourcesSummary(
    contacts: LexiconSourceAggregate?,
    gboard: LexiconSourceAggregate?,
    lang: AppLang
): String {
    if (contacts == null && gboard == null) {
        return AppStrings.pick(lang, "待确认", "Pending", "待確認")
    }
    if (contacts != null && gboard != null && !contacts.hasAny && !gboard.hasAny) {
        return AppStrings.pick(lang, "暂无导入", "None", "暫無匯入")
    }
    return "${formatContactsSourceSummary(contacts, lang)} · ${formatGboardSourceSummary(gboard, lang)}"
}

/**
 * Returns the latest modification timestamp across actual Rime dictionary content files under [sharedDir].
 * Explicitly ignores deployment marker files such as `.builtin_assets_version` and `.full_rime_ice_sha256`.
 */
internal fun dictionaryContentUpdatedAtMs(sharedDir: File): Long? {
    val contentFiles = listOf(
        File(sharedDir, RimeDataManager.BASE_DICT_RELATIVE_PATH),
        File(sharedDir, RimeDataManager.CHAR_DICT_RELATIVE_PATH),
        File(sharedDir, RimeDataManager.ORAL_GUARD_DICT_RELATIVE_PATH),
        File(sharedDir, RimeDataManager.EXT_DICT_RELATIVE_PATH),
        File(sharedDir, RimeDataManager.OTHERS_DICT_RELATIVE_PATH),
        File(sharedDir, RimeDataManager.TENCENT_DICT_RELATIVE_PATH)
    )
    return contentFiles.mapNotNull { file ->
        runCatching { file.takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L } }.getOrNull()
    }.maxOrNull()
}

/**
 * Reads existing local Rime/lexicon metadata from disk.
 * Must be invoked on `Dispatchers.IO`. Never reads Android Contacts or personal content samples,
 * and never hashes dictionary files on the main thread.
 */
fun readKeyboardStatusDiskSnapshot(rimeDataManager: RimeDataManager): KeyboardStatusDiskSnapshot {
    val sharedDir = rimeDataManager.sharedDir
    val hasFull = runCatching { rimeDataManager.hasFullRimeIceDictionary() }.getOrDefault(false)
    val hasExt = runCatching { rimeDataManager.hasExtRimeIceDictionary() }.getOrDefault(false)
    val hasTencent = runCatching { rimeDataManager.hasTencentRimeIceDictionary() }.getOrDefault(false)

    val builtinVersionFile = File(sharedDir, RimeDataManager.BUILTIN_ASSETS_VERSION_FILENAME)
    val builtinVersion = runCatching {
        builtinVersionFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    val fullMarkerFile = File(sharedDir, RimeDataManager.FULL_DICT_MARKER_FILENAME)
    val fullMarkerSha256 = runCatching {
        fullMarkerFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    val lexicons = runCatching { rimeDataManager.listUserLexicons() }.getOrDefault(emptyList())
    val contactsAggregate = aggregateLexiconSource(lexicons, UserLexiconSource.CONTACTS)
    val gboardAggregate = aggregateLexiconSource(lexicons, UserLexiconSource.GBOARD)

    val installedGrammarId = runCatching { rimeDataManager.installedGrammarModelId() }.getOrNull()
    val installedNeuralId = runCatching { rimeDataManager.installedNeuralModelId() }.getOrNull()

    val latestUpdatedAtMs = dictionaryContentUpdatedAtMs(sharedDir)

    return KeyboardStatusDiskSnapshot(
        hasFullRimeIce = hasFull,
        hasExtRimeIce = hasExt,
        hasTencentRimeIce = hasTencent,
        builtinAssetsVersion = builtinVersion,
        dictionaryUpdatedAtMs = latestUpdatedAtMs,
        installedGrammarModelId = installedGrammarId,
        installedNeuralModelId = installedNeuralId,
        contactsAggregate = contactsAggregate,
        gboardAggregate = gboardAggregate,
        fullRimeIceMarkerSha256 = fullMarkerSha256
    )
}
