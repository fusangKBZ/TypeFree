package com.typefree.ime.ime.engine

import java.io.File
import java.io.FileInputStream

enum class Flypy14GrammarMode {
    STANDARD,
    LIGHT,
    OFF;

    companion object {
        fun fromStorageValue(raw: String?): Flypy14GrammarMode {
            val normalized = raw?.trim()?.uppercase() ?: return STANDARD
            return values().firstOrNull { it.name == normalized } ?: STANDARD
        }
    }
}

data class GrammarModelPreset(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val subtitle: String,
    val url: String,
    val expectedBytes: Long,
    val expectedSha256: String = "",
    val badge: String = "",
    val isRollingTag: Boolean = false,
    val minValidBytes: Long = GrammarModelPolicy.MIN_GRAM_FILE_BYTES
)

data class GrammarPatchConfig(
    val schemaId: String,
    val modelId: String,
    val collocationMaxLength: Int,
    val collocationMinLength: Int = 2,
    val collocationPenalty: Int = -12,
    val nonCollocationPenalty: Int = -12,
    val weakCollocationPenalty: Int,
    val rearPenalty: Int,
    val contextualSuggestions: Boolean = true,
    val maxHomophones: Int,
    val maxHomographs: Int,
    val maxSentences: Int = 4,
    val sentenceCutoffThreshold: Double = 0.20
)

/**
 * Pure policy layer for `librime-octagram` `.gram` language model presets, binary header & SHA-256
 * verification, HTTP `Content-Range` parsing, and per-input-scheme parameter tuning.
 */
object GrammarModelPolicy {

    const val MODEL_ID_BGC_COMPACT = "zh-hans-t-essay-bgc-compact"
    const val MODEL_ID_BGW_COMPACT = "zh-hans-t-essay-bgw-compact"
    const val MODEL_ID_WANXIANG_LTS = "wanxiang-lts-zh-hans"

    /**
     * Exact binary magic prefix verified against `lotem/librime-octagram/src/gram_db.cc`:
     * `const string kGrammarFormatPrefix = "Rime::Grammar/";`
     */
    const val GRAM_HEADER_PREFIX = "Rime::Grammar/"
    private val GRAM_HEADER_PREFIX_BYTES: ByteArray = GRAM_HEADER_PREFIX.toByteArray(Charsets.US_ASCII)

    /**
     * Minimum valid `.gram` file size (covers `grammar::Metadata` header + minimal trie).
     */
    const val MIN_GRAM_FILE_BYTES: Long = 64L

    const val SCHEMA_ID_FLYPY_14 = "double_pinyin_flypy_14"

    /**
     * Target schemas that receive auto-managed `*.custom.yaml` octagram grammar patches.
     */
    val TARGET_SCHEMAS: List<String> = listOf(
        "rime_ice",
        "double_pinyin_flypy",
        SCHEMA_ID_FLYPY_14,
        "t9"
    )

