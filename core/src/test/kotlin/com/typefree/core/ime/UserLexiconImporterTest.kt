package com.typefree.core.ime

import com.typefree.core.ime.lexicon.ExternalLexiconFormat
import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.PinyinAnnotateMode
import com.typefree.core.ime.lexicon.ScelParser
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UserLexiconImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildSampleConverter(): LocalHanziPinyinConverter {
        val charLines = sequenceOf(
            "---",
            "name: 8105",
            "...",
            "哈\tha\t5000",
            "基\tji\t5000",
            "米\tmi\t5000",
            "显\txian\t5000",
            "眼\tyan\t5000",
            "包\tbao\t5000",
            "重\tzhong\t8000",
            "重\tchong\t2000",
            "庆\tqing\t5000",
            "银\tyin\t5000",
            "行\txing\t9000",
            "行\thang\t1000",
            "单\tdan\t9000",
            "单\tshan\t200",
            "解\tjie\t9000",
            "解\txie\t200",
            "曾\tceng\t9000",
            "曾\tzeng\t500",
            "小\txiao\t5000",
            "明\tming\t5000",
            "老\tlao\t5000",
            "师\tshi\t5000",
            "女\tnv\t5000",
            "绿\tlu\t1",
            "绿\tlv\t5000",
            "茶\tcha\t5000",
            "欧\tou\t5000",
            "阳\tyang\t5000",
            "万\twan\t5000",
            "俟\tsi\t5000"
        )
        val phraseLines = sequenceOf(
            "---",
            "name: base",
            "...",
            "重庆\tchong qing\t500000",
            "银行\tyin hang\t500000"
        )
        return LocalHanziPinyinConverter.loadFromLines(charLines, phraseLines)
    }

    @Test
    fun localPinyinConverter_resolvesWeightsPhrasesAndContactSurnames() {
        val converter = buildSampleConverter()

        // Highest-weight single-char reading (`lv` over `lu`)
        assertEquals("lv cha", converter.convert("绿茶"))
        assertEquals("nv", converter.convert("女"))

        // Phrase-level polyphone disambiguation from base.dict.yaml
        assertEquals("chong qing", converter.convert("重庆"))
        assertEquals("yin hang", converter.convert("银行"))

        // Standard mode vs Contact name surname polyphone override
        assertEquals("dan ming", converter.convert("单明", PinyinAnnotateMode.STANDARD))
        assertEquals("shan ming", converter.convert("单明", PinyinAnnotateMode.CONTACT_NAME))
        assertEquals("xie ming", converter.convert("解明", PinyinAnnotateMode.CONTACT_NAME))
        assertEquals("zeng xiao ming", converter.convert("曾小明", PinyinAnnotateMode.CONTACT_NAME))
        assertEquals("mo qi ming", converter.convert("万俟明", PinyinAnnotateMode.CONTACT_NAME))
    }

    @Test
    fun parseGboardTxt_splitsChineseAndMixedShortcutsAndFiltersPrivacy() {
        val converter = buildSampleConverter()
        val gboard = """
            # Gboard Dictionary version:2
            # Gboard Dictionary format:shortcut	word	language_tag	pos_tag
            hjm	哈基米		
            xyb	显眼包		
            14	1492862138@qq.com		
            @	@Wangzilong123		
            360	3605947710		
            gpt	ChatGPT		
            su7	小米SU7		
            钱包	Google钱包		
        """.trimIndent()

        val result = ExternalLexiconParser.parseBytes(
            fileName = "Gboard 词典805条.txt",
            bytes = gboard.toByteArray(StandardCharsets.UTF_8),
            converter = converter
        )

        assertEquals(ExternalLexiconFormat.GBOARD_TXT, result.format)
        assertEquals(listOf("哈基米" to "ha ji mi", "显眼包" to "xian yan bao"), result.rimeEntries.map { it.word to it.pinyin })
        assertEquals(3, result.privacyFiltered.size)
        assertTrue(result.privacyFiltered.any { it.word.contains("@qq.com") })
        assertTrue(result.privacyFiltered.any { it.word == "@Wangzilong123" })
        assertTrue(result.privacyFiltered.any { it.word == "3605947710" })

        // Mixed / pure English with ASCII shortcut become optional `;xx` snippet candidates
        assertEquals(
            listOf("gpt" to "ChatGPT", "su7" to "小米SU7"),
            result.shortcutCandidates.map { it.shortcut to it.word }
        )
    }

    @Test
    fun parseGboardTxt_includesAlphanumericShortcutsLikeSu7() {
        val converter = buildSampleConverter()
        val gboard = """
            # Gboard Dictionary version:2
            # Gboard Dictionary format:shortcut	word	language_tag	pos_tag
            gpt	ChatGPT		
            su7	小米SU7		
            钱包	Google钱包		
        """.trimIndent()

        val result = ExternalLexiconParser.parseBytes(
            fileName = "gboard.txt",
            bytes = gboard.toByteArray(StandardCharsets.UTF_8),
            converter = converter
        )

        assertEquals(
            listOf("gpt" to "ChatGPT", "su7" to "小米SU7"),
            result.shortcutCandidates.map { it.shortcut to it.word }
        )
        // Chinese shortcut `钱包` is skipped from ASCII `;xx` candidates
        assertEquals(1, result.skippedUnconvertibleCount)
    }

    @Test
    fun parseGboardZip_detectsEmbeddedTxt() {
        val converter = buildSampleConverter()
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("dictionary.txt"))
            val body = "# Gboard Dictionary version:2\nhjm\t哈基米\t\t\n"
            zos.write(body.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        val result = ExternalLexiconParser.parseBytes("my_gboard.zip", baos.toByteArray(), converter)
        assertEquals(ExternalLexiconFormat.GBOARD_ZIP, result.format)
        assertEquals("my_gboard", result.suggestedName)
        assertEquals(1, result.rimeEntries.size)
        assertEquals("哈基米", result.rimeEntries[0].word)
        assertEquals("ha ji mi", result.rimeEntries[0].pinyin)
    }

    @Test
    fun parseSyntheticScel_extractsExactPinyinAndWeight() {
        val bytes = buildSyntheticScel(
            title = "网络热词测试",
            pinyinTable = listOf(0 to "ha", 1 to "ji", 2 to "mi"),
            groups = listOf(
                Triple(listOf(0, 1, 2), "哈基米", 4321)
            )
        )
        assertTrue(ScelParser.isScelHeader(bytes))

        val parsed = ExternalLexiconParser.parseBytes("hotwords.scel", bytes, buildSampleConverter())
        assertEquals(ExternalLexiconFormat.SOGOU_SCEL, parsed.format)
        assertEquals("网络热词测试", parsed.suggestedName)
        assertEquals(1, parsed.rimeEntries.size)
        assertEquals("哈基米", parsed.rimeEntries[0].word)
        assertEquals("ha ji mi", parsed.rimeEntries[0].pinyin)
        assertEquals(4321, parsed.rimeEntries[0].weight)
    }

    @Test
    fun parseModernV5Scel_with439PinyinEntriesAnd0x26C4WordOffset_extractsHotwords() {
        val pyEntries = ArrayList<Pair<Int, String>>(439)
        val seed = listOf("wen", "ji", "er", "li", "na", "hou", "hui", "you", "qi")
        for (i in 0 until 413) {
            pyEntries.add(i to (seed.getOrNull(i) ?: "bang"))
        }
        for (i in 0 until 26) {
            pyEntries.add((413 + i) to ('A' + i).toString())
        }
        val bytes = buildModernV5Scel(
            title = "网络流行新词【官方推荐】",
            pinyinTable = pyEntries,
            groups = listOf(
                Triple(listOf(0, 1, 2), "文吉儿", 5703),
                Triple(listOf(3, 4), "厉娜", 2775),
                Triple(listOf(5, 6, 7, 8), "后会友期", 4129)
            )
        )
        assertTrue(ScelParser.isScelHeader(bytes))

        val parsed = ScelParser.parse(bytes)
        assertEquals("网络流行新词【官方推荐】", parsed.title)
        assertEquals(3, parsed.entries.size)
        val byWord = parsed.entries.associateBy { it.word }
        assertEquals("wen ji er", byWord["文吉儿"]?.pinyin)
        assertEquals(5703, byWord["文吉儿"]?.weight)
        assertEquals("li na", byWord["厉娜"]?.pinyin)
        assertEquals(2775, byWord["厉娜"]?.weight)
        assertEquals("hou hui you qi", byWord["后会友期"]?.pinyin)
        assertEquals(4129, byWord["后会友期"]?.weight)
    }

    @Test
    fun parsePlainTextAndRimeDictYaml_handlesAutoAnnotationAndExplicitPinyin() {
        val converter = buildSampleConverter()

        val plain = """
            # 纯词单
            哈基米
            重庆	500
            yin hang	银行	800
        """.trimIndent()
        val plainRes = ExternalLexiconParser.parseBytes("slang.txt", plain.toByteArray(StandardCharsets.UTF_8), converter)
        assertEquals(ExternalLexiconFormat.PLAIN_TEXT, plainRes.format)
        assertEquals(3, plainRes.rimeEntries.size)
        assertEquals("chong qing", plainRes.rimeEntries.first { it.word == "重庆" }.pinyin)
        assertEquals(500, plainRes.rimeEntries.first { it.word == "重庆" }.weight)
        assertEquals("yin hang", plainRes.rimeEntries.first { it.word == "银行" }.pinyin)
        assertEquals(800, plainRes.rimeEntries.first { it.word == "银行" }.weight)

        val rimeYaml = """
            ---
            name: custom_demo
            version: "1.0"
            ...
            绿茶	lv cha	200
            显眼包
        """.trimIndent()
        val yamlRes = ExternalLexiconParser.parseBytes("demo.dict.yaml", rimeYaml.toByteArray(StandardCharsets.UTF_8), converter)
        assertEquals(ExternalLexiconFormat.RIME_DICT_YAML, yamlRes.format)
        assertEquals("custom_demo", yamlRes.suggestedName)
        assertEquals(2, yamlRes.rimeEntries.size)
        assertEquals("xian yan bao", yamlRes.rimeEntries.first { it.word == "显眼包" }.pinyin)
    }

    @Test
    fun cleanContactDisplayName_stripsNotesAndNoise() {
        assertEquals("单明", ExternalLexiconParser.cleanContactDisplayName("单明 (技术部)"))
        assertEquals("曾小明", ExternalLexiconParser.cleanContactDisplayName("A-曾小明 13800138000"))
        assertEquals("解明", ExternalLexiconParser.cleanContactDisplayName("解明【老同学】"))
        assertNull(ExternalLexiconParser.cleanContactDisplayName("顺丰快递"))
        assertNull(ExternalLexiconParser.cleanContactDisplayName("John Doe"))
        assertNull(ExternalLexiconParser.cleanContactDisplayName("妈"))

        val (entries, skipped) = ExternalLexiconParser.convertContactNamesToEntries(
            listOf("单明(公司)", "曾小明", "顺丰快递", "单明"),
            buildSampleConverter()
        )
        assertEquals(2, entries.size)
        assertEquals(1, skipped)
        assertEquals("shan ming", entries.first { it.word == "单明" }.pinyin)
        assertEquals("zeng xiao ming", entries.first { it.word == "曾小明" }.pinyin)
    }

    @Test
    fun userRimeLexiconManager_persistsToggleDeleteAndContactsFixedId() {
        val sharedDir = tempFolder.newFolder("shared")
        val manager = UserRimeLexiconManager(sharedDir)
        val converter = buildSampleConverter()

        val gboardEntries = ExternalLexiconParser.parseBytes(
            "gboard.txt",
            "# Gboard Dictionary version:2\nhjm\t哈基米\t\t\n".toByteArray(StandardCharsets.UTF_8),
            converter
        ).rimeEntries

        val saved = manager.saveLexicon(
            displayName = "Gboard 词典805条",
            source = UserLexiconSource.GBOARD,
            entries = gboardEntries
        )
        assertTrue(saved.relativeImportPath.startsWith("cn_dicts/user_"))
        assertEquals(listOf(saved.relativeImportPath), manager.enabledImportTablePaths())

        // Disable removes from enabledImportTablePaths without deleting file
        assertTrue(manager.setEnabled(saved.id, false))
        assertTrue(manager.enabledImportTablePaths().isEmpty())
        assertFalse(manager.findLexicon(saved.id)!!.enabled)

        // Contacts uses reserved fixed ID `contacts` -> `cn_dicts/user_contacts.dict.yaml`
        val (contactEntries, _) = ExternalLexiconParser.convertContactNamesToEntries(listOf("单明"), converter)
        val contactsDesc = manager.saveLexicon(
            displayName = "本机通讯录人名",
            source = UserLexiconSource.CONTACTS,
            entries = contactEntries,
            fixedId = UserRimeLexiconManager.CONTACTS_LEXICON_ID
        )
        assertEquals("cn_dicts/user_contacts.dict.yaml", contactsDesc.relativeFilePath)
        assertEquals(listOf("cn_dicts/user_contacts"), manager.enabledImportTablePaths())

        // Delete removes file and manifest entry
        assertTrue(manager.deleteLexicon(contactsDesc.id))
        assertNull(manager.findLexicon(UserRimeLexiconManager.CONTACTS_LEXICON_ID))
    }

    private fun buildSyntheticScel(
        title: String,
        pinyinTable: List<Pair<Int, String>>,
        groups: List<Triple<List<Int>, String, Int>>
    ): ByteArray {
        val header = ByteArray(0x2628)
        // Magic
        val magic = byteArrayOf(0x40, 0x15, 0x00, 0x00, 0x44, 0x43, 0x53, 0x01, 0x01, 0x00, 0x00, 0x00)
        magic.copyInto(header, 0)
        // Title at 0x130
        title.toByteArray(StandardCharsets.UTF_16LE).copyInto(header, 0x130)
        // Pinyin table marker at 0x1540
        byteArrayOf(0x9D.toByte(), 0x01, 0x00, 0x00).copyInto(header, 0x1540)
        var pyPos = 0x1544
        for ((idx, py) in pinyinTable) {
            val pyBytes = py.toByteArray(StandardCharsets.UTF_16LE)
            writeU16Le(header, pyPos, idx)
            writeU16Le(header, pyPos + 2, pyBytes.size)
            pyBytes.copyInto(header, pyPos + 4)
            pyPos += 4 + pyBytes.size
        }

        val out = ByteArrayOutputStream()
        out.write(header)
        for ((pyIndices, word, weight) in groups) {
            writeU16LeToStream(out, 1) // sameCount
            writeU16LeToStream(out, pyIndices.size * 2)
            for (i in pyIndices) {
                writeU16LeToStream(out, i)
            }
            val wordBytes = word.toByteArray(StandardCharsets.UTF_16LE)
            writeU16LeToStream(out, wordBytes.size)
            out.write(wordBytes)
            writeU16LeToStream(out, 12) // extLen
            writeU16LeToStream(out, weight)
            out.write(ByteArray(10))
        }
        return out.toByteArray()
    }

    private fun buildModernV5Scel(
        title: String,
        pinyinTable: List<Pair<Int, String>>,
        groups: List<Triple<List<Int>, String, Int>>
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteArray(0x1540)
        byteArrayOf(0x40, 0x15, 0x00, 0x00, 0x45, 0x43, 0x53, 0x01, 0x01, 0x00, 0x00, 0x00).copyInto(header, 0)
        title.toByteArray(StandardCharsets.UTF_16LE).copyInto(header, 0x130)
        out.write(header)

        // Dynamic uint32_le pinyin count at 0x1540 (e.g. 439 = 0x01B7 for modern Sogou vE)
        val count = pinyinTable.size
        out.write(count and 0xFF)
        out.write((count ushr 8) and 0xFF)
        out.write((count ushr 16) and 0xFF)
        out.write((count ushr 24) and 0xFF)
        for ((idx, py) in pinyinTable) {
            val pyBytes = py.toByteArray(StandardCharsets.UTF_16LE)
            writeU16LeToStream(out, idx)
            writeU16LeToStream(out, pyBytes.size)
            out.write(pyBytes)
        }
        assertTrue("Modern 439-entry table must extend past legacy 0x2628", out.size() > 0x2628)

        for ((pyIndices, word, weight) in groups) {
            writeU16LeToStream(out, 1)
            writeU16LeToStream(out, pyIndices.size * 2)
            for (i in pyIndices) writeU16LeToStream(out, i)
            val wordBytes = word.toByteArray(StandardCharsets.UTF_16LE)
            writeU16LeToStream(out, wordBytes.size)
            out.write(wordBytes)
            writeU16LeToStream(out, 10)
            writeU16LeToStream(out, weight)
            out.write(ByteArray(8))
        }
        return out.toByteArray()
    }

    private fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeU16LeToStream(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
