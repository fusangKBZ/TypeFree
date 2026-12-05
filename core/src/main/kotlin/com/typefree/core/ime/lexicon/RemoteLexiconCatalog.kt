package com.typefree.core.ime.lexicon

import kotlin.math.ln

enum class RemoteLexiconFormat {
    THUOCL_PLAIN_TSV,
    RIME_DICT_YAML,
    SOGOU_SCEL
}

data class RemoteLexiconSourcePart(
    val url: String,
    val expectedSha256: String? = null,
    val format: RemoteLexiconFormat
)

/**
 * Verified open-source online lexicon preset downloadable on demand from GitHub
 * (zero APK size overhead).
 *
 * - Pinned presets carry immutable commit/release URLs and optional SHA-256 digests.
 * - Live rolling presets (`isLiveRolling = true`) track upstream main/master branches with
 *   ETag / `If-None-Match` incremental checks and always pass through [RimeDictSanitizePolicy].
 * - Multi-part presets may specify [secondaryUrls] (with matching [secondaryExpectedSha256s])
 *   that are merged into a single compiled Rime dictionary table.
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
    val isLargeWarning: Boolean = false,
    val isLiveRolling: Boolean = false,
    val secondaryUrls: List<String> = emptyList(),
    val secondaryExpectedSha256s: List<String> = emptyList(),
    val secondaryFormats: List<RemoteLexiconFormat> = emptyList()
) {
    /**
     * Ordered list of `(url, optionalExpectedSha256)` pairs that compose this preset.
     */
    fun allSourceParts(): List<Pair<String, String?>> {
        val parts = ArrayList<Pair<String, String?>>(1 + secondaryUrls.size)
        parts.add(url to expectedSha256)
        secondaryUrls.forEachIndexed { idx, extraUrl ->
            parts.add(extraUrl to secondaryExpectedSha256s.getOrNull(idx)?.takeIf { it.isNotBlank() })
        }
        return parts
    }

    /**
     * Ordered list of typed source parts preserving per-part format for mixed-source presets
     * (e.g. Sogou live `.scel` merged with Rime Frost `.dict.yaml`).
     */
    fun allTypedSourceParts(): List<RemoteLexiconSourcePart> {
        val parts = ArrayList<RemoteLexiconSourcePart>(1 + secondaryUrls.size)
        parts.add(RemoteLexiconSourcePart(url = url, expectedSha256 = expectedSha256, format = format))
        secondaryUrls.forEachIndexed { idx, extraUrl ->
            parts.add(
                RemoteLexiconSourcePart(
                    url = extraUrl,
                    expectedSha256 = secondaryExpectedSha256s.getOrNull(idx)?.takeIf { it.isNotBlank() },
                    format = secondaryFormats.getOrNull(idx) ?: format
                )
            )
        }
        return parts
    }
}

/**
 * Curated catalog of verified open-source community, daily hotwords, internet slang, domain &
 * encyclopedia lexicons:
 * - Daily Live Hotwords (`gaboolic/rime-frost` master `others` + `exthot`, ETag incremental sync)
 * - Moegirlpedia Rime dict (`outloudvi/mw2fcitx`, pinned release + SHA-256)
 * - Rime Frost community cell dicts & pronunciation corrections (`gaboolic/rime-frost`, pinned commit + SHA-256)
 * - Chinese Web Slang, Wiktionary & Wikipedia Rime dicts (`felixonmars/fcitx5-pinyin-zhwiki`, pinned release + SHA-256)
 * - Tsinghua University THUNLP THUOCL (`thunlp/THUOCL`, pinned commit)
 */