    /**
     * Verified open-source `librime-octagram` models (sizes & SHA-256 verified via GitHub Releases API).
     */
    val PRESETS: List<GrammarModelPreset> = listOf(
        GrammarModelPreset(
            id = MODEL_ID_BGC_COMPACT,
            displayName = "八股文轻量模型",
            sizeLabel = "10 MB",
            subtitle = "Rime 官方精简版 · 下载秒完、零内存负担，全拼/14键/T9 长句立竿见影",
            url = "https://github.com/lotem/rime-octagram-data/releases/download/20260712/zh-hans-t-essay-bgc-compact.gram",
            expectedBytes = 10_397_740L,
            expectedSha256 = "c52deb56b1642e4f56a18926fffcb4b70385828f921bfac92c5ff4055cce5377",
            badge = "推荐首选",
            isRollingTag = false,
            minValidBytes = 8_000_000L
        ),
        GrammarModelPreset(
            id = MODEL_ID_BGW_COMPACT,
            displayName = "八股文标准模型",
            sizeLabel = "39 MB",
            subtitle = "Rime 官方均衡版 · 搭配覆盖更广，日常全拼/双拼稳健升级",
            url = "https://github.com/lotem/rime-octagram-data/releases/download/20260712/zh-hans-t-essay-bgw-compact.gram",
            expectedBytes = 40_925_228L,
            expectedSha256 = "d3cb2438c1fdcd6a855dd6ca8f5c1060a29273c6b64c2c2c69af67cd71b6aa7e",
            badge = "均衡进阶",
            isRollingTag = false,
            minValidBytes = 30_000_000L
        ),
        GrammarModelPreset(
            id = MODEL_ID_WANXIANG_LTS,
            displayName = "万象 LTS 旗舰模型",
            sizeLabel = "365 MB",
            subtitle = "48 GB 现代中文语料八元组 · 最强整句准确率（支持断点续传 · mmap 按需加载）",
            url = "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/wanxiang-lts-zh-hans.gram",
            expectedBytes = 382_250_028L,
            expectedSha256 = "f01ab9c6343840d5e0a65f1397e1150e6d82a4c4521070a5264dfd7d59fe6aa7",
            badge = "最强整句",
            isRollingTag = true,
            minValidBytes = 100_000_000L
        )
    )

    fun recommendedPreset(): GrammarModelPreset = PRESETS.first()

    fun findPresetById(modelId: String?): GrammarModelPreset? {
        if (modelId.isNullOrBlank()) return null
        return PRESETS.firstOrNull { it.id == modelId }
    }

    fun isFlagshipCorpusModel(modelId: String): Boolean {
        val lower = modelId.lowercase()
        return lower.contains("wanxiang") || (lower.contains("bgw") && !lower.contains("compact"))
    }

