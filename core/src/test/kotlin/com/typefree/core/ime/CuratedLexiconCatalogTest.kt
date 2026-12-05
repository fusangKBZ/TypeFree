package com.typefree.core.ime

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.DomainHeatTracker
import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CuratedLexiconCatalogTest {

    private fun loadBundledConverterOrNull(): LocalHanziPinyinConverter? {
        val candidates = listOf(
            File("../app/src/main/assets/rime/cn_dicts"),
            File("app/src/main/assets/rime/cn_dicts")
        )
        val dir = candidates.firstOrNull { File(it, "8105.dict.yaml").isFile } ?: return null
        return LocalHanziPinyinConverter.loadFromFiles(
            charDictFile = File(dir, "8105.dict.yaml"),
            phraseDictFile = File(dir, "base.dict.yaml").takeIf { it.isFile }
        )
    }

    @Test
    fun allCuratedPacks_arePureHanziUniqueAndPrivacyFree() {
        val packs = CuratedLexiconCatalog.allPacks()
        assertEquals(8, packs.size)
        assertEquals(
            setOf(
                CuratedLexiconCatalog.PACK_ID_IDIOMS,
                CuratedLexiconCatalog.PACK_ID_DAILY_LIFE,
                CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS,
                CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES,
                CuratedLexiconCatalog.PACK_ID_SPORTS,
                CuratedLexiconCatalog.PACK_ID_TECH_INTERNET,
                CuratedLexiconCatalog.PACK_ID_ENTERTAINMENT,
                CuratedLexiconCatalog.PACK_ID_GAMING
            ),
            packs.map { it.id }.toSet()
        )

        for (pack in packs) {
            assertTrue("Pack ${pack.id} should contain >= 200 words (got ${pack.wordCount})", pack.wordCount >= 200)
            assertEquals("Pack ${pack.id} must not have duplicate words", pack.words.size, pack.words.distinct().size)
            for (word in pack.words) {
                assertTrue("Word '$word' in ${pack.id} must be pure Hanzi", LocalHanziPinyinConverter.isPureHanzi(word))
                assertNull(
                    "Word '$word' in ${pack.id} must not trigger privacy filter",
                    ExternalLexiconParser.detectPrivacyReason("", word)
                )
            }
            for ((overrideWord, overridePinyin) in pack.explicitPinyinOverrides) {
                assertNotNull(
                    "Explicit override '$overrideWord' -> '$overridePinyin' must be valid normalized pinyin",
                    LocalHanziPinyinConverter.normalizePinyinSequence(overridePinyin, expectedWord = overrideWord)
                )
            }
        }
    }

    @Test
    fun allCuratedPackWords_convertWith100PercentCoverageAgainstBundledRimeDicts() {
        val converter = loadBundledConverterOrNull()
            ?: error("Bundled rime cn_dicts/8105.dict.yaml must exist in workspace")

        for (pack in CuratedLexiconCatalog.allPacks()) {
            val entries = CuratedLexiconCatalog.buildEntries(pack.id, converter)
            val convertedWords = entries.map { it.word }.toSet()
            val missing = pack.words.filterNot { it in convertedWords }
            assertTrue(
                "All words in ${pack.id} must convert cleanly; missing=${missing.take(10)}",
                missing.isEmpty()
            )
            assertEquals(pack.wordCount, entries.size)
        }

        val idiomsByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_IDIOMS, converter)
            .associateBy { it.word }
        assertEquals("wai da zheng zhao", idiomsByWord["歪打正着"]?.pinyin)
        assertEquals("wei yu chou mou", idiomsByWord["未雨绸缪"]?.pinyin)
        assertEquals("pi ji tai lai", idiomsByWord["否极泰来"]?.pinyin)

        val dailyByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_DAILY_LIFE, converter)
            .associateBy { it.word }
        assertEquals("chong qing lao huo guo", dailyByWord["重庆老火锅"]?.pinyin)
        assertEquals("kong qi zha guo", dailyByWord["空气炸锅"]?.pinyin)

        val slangByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS, converter)
            .associateBy { it.word }
        assertEquals("jiang ben zeng xiao", slangByWord["降本增效"]?.pinyin)
        assertEquals("qing xu jia zhi", slangByWord["情绪价值"]?.pinyin)
        assertEquals("te zhong bing lv you", slangByWord["特种兵旅游"]?.pinyin)

        val memesByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES, converter)
            .associateBy { it.word }
        assertEquals("shui ling ling de", memesByWord["水灵灵地"]?.pinyin)
        assertEquals("tou gan hen zhong", memesByWord["偷感很重"]?.pinyin)
        assertEquals("dan mu hu ti", memesByWord["弹幕护体"]?.pinyin)
        assertEquals("han liu jia bei", memesByWord["汗流浃背"]?.pinyin)
        assertEquals("ka pi ba la", memesByWord["卡皮巴拉"]?.pinyin)
        assertEquals("hang bao le", memesByWord["夯爆了"]?.pinyin)

        val sportsByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_SPORTS, converter)
            .associateBy { it.word }
        assertEquals("chang chuan chong diao", sportsByWord["长传冲吊"]?.pinyin)
        assertEquals("sun xing min", sportsByWord["孙兴慜"]?.pinyin)
        assertEquals("quan hong chan", sportsByWord["全红婵"]?.pinyin)

        val techByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_TECH_INTERNET, converter)
            .associateBy { it.word }
        assertEquals("qian wang chang jiao", techByWord["潜望长焦"]?.pinyin)
        assertEquals("xiao long", techByWord["骁龙"]?.pinyin)
        assertEquals("ji ke", techByWord["极氪"]?.pinyin)

        val entByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_ENTERTAINMENT, converter)
            .associateBy { it.word }
        assertEquals("yi ren fen shi liang jue", entByWord["一人分饰两角"]?.pinyin)
        assertEquals("jia na dian ying jie", entByWord["戛纳电影节"]?.pinyin)

        val gamingByWord = CuratedLexiconCatalog.buildEntries(CuratedLexiconCatalog.PACK_ID_GAMING, converter)
            .associateBy { it.word }
        assertEquals("zhong shang xiao guo", gamingByWord["重伤效果"]?.pinyin)
        assertEquals("tan fan", gamingByWord["弹反"]?.pinyin)
        assertEquals("ming chao", gamingByWord["鸣潮"]?.pinyin)
    }

    @Test
    fun remoteLexiconCatalog_hasValidVerifiedPresetsAndSmoothThuoclWeightScaling() {
        val presets = RemoteLexiconCatalog.allPresets()
        assertEquals(22, presets.size)
        assertEquals(presets.size, presets.map { it.id }.distinct().size)
        assertEquals(RemoteLexiconCatalog.ID_LIVE_DAILY_HOTWORDS, presets.first().id)
        assertTrue(RemoteLexiconCatalog.liveDailyHotwordsPreset().isLiveRolling)
        assertEquals(3, RemoteLexiconCatalog.liveDailyHotwordsPreset().allSourceParts().size)
        val liveTypedParts = RemoteLexiconCatalog.liveDailyHotwordsPreset().allTypedSourceParts()
        assertEquals(3, liveTypedParts.size)
        assertEquals(com.typefree.core.ime.lexicon.RemoteLexiconFormat.SOGOU_SCEL, liveTypedParts[0].format)
        assertEquals(com.typefree.core.ime.lexicon.RemoteLexiconFormat.RIME_DICT_YAML, liveTypedParts[1].format)
        assertEquals(com.typefree.core.ime.lexicon.RemoteLexiconFormat.RIME_DICT_YAML, liveTypedParts[2].format)
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_CORRECTIONS))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_MOEGIRL))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_EXTHOT))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_ZHWIKI_WEB_SLANG))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_INDUSTRY_PRODUCT))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_PLACES_GEO))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_NAMES))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_SHULIHUA))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_LITERATURE_HISTORY))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_FOOD))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_GAME))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_SPORT))
        assertNotNull(RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_THUOCL_CHENGYU))

        val shaRegex = Regex("^[0-9a-f]{64}$")
        for (preset in presets) {
            assertTrue("Preset ID must be recognized", RemoteLexiconCatalog.isRemotePresetId(preset.id))
            for ((partUrl, partSha) in preset.allSourceParts()) {
                assertTrue("Preset URL must be HTTPS: $partUrl", partUrl.startsWith("https://"))
                partSha?.let { sha ->
                    assertTrue("Invalid SHA-256 format for ${preset.id}: $sha", shaRegex.matches(sha))
                }
            }
        }

        val wLow = RemoteLexiconCatalog.normalizeThuoclWeight(1L)
        val wMid = RemoteLexiconCatalog.normalizeThuoclWeight(1_000L)
        val wHigh = RemoteLexiconCatalog.normalizeThuoclWeight(400_000L)
        assertEquals(60, wLow)
        assertTrue(wMid in 600..900)
        assertTrue(wHigh in 1200..1500)
        assertTrue(wLow < wMid && wMid < wHigh)

        // Curated vertical packs use gentle base weight (650) so cold-start everyday words stay clean,
        // while general idiom & daily packs stay at 1000.
        assertEquals(1000, CuratedLexiconCatalog.findPack(CuratedLexiconCatalog.PACK_ID_IDIOMS)?.defaultWeight)
        assertEquals(1000, CuratedLexiconCatalog.findPack(CuratedLexiconCatalog.PACK_ID_DAILY_LIFE)?.defaultWeight)
        assertEquals(650, CuratedLexiconCatalog.findPack(CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES)?.defaultWeight)
        assertEquals(650, CuratedLexiconCatalog.findPack(CuratedLexiconCatalog.PACK_ID_GAMING)?.defaultWeight)

        // DomainHeatTracker smoke verification in :core
        val tracker = DomainHeatTracker()
        assertEquals(0, tracker.scoreBoostFor("弹幕护体"))
        tracker.recordCommittedWord("水灵灵地")
        assertTrue(tracker.scoreBoostFor("弹幕护体") > 0)
    }
}