object RemoteLexiconCatalog {
    const val THUOCL_COMMIT = "a30ce79d895d01ab5132a5c74c29703ff7efb4cc"
    const val RIME_FROST_COMMIT = "5f335b5bdfa4ee88fae760c2981cad3969de1210"
    const val MOEGIRL_RELEASE_TAG = "20261024"
    const val ZHWIKI_RELEASE_TAG = "0.3.1"
    const val ZHWIKI_DATE = "20261018"
    const val SOGOU_OFFICIAL_HOTWORDS_SCEL_URL =
        "https://pinyin.sogou.com/d/dict/download_cell.php?id=4&name=%E7%BD%91%E7%BB%9C%E6%B5%81%E8%A1%8C%E6%96%B0%E8%AF%8D%E3%80%90%E5%AE%98%E6%96%B9%E6%8E%A8%E8%8D%90%E3%80%91"

    const val ID_LIVE_DAILY_HOTWORDS = "remote_live_daily_hotwords"
    const val ID_FROST_CORRECTIONS = "remote_frost_corrections"
    const val ID_MOEGIRL = "remote_moegirl"
    const val ID_FROST_EXTHOT = "remote_frost_exthot"
    const val ID_ZHWIKI_WEB_SLANG = "remote_zhwiki_web_slang"
    const val ID_FROST_INDUSTRY_PRODUCT = "remote_frost_industry_product"
    const val ID_FROST_PLACES_GEO = "remote_frost_places_geo"
    const val ID_FROST_NAMES = "remote_frost_names"
    const val ID_FROST_SHULIHUA = "remote_frost_shulihua"
    const val ID_FROST_LITERATURE_HISTORY = "remote_frost_literature_history"
    const val ID_FROST_FOOD = "remote_frost_food"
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
        ID_LIVE_DAILY_HOTWORDS,
        ID_FROST_CORRECTIONS,
        ID_MOEGIRL,
        ID_FROST_EXTHOT,
        ID_ZHWIKI_WEB_SLANG,
        ID_FROST_INDUSTRY_PRODUCT,
        ID_FROST_PLACES_GEO,
        ID_FROST_NAMES,
        ID_FROST_SHULIHUA,
        ID_FROST_LITERATURE_HISTORY,
        ID_FROST_FOOD,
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

    fun liveDailyHotwordsPreset(): RemoteLexiconPreset =
        ALL_PRESETS.first { it.id == ID_LIVE_DAILY_HOTWORDS }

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

    private fun frostCnDictRawUrl(fileName: String): String =
        "https://raw.githubusercontent.com/gaboolic/rime-frost/$RIME_FROST_COMMIT/cn_dicts/$fileName"