    /**
     * Checks whether the leading bytes contain the `librime-octagram` binary signature (`Rime::Grammar/`).
     */
    fun hasValidGramHeader(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < GRAM_HEADER_PREFIX_BYTES.size) return false
        for (i in GRAM_HEADER_PREFIX_BYTES.indices) {
            if (bytes[i] != GRAM_HEADER_PREFIX_BYTES[i]) return false
        }
        return true
    }

    /**
     * Fast 16-byte header + minimum-size check on disk without mapping the full `.gram` file.
     */
    fun hasValidGramHeader(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_GRAM_FILE_BYTES) return false
        return runCatching {
            val header = ByteArray(GRAM_HEADER_PREFIX_BYTES.size)
            FileInputStream(file).use { fis ->
                var offset = 0
                while (offset < header.size) {
                    val read = fis.read(header, offset, header.size - offset)
                    if (read <= 0) return false
                    offset += read
                }
            }
            hasValidGramHeader(header, header.size)
        }.getOrDefault(false)
    }

    /**
     * Verifies a downloaded/staged `.gram` file before atomic activation.
     *
     * - Fixed-tag presets (`isRollingTag == false`): enforce exact byte size + `Rime::Grammar/`
     *   header + exact SHA-256 (when provided).
     * - Rolling-tag presets (`isRollingTag == true`, e.g. `wanxiang-lts-zh-hans`):
     *   always enforce `Rime::Grammar/` header, `actualBytes >= minValidBytes`, and full HTTP
     *   `remoteContentLength` completion (when provided); if `actualBytes == presetExpectedBytes`
     *   and `expectedSha256` is non-blank, also enforce exact SHA-256 verification.
     */
    fun verifyStagedGrammarFile(
        file: File,
        actualBytes: Long,
        actualSha256: String,
        presetExpectedBytes: Long = -1L,
        remoteContentLength: Long = -1L,
        expectedSha256: String? = null,
        isRollingTag: Boolean = false,
        minValidBytes: Long = MIN_GRAM_FILE_BYTES
    ) {
        if (actualBytes <= 0L) {
            throw IllegalArgumentException("语法模型内容为空")
        }
        val effectiveMin = minValidBytes.coerceAtLeast(MIN_GRAM_FILE_BYTES)
        if (actualBytes < effectiveMin) {
            throw IllegalStateException("语法模型体积异常过小 (actual=$actualBytes, min=$effectiveMin)")
        }
        if (remoteContentLength > 0L && actualBytes != remoteContentLength) {
            throw IllegalStateException(
                "语法模型下载不完整 (remote=$remoteContentLength, actual=$actualBytes)"
            )
        }
        if (!isRollingTag && presetExpectedBytes > 0L && actualBytes != presetExpectedBytes) {
            throw IllegalStateException(
                "语法模型下载不完整 (expected=$presetExpectedBytes, actual=$actualBytes)"
            )
        }
        if (!hasValidGramHeader(file)) {
            throw IllegalStateException("语法模型文件头校验失败（非合法 Rime::Grammar 二进制格式）")
        }

        val normalizedExpectedSha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedExpectedSha != null) {
            val shouldCheckSha = !isRollingTag ||
                (presetExpectedBytes > 0L && actualBytes == presetExpectedBytes)
            if (shouldCheckSha && actualSha256.lowercase() != normalizedExpectedSha) {
                throw IllegalStateException(
                    "语法模型 SHA-256 校验失败 (expected=${normalizedExpectedSha.take(12)}..., actual=${actualSha256.take(12)}...)"
                )
            }
        }
    }

    /**
     * Parses `Content-Range: bytes <start>-<end>/<total>` for HTTP 206 resume responses.
     * Returns `total` bytes if the range starts exactly at [expectedStart] and is well-formed,
     * otherwise returns `null` so the caller can safely restart from byte 0.
     */
    fun parseContentRangeTotalBytes(contentRangeHeader: String?, expectedStart: Long): Long? {
        if (contentRangeHeader.isNullOrBlank() || expectedStart < 0L) return null
        val match = CONTENT_RANGE_REGEX.matchEntire(contentRangeHeader.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (start != expectedStart || end < start || total <= end) return null
        return total
    }

    /**
     * Returns schema- and corpus-tailored `librime-octagram` + `Poet::MakeSentences` parameters.
     *
     * - 14-key Flypy (`double_pinyin_flypy_14`):
     *   each dual-key token merges 2–4 pinyin syllables (`ZB=xin/xiao`, `DE=de/duan`, `TA=ta/ya/tong/yong`),
     *   so `max_homophones` MUST be wider (`9`) than full pinyin (`7`) to avoid cutting off valid
     *   secondary chars before Viterbi search. Raising `max_sentences` to `6` expands `librime`
     *   `Poet::MakeSentences` internal `beam_width` from `7` to `18` (`max_sentences * 3`), preventing
     *   mid-sentence pruning on long 6–12 char sentences and surfacing Top-N sentence candidates.
     * - T9 9-key (`t9`):
     *   even wider 3–4 letter digit lattice -> `max_homophones: 10`, `max_sentences: 6` (beam=18),
     *   and gentle `weak_collocation_penalty: -22`.
     * - Full Pinyin (`rime_ice`) & 26-key Flypy (`double_pinyin_flypy`):
     *   exact syllables -> `collocation_max_length: 5/6`, `max_homophones: 7/8`, `max_sentences: 4` (beam=12).
     */
    fun isGrammarPatchEnabledForSchema(
        schemaId: String,
        flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD
    ): Boolean = !(schemaId == SCHEMA_ID_FLYPY_14 && flypy14GrammarMode == Flypy14GrammarMode.OFF)

    fun patchConfigFor(
        schemaId: String,
        modelId: String,
        flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD
    ): GrammarPatchConfig {
        require(isGrammarPatchEnabledForSchema(schemaId, flypy14GrammarMode)) {
            "Grammar patch is disabled for $schemaId when mode=$flypy14GrammarMode"
        }
        val flagship = isFlagshipCorpusModel(modelId)
        return when (schemaId) {
            SCHEMA_ID_FLYPY_14 -> when (flypy14GrammarMode) {
                Flypy14GrammarMode.LIGHT -> GrammarPatchConfig(
                    schemaId = schemaId,
                    modelId = modelId,
                    collocationMaxLength = if (flagship) 6 else 5,
                    weakCollocationPenalty = -16,
                    rearPenalty = -14,
                    maxHomophones = 10,
                    maxHomographs = 10,
                    maxSentences = 3,
                    sentenceCutoffThreshold = 0.24
                )

                Flypy14GrammarMode.STANDARD -> GrammarPatchConfig(
                    schemaId = schemaId,
                    modelId = modelId,
                    collocationMaxLength = if (flagship) 6 else 5,
                    weakCollocationPenalty = -20,
                    rearPenalty = -18,
                    maxHomophones = 8,
                    maxHomographs = 8,
                    maxSentences = 3,
                    sentenceCutoffThreshold = 0.24
                )

                Flypy14GrammarMode.OFF -> throw IllegalArgumentException(
                    "Grammar patch is disabled for $schemaId when mode=$flypy14GrammarMode"
                )
            }

            "t9" -> GrammarPatchConfig(
                schemaId = schemaId,
                modelId = modelId,
                collocationMaxLength = 5,
                weakCollocationPenalty = -22,
                rearPenalty = -18,
                maxHomophones = 10,
                maxHomographs = 10,
                maxSentences = 4,
                sentenceCutoffThreshold = 0.24
            )

            else -> GrammarPatchConfig(
                schemaId = schemaId,
                modelId = modelId,
                collocationMaxLength = if (flagship) 6 else 5,
                weakCollocationPenalty = -24,
                rearPenalty = -18,
                maxHomophones = if (flagship) 8 else 7,
                maxHomographs = if (flagship) 8 else 7,
                maxSentences = 4,
                sentenceCutoffThreshold = 0.20
            )
        }
    }

    fun patchConfigOrNull(
        schemaId: String,
        modelId: String,
        flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD
    ): GrammarPatchConfig? {
        if (!isGrammarPatchEnabledForSchema(schemaId, flypy14GrammarMode)) return null
        return patchConfigFor(schemaId, modelId, flypy14GrammarMode)
    }

    fun buildPatchYamlOrNull(
        schemaId: String,
        modelId: String,
        flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD
    ): String? {
        if (!isGrammarPatchEnabledForSchema(schemaId, flypy14GrammarMode)) return null
        return buildPatchYaml(schemaId, modelId, flypy14GrammarMode)
    }

    fun buildPatchYaml(
        schemaId: String,
        modelId: String,
        flypy14GrammarMode: Flypy14GrammarMode = Flypy14GrammarMode.STANDARD
    ): String {
        val cfg = patchConfigFor(schemaId, modelId, flypy14GrammarMode)
        val modeSuffix = if (schemaId == SCHEMA_ID_FLYPY_14 && flypy14GrammarMode == Flypy14GrammarMode.LIGHT) {
            ", mode=light"
        } else {
            ""
        }
        return buildString {
            appendLine("# Auto-managed by TypeFree RimeDataManager (librime-octagram · profile=${cfg.schemaId}$modeSuffix)")
            appendLine("patch:")
            appendLine("  grammar:")
            appendLine("    language: ${cfg.modelId}")
            appendLine("    collocation_max_length: ${cfg.collocationMaxLength}")
            appendLine("    collocation_min_length: ${cfg.collocationMinLength}")
            appendLine("    collocation_penalty: ${cfg.collocationPenalty}")
            appendLine("    non_collocation_penalty: ${cfg.nonCollocationPenalty}")
            appendLine("    weak_collocation_penalty: ${cfg.weakCollocationPenalty}")
            appendLine("    rear_penalty: ${cfg.rearPenalty}")
            appendLine("  translator/contextual_suggestions: ${cfg.contextualSuggestions}")
            appendLine("  translator/max_homophones: ${cfg.maxHomophones}")
            appendLine("  translator/max_homographs: ${cfg.maxHomographs}")
            appendLine("  translator/max_sentences: ${cfg.maxSentences}")
            appendLine("  translator/sentence_cutoff_threshold: ${cfg.sentenceCutoffThreshold}")
        }
    }

    private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+)$""", RegexOption.IGNORE_CASE)
}
