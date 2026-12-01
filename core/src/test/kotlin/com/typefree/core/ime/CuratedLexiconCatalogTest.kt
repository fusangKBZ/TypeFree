package com.typefree.core.ime

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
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
        assertEquals(3, packs.size)
        assertEquals(
            setOf(
                CuratedLexiconCatalog.PACK_ID_IDIOMS,
                CuratedLexiconCatalog.PACK_ID_DAILY_LIFE,
                CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS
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
    }
}