    private val ALL_PRESETS: List<RemoteLexiconPreset> = listOf(
        RemoteLexiconPreset(
            id = ID_LIVE_DAILY_HOTWORDS,
            displayName = "每日热词实时订阅 (搜狗全网热词 + 知乎热榜 + 网络新梗)",
            categoryLabel = "实时日更",
            sizeLabel = "~410 KB",
            subtitle = "融合搜狗官方实时《网络流行新词》(.scel) + 白霜知乎热榜与网络新梗，覆盖微博/抖音/小红书/综艺热点，支持自动按天保鲜与防污染限权",
            url = SOGOU_OFFICIAL_HOTWORDS_SCEL_URL,
            format = RemoteLexiconFormat.SOGOU_SCEL,
            expectedBytes = 415_000L,
            isLiveRolling = true,
            secondaryUrls = listOf(
                "https://raw.githubusercontent.com/gaboolic/rime-frost/master/cn_dicts/others.dict.yaml",
                "https://raw.githubusercontent.com/gaboolic/rime-frost/master/cn_dicts_cell/exthot.dict.yaml"
            ),
            secondaryFormats = listOf(
                RemoteLexiconFormat.RIME_DICT_YAML,
                RemoteLexiconFormat.RIME_DICT_YAML
            )
        ),
        RemoteLexiconPreset(
            id = ID_FROST_CORRECTIONS,
            displayName = "白霜 · 常见易错读音纠错表",
            categoryLabel = "容错/纠错",
            sizeLabel = "7 KB",
            subtitle = "补齐日常容易念错音导致打不出字的词条（角色/模样/道行/馄饨/纨绔子弟等），低权重容错不抢正确拼写",
            url = frostCnDictRawUrl("corrections.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "18161a6286a8751da2cae0777eafba3b8b4957dbacbe31ce2b3bfac90478cc2a",
            expectedBytes = 6_885L
        ),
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
            id = ID_FROST_INDUSTRY_PRODUCT,
            displayName = "白霜 · 数码与消费产品品牌库",
            categoryLabel = "数码/品牌",
            sizeLabel = "109 KB",
            subtitle = "补齐手机、数码硬件、家电与消费品牌产品线专名（带 SHA-256 校验），极轻极快",
            url = frostCellRawUrl("industry_product.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "83bac41f9c637d5653772a4a20665cd10f73ac1762cc3a979b236a65a6c8d8e0",
            expectedBytes = 108_977L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_PLACES_GEO,
            displayName = "白霜 · 中国地名与地理专名",
            categoryLabel = "地名/出行",
            sizeLabel = "250 KB",
            subtitle = "合并中国行政地名与山川地理专名（带 SHA-256 校验），填地址、聊出行更少翻页",
            url = frostCellRawUrl("place.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "1e947590ffdb2974f3d79a5671597030cd6f5b03ffc83049152259168c24adc1",
            expectedBytes = 249_221L,
            secondaryUrls = listOf(frostCellRawUrl("geography.dict.yaml")),
            secondaryExpectedSha256s = listOf(
                "f78cec3f88f6bbcb8970c6174d68819df16d0f1a7731fa8ecf30f7e15602b956"
            )
        ),
        RemoteLexiconPreset(
            id = ID_FROST_NAMES,
            displayName = "白霜 · 常见人名与名人词库",
            categoryLabel = "人名/通用",
            sizeLabel = "589 KB",
            subtitle = "覆盖海量常见中文姓名与公众人物名（带 SHA-256 校验），日常聊天打人名一步到位",
            url = frostCellRawUrl("name2.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "556cf9fa06032a6b41fb0727eed1e93dd739a6fde6c48a4d90b00a9a9272e5b4",
            expectedBytes = 588_787L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_SHULIHUA,
            displayName = "白霜 · 数理化与理工科术语",
            categoryLabel = "科研/理工",
            sizeLabel = "1.3 MB",
            subtitle = "覆盖数学、物理、化学、生物与工程学科专业词汇（带 SHA-256 校验），学生/研发刚需",
            url = frostCellRawUrl("shulihua.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "87fd06c33065443f68a16ab2faa3f12ec0c42b4cd582a1b18001bc5b599d008e",
            expectedBytes = 1_328_820L
        ),
        RemoteLexiconPreset(
            id = ID_FROST_LITERATURE_HISTORY,
            displayName = "白霜 · 文学诗词与历史百科",
            categoryLabel = "文史/诗词",
            sizeLabel = "1.8 MB",
            subtitle = "合并古典诗词名句、文学作品与中外历史事件人物（带 SHA-256 校验），大幅提升书面表达",
            url = frostCellRawUrl("literature.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "659e2edb62f5344de116ce458c1605dc992874545726e0b01917c865ae2eeb3b",
            expectedBytes = 1_863_537L,
            secondaryUrls = listOf(frostCellRawUrl("history.dict.yaml")),
            secondaryExpectedSha256s = listOf(
                "ef2a7e08e9d2729d36d1e24cbd3f3444cca1b0eb4fae11cc0e0f925cf1525305"
            )
        ),
        RemoteLexiconPreset(
            id = ID_FROST_FOOD,
            displayName = "白霜 · 美食外卖与茶饮大词库",
            categoryLabel = "生活/美食",
            sizeLabel = "4.5 MB",
            subtitle = "超全各地菜名、外卖点单、连锁餐饮与新茶饮词汇（带 SHA-256 校验），远超精简饮食库",
            url = frostCellRawUrl("food.dict.yaml"),
            format = RemoteLexiconFormat.RIME_DICT_YAML,
            expectedSha256 = "1423b4aa5a421145454dff855c0c3a4b2a8540ec3e45dea95ace3870f2996cd7",
            expectedBytes = 4_573_505L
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
