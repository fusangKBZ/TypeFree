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
 * Curated catalog of verified open-source community, internet slang, domain & encyclopedia lexicons:
 * - Moegirlpedia Rime dict (`outloudvi/mw2fcitx`, pinned release + SHA-256)
 * - Rime Frost community cell dicts (`gaboolic/rime-frost`, pinned commit)
 * - Chinese Web Slang, Wiktionary & Wikipedia Rime dicts (`felixonmars/fcitx5-pinyin-zhwiki`, pinned release + SHA-256)
 * - Tsinghua University THUNLP THUOCL (`thunlp/THUOCL`, pinned commit)
 */
object RemoteLexiconCatalog {
    const val THUOCL_COMMIT = "a30ce79d895d01ab5132a5c74c29703ff7efb4cc"
    const val RIME_FROST_COMMIT = "76baf497f06ed246f93bc0ff5e3f85210c45c024"
    const val MOEGIRL_RELEASE_TAG = "20261024"
    const val ZHWIKI_RELEASE_TAG = "0.3.1"
    const val ZHWIKI_DATE = "20261018"

    const val ID_MOEGIRL = "remote_moegirl"
    const val ID_FROST_EXTHOT = "remote_frost_exthot"
    const val ID_ZHWIKI_WEB_SLANG = "remote_zhwiki_web_slang"
    const val ID_FROST_GAME = "remote_frost_game"
    const val ID_FROST_SPORT = "remote_frost_sport"
    const val ID_THUOCL_IT = "remote_thuocl_it"
    const val ID_THUOCL_FOOD = "remote_thuocl_food"
    const val ID_THUOCL_CAR = "remote_thuocl_car"
    const val ID_THUOCL_CAIJING = "remote_thuocl_caijing"
    const val ID_THUOCL_MEDICAL = "remote_thuocl_medical"
    const val ID_THUOCL_LAW = "remote_thuocl_law"
    const val ID_THUOCL_CHENGYU = "remote_thuocl_chengyu"
    const val ID_ZHWIKTIONARY = "remote_zhwiktionary"
    const val ID_ZHWIKI = "remote_zhwiki"

    val PRESET_IDS: Set<String> = setOf(
        ID_MOEGIRL,
        ID_FROST_EXTHOT,
        ID_ZHWIKI_WEB_SLANG,
        ID_FROST_GAME,
        ID_FROST_SPORT,
        ID_THUOCL_IT,
        ID_THUOCL_FOOD,
        ID_THUOCL_CAR,
        ID_THUOCL_CAIJING,
        ID_THUOCL_MEDICAL,
        ID_THUOCL_LAW,
        ID_THUOCL_CHENGYU,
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

    private fun frostCellRawUrl(fileName: String): String =
        "https://raw.githubusercontent.com/gaboolic/rime-frost/$RIME_FROST_COMMIT/cn_dicts_cell/$fileName"

    private val ALL_PRESETS: List<RemoteLexiconPreset> = listOf(
        RemoteLexiconPreset(
            id = ID_MOEGIRL,
            displayName = "萌娘百科社区词库 (ACG / B站 / 热梗)",
            categoryLabel = "社区/热梗",
            sizeLabel = "4.1 MB",
            subtitle = "开源萌娘百科 Rime 词表（约 10 万+ 词，带 SHA-256 校验），覆盖 B站、二次元、游戏、鬼畜与网络热梗",
            url = "https://github.com/outloudvi/mw2fcitx/releases/download/$MOEGIRL_RELEASE_TAG/moegirl.dict.yaml",
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "f7ed0e76e6bab529c43ff1fb59252e003267c4a339d83972b5b112d025e1b314",
            expectedBytes = 4_121_164L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_EXTHOT,
            displayName = "白霜 · 最新互联网热词补充",
            categoryLabel = "互联网/热词",
            sizeLabel = "50 KB",
            subtitle = "开源白霜拼音社区维护的新兴互联网与流行热词表（霸王茶姬、白人饭、阿米诺斯、八方来财等），秒级下载编译",
            url = frostCellRawUrl("exthot.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedBytes = 50_277L
        ),
        RemoteLexiconPreset(
            id = ID_ZHWIKI_WEB_SLANG,
            displayName = "维基 · 中国大陆网络用语与热梗",
            categoryLabel = "网络用语",
            sizeLabel = "9 KB",
            subtitle = "中文维基网络用语条目 Rime 词表（带 SHA-256 校验），轻量快速补齐经典与当代网络流行梗",
            url = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/$ZHWIKI_RELEASE_TAG/web-slang-$ZHWIKI_DATE.dict.yaml",
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "ca606427524e49ef67c2acf288677a0a43dcb67b3845e509039bc12dc15f0205",
            expectedBytes = 9_092L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_GAME,
            displayName = "白霜 · 游戏全量细胞词库",
            categoryLabel = "游戏/电竞",
            sizeLabel = "5.3 MB",
            subtitle = "开源白霜游戏细胞词库（原生 Rime YAML），海量覆盖热门手游、端游、主机与二游角色装备黑话",
            url = frostCellRawUrl("game.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedBytes = 5_328_481L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_SPORT,
            displayName = "白霜 · 体育赛事与球星词库",
            categoryLabel = "体育/赛事",
            sizeLabel = "436 KB",
            subtitle = "开源白霜体育细胞词库（原生 Rime YAML），覆盖足篮乒羽网、赛车与各大联赛球队球星",
            url = frostCellRawUrl("sport.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedBytes = 436_342L
        ),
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
            id = ID_THUOCL_CHENGYU,
            displayName = "清华 THUOCL · 成语俗语",
            categoryLabel = "文化/成语",
            sizeLabel = "167 KB",
            subtitle = "清华大学开源成语词库（约 8,500 词），大幅扩充常用与书面四字成语",
            url = thuoclRawUrl("THUOCL_chengyu.txt"),
            format = RemoteLexiconFormat.THUOCL_PLAIN_TSV,
            expectedBytes = 166_549L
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
