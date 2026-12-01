package com.typefree.core.ime.lexicon

import kotlin.math.ln

enum class RemoteLexiconFormat {
    THUOCL_PLAIN_TSV,
    RIME_DICT_YAML
}

/**
 * Verified open-source online lexicon preset downloadable on demand from GitHub
 * (zero APK size overhead).
 */
data class RemoteLexiconPreset(
    val id: String,
    val displayName: String,
    val categoryLabel: String,
    val sizeLabel: String,
    val subtitle: String,
    val url: String,
    val format: RemoteLexiconFormat,
    val expectedSha256: String? = null,
    val expectedBytes: Long = -1L,
    val isLargeWarning: Boolean = false
)

/**
 * Curated catalog of verified open-source domain & encyclopedia Chinese lexicons:
 * - Tsinghua University THUNLP THUOCL (`thunlp/THUOCL`, pinned commit)
 * - Chinese Wiktionary & Wikipedia Rime dicts (`felixonmars/fcitx5-pinyin-zhwiki`, pinned release + SHA-256)
 */
object RemoteLexiconCatalog {
    const val THUOCL_COMMIT = "a30ce79d895d01ab5132a5c74c29703ff7efb4cc"
    const val ZHWIKI_RELEASE_TAG = "0.3.1"
    const val ZHWIKI_DATE = "20261018"

    const val ID_THUOCL_IT = "remote_thuocl_it"
    const val ID_THUOCL_FOOD = "remote_thuocl_food"
    const val ID_THUOCL_CAR = "remote_thuocl_car"
    const val ID_THUOCL_CAIJING = "remote_thuocl_caijing"
    const val ID_THUOCL_MEDICAL = "remote_thuocl_medical"
    const val ID_THUOCL_LAW = "remote_thuocl_law"
    const val ID_ZHWIKTIONARY = "remote_zhwiktionary"
    const val ID_ZHWIKI = "remote_zhwiki"

    val PRESET_IDS: Set<String> = setOf(
        ID_THUOCL_IT,
        ID_THUOCL_FOOD,
        ID_THUOCL_CAR,
        ID_THUOCL_CAIJING,
        ID_THUOCL_MEDICAL,
        ID_THUOCL_LAW,
        ID_ZHWIKTIONARY,
        ID_ZHWIKI
    )

    fun isRemotePresetId(id: String): Boolean = id in PRESET_IDS

    fun allPresets(): List<RemoteLexiconPreset> = ALL_PRESETS

    fun findPreset(id: String): RemoteLexiconPreset? = ALL_PRESETS.firstOrNull { it.id == id }

    /**
     * Smoothly compresses raw THUOCL corpus counts (which can exceed 300,000+) into a balanced
     * Rime weight range `[60, 1500]` so domain vocabulary ranks naturally without overriding
     * everyday core Chinese words.
     */
    fun normalizeThuoclWeight(rawFrequency: Long): Int {
        if (rawFrequency <= 1L) return 60
        return (60 + (ln(rawFrequency.toDouble()) * 105.0).toInt()).coerceIn(60, 1500)
    }

    private fun thuoclRawUrl(fileName: String): String =
        "https://raw.githubusercontent.com/thunlp/THUOCL/$THUOCL_COMMIT/data/$fileName"

    private val ALL_PRESETS: List<RemoteLexiconPreset> = listOf(
        RemoteLexiconPreset(
            id = ID_THUOCL_IT,
            displayName = "清华 THUOCL · IT 科技互联网",
            categoryLabel = "科技/互联网",
            sizeLabel = "301 KB",
            subtitle = "清华大学开源 IT 词库（约 1.8 万词），覆盖软件开发、硬件与互联网专业词",
            url = thuoclRawUrl("THUOCL_IT.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 308_187L
        ),
        RemoteLexiconPreset(
            id = ID_THUOCL_FOOD,
            displayName = "清华 THUOCL · 美食餐饮",
            categoryLabel = "生活/美食",
            sizeLabel = "141 KB",
            subtitle = "清华大学开源饮食词库（约 8,800 词），涵盖各地菜名、小吃与食材",
            url = thuoclRawUrl("THUOCL_food.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 144_749L
        ),
        RemoteLexiconPreset(
            id = ID_THUOCL_CAR,
            displayName = "清华 THUOCL · 汽车出行",
            categoryLabel = "生活/汽车",
            sizeLabel = "32 KB",
            subtitle = "清华大学开源汽车词库（约 2,000 词），涵盖品牌、车型与零部件术语",
            url = thuoclRawUrl("THUOCL_car.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 32_492L
        ),
        RemoteLexiconPreset(
            id = ID_THUOCL_CAIJING,
            displayName = "清华 THUOCL · 财经金融",
            categoryLabel = "财经/职场",
            sizeLabel = "61 KB",
            subtitle = "清华大学开源财经词库（约 3,900 词），覆盖投资、证券、会计与商业术语",
            url = thuoclRawUrl("THUOCL_caijing.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 62_296L
        ),
        RemoteLexiconPreset(
            id = ID_THUOCL_MEDICAL,
            displayName = "清华 THUOCL · 医疗健康",
            categoryLabel = "生活/医疗",
            sizeLabel = "302 KB",
            subtitle = "清华大学开源医学词库（约 1.8 万词），涵盖常见疾病、检查项与药品名",
            url = thuoclRawUrl("THUOCL_medical.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 308_805L
        ),
        RemoteLexiconPreset(
            id = ID_THUOCL_LAW,
            displayName = "清华 THUOCL · 法律政务",
            categoryLabel = "职场/法律",
            sizeLabel = "271 KB",
            subtitle = "清华大学开源法律词库（约 1.6 万词），涵盖法规、合同与司法常用词",
            url = thuoclRawUrl("THUOCL_law.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 277_745L
        ),
        RemoteLexiconPreset(
            id = ID_ZHWIKTIONARY,
            displayName = "中文维基词典 (推荐百科)",
            categoryLabel = "综合百科",
            sizeLabel = "5.8 MB",
            subtitle = "维基词典 Rime 词表（带拼音与 SHA-256 校验），均衡补充各领域专有名词，编译较快",
            url = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/$ZHWIKI_RELEASE_TAG/zhwiktionary-$ZHWIKI_DATE.dict.yaml",
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "c4df44a7e132e2964ca12a40cb2182b57373a5caaf1c494535a7fcfbb01d2f3d",
            expectedBytes = 6_030_024L
        ),
        RemoteLexiconPreset(
            id = ID_ZHWIKI,
            displayName = "中文维基百科全量 (超大词库)",
            categoryLabel = "体育/娱乐/游戏全量",
            sizeLabel = "55 MB",
            subtitle = "覆盖最全的体育球星球队、影视明星、游戏作品与科技百科（建议 Wi-Fi 下载，首次编译约 20–40 秒）",
            url = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/$ZHWIKI_RELEASE_TAG/zhwiki-$ZHWIKI_DATE.dict.yaml",
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "5d8cc276aa9febb68ce1b95cfde07fdf2e21dfd2e89b8992f465aad95bed5241",
            expectedBytes = 57_688_941L,
            isLargeWarning = true
        )
    )
}
