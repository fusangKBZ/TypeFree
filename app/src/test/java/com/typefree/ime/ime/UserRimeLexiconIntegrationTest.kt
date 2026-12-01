package com.typefree.ime.ime

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.ExternalLexiconFormat
import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.predict.LexiconPrefixIndex
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets

class UserRimeLexiconIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeRimeClient : RimeSessionClient {
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = false
        override var wordCount: Int = 18000
        var deployCount: Int = 0
        var lastDeployedSchemaId: String = ""

        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean {
            deployCount++
            lastDeployedSchemaId = schemaId
            activeSchemaId = schemaId
            isDeployed = true
            return true
        }
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = false
        override fun processKeyText(keys: String): RimeContextSnapshot = RimeContextSnapshot()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot = RimeContextSnapshot()
        override fun selectCandidate(index: Int): String? = null
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "fake-1.17.0"
    }

    private fun seedBundledAssetsInto(sharedDir: File) {
        val cnDicts = File(sharedDir, "cn_dicts").apply { mkdirs() }
        val candidates = listOf(
            File("src/main/assets/rime/cn_dicts"),
            File("app/src/main/assets/rime/cn_dicts")
        )
        val sourceDir = candidates.firstOrNull { File(it, "8105.dict.yaml").isFile }
            ?: error("Could not locate bundled cn_dicts assets from ${File(".").absolutePath}")

        File(sourceDir, "8105.dict.yaml").copyTo(File(cnDicts, "8105.dict.yaml"), overwrite = true)
        File(sourceDir, "base.dict.yaml").copyTo(File(cnDicts, "base.dict.yaml"), overwrite = true)
    }

    @Test
    fun rimeDataManager_importsGboardAndTogglesSyncIntoRimeIceDictYaml() = runBlocking {
        val sharedDir = tempFolder.newFolder("shared")
        val userDir = tempFolder.newFolder("user")
        seedBundledAssetsInto(sharedDir)

        val bridge = FakeRimeClient()
        val dm = RimeDataManager(sharedDir = sharedDir, userDir = userDir, rimeBridge = bridge, appContext = null)

        val gboardContent = """
            # Gboard Dictionary version:2
            # Gboard Dictionary format:shortcut	word	language_tag	pos_tag
            hjm	哈基米		
            xyb	显眼包		
            tzbly	特种兵旅游		
            cq	重庆		
            14	1492862138@qq.com		
            gpt	ChatGPT		
        """.trimIndent()

        val preview = dm.previewExternalLexicon(
            fileName = "Gboard 词典.txt",
            inputStream = ByteArrayInputStream(gboardContent.toByteArray(StandardCharsets.UTF_8))
        )
        assertEquals(ExternalLexiconFormat.GBOARD_TXT, preview.format)
        assertEquals(4, preview.rimeEntries.size)
        assertEquals(1, preview.privacyFiltered.size)
        assertEquals(1, preview.shortcutCandidates.size)
        assertEquals("chong qing", preview.rimeEntries.first { it.word == "重庆" }.pinyin)
        assertEquals("ha ji mi", preview.rimeEntries.first { it.word == "哈基米" }.pinyin)

        val saved = dm.importParsedUserLexicon(
            displayName = preview.suggestedName,
            source = UserLexiconSource.GBOARD,
            entries = preview.rimeEntries
        )
        assertEquals("double_pinyin_flypy_14", bridge.lastDeployedSchemaId)
        assertEquals(1, bridge.deployCount)

        val rimeIceYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertTrue("Expected ${saved.relativeImportPath} in rime_ice.dict.yaml", rimeIceYaml.contains("- ${saved.relativeImportPath}"))

        // Disable removes table from rime_ice.dict.yaml
        assertTrue(dm.setUserLexiconEnabled(saved.id, false))
        val afterDisableYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertFalse(afterDisableYaml.contains("- ${saved.relativeImportPath}"))

        // Re-enable adds it back
        assertTrue(dm.setUserLexiconEnabled(saved.id, true))
        val afterEnableYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertTrue(afterEnableYaml.contains("- ${saved.relativeImportPath}"))

        // Delete removes both file and rime_ice.dict.yaml reference
        assertTrue(dm.deleteUserLexicon(saved.id))
        assertFalse(File(sharedDir, saved.relativeFilePath).exists())
        val afterDeleteYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertFalse(afterDeleteYaml.contains("- ${saved.relativeImportPath}"))
    }

    @Test
    fun rimeDataManager_importsAndClearsLocalContactsWithSurnamePolyphones() = runBlocking {
        val sharedDir = tempFolder.newFolder("shared_contacts")
        val userDir = tempFolder.newFolder("user_contacts")
        seedBundledAssetsInto(sharedDir)

        val bridge = FakeRimeClient()
        val dm = RimeDataManager(sharedDir = sharedDir, userDir = userDir, rimeBridge = bridge, appContext = null)

        val summary = dm.importLocalContactNames(
            listOf(
                "单明 (产品经理)",
                "解小芳",
                "曾国藩",
                "欧阳娜娜",
                "顺丰快递",
                "10086",
                "单明"
            )
        )
        assertNotNull(summary.descriptor)
        assertEquals(4, summary.importedCount)
        assertEquals(2, summary.skippedCount)

        val contactsFile = File(sharedDir, "cn_dicts/user_contacts.dict.yaml")
        assertTrue(contactsFile.isFile)
        val content = contactsFile.readText(StandardCharsets.UTF_8)
        assertTrue(content.contains("单明\tshan ming\t"))
        assertTrue(content.contains("解小芳\txie xiao fang\t"))
        assertTrue(content.contains("曾国藩\tzeng guo fan\t"))
        assertTrue(content.contains("欧阳娜娜\tou yang na na\t"))

        val rimeIceYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertTrue(rimeIceYaml.contains("- cn_dicts/user_contacts"))

        // Clear removes file and rime_ice entry cleanly
        assertTrue(dm.clearContactsLexicon())
        assertFalse(contactsFile.exists())
        assertTrue(dm.listUserLexicons().none { it.id == UserRimeLexiconManager.CONTACTS_LEXICON_ID })
        val afterClearYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertFalse(afterClearYaml.contains("cn_dicts/user_contacts"))
    }

    @Test
    fun curatedLexiconPack_togglesCleanlyIntoRimeAndL1Predictor_whileExcludingContactsFromL1() = runBlocking {
        val sharedDir = tempFolder.newFolder("shared_curated")
        val userDir = tempFolder.newFolder("user_curated")
        seedBundledAssetsInto(sharedDir)

        val bridge = FakeRimeClient()
        val dm = RimeDataManager(sharedDir = sharedDir, userDir = userDir, rimeBridge = bridge, appContext = null)

        // Import a local contact first so we can verify LexiconPrefixIndex excludes contacts
        dm.importLocalContactNames(listOf("欧阳娜娜", "司马长空"))
        assertTrue(File(sharedDir, "cn_dicts/user_contacts.dict.yaml").isFile)

        // Enable curated slang/trends pack
        val enabledDesc = dm.setCuratedLexiconPackEnabled(CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS, true)
        assertNotNull(enabledDesc)
        assertTrue(enabledDesc!!.enabled)
        assertEquals(UserLexiconSource.CURATED_PACK, enabledDesc.source)
        assertTrue(dm.isCuratedLexiconPackEnabled(CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS))

        val rimeIceYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertTrue(rimeIceYaml.contains("- cn_dicts/user_builtin_slang_trends"))

        // L1 prefix index picks up curated pack terms while strictly excluding local contacts
        val prefixIndex = LexiconPrefixIndex()
        prefixIndex.rebuildFromRimeSharedDir(sharedDir)
        assertTrue(
            "Curated pack phrase '特种兵旅游' should power L1 prefix prediction",
            "旅游" in prefixIndex.querySuffixes("特种兵")
        )
        assertTrue(
            "Curated pack phrase '情绪价值' should power L1 prefix prediction",
            "价值" in prefixIndex.querySuffixes("情绪")
        )
        assertFalse(
            "Local contact name must NEVER leak into L1 generic prefix predictions",
            "娜娜" in prefixIndex.querySuffixes("欧阳")
        )
        assertFalse(
            "Local contact name must NEVER leak into L1 generic prefix predictions",
            "长空" in prefixIndex.querySuffixes("司马")
        )

        // Disabling curated pack removes it from rime_ice.dict.yaml & L1 index
        dm.setCuratedLexiconPackEnabled(CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS, false)
        assertFalse(dm.isCuratedLexiconPackEnabled(CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS))
        val afterDisableYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertFalse(afterDisableYaml.contains("- cn_dicts/user_builtin_slang_trends"))
    }

    @Test
    fun remoteOpenLexicon_installsThuoclAndStreamingWikiDict_andRemovesCleanly() = runBlocking {
        val sharedDir = tempFolder.newFolder("shared_remote")
        val userDir = tempFolder.newFolder("user_remote")
        seedBundledAssetsInto(sharedDir)

        val bridge = FakeRimeClient()
        val dm = RimeDataManager(sharedDir = sharedDir, userDir = userDir, rimeBridge = bridge, appContext = null)

        // 1. THUOCL TSV offline stream -> local pinyin annotation + compressed weight + L1 indexing
        val thuoclPreset = RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_THUOCL_IT)!!
        val thuoclSample = """
            字符串 	 395499
            微服务架构 	 18000
            编译器 	 134456
            ChatGPT 	 99999
        """.trimIndent()
        val thuoclDesc = dm.installRemoteOpenLexiconFromStreamSync(
            preset = thuoclPreset,
            inputStream = ByteArrayInputStream(thuoclSample.toByteArray(StandardCharsets.UTF_8))
        )
        assertEquals(3, thuoclDesc.wordCount)
        assertEquals(UserLexiconSource.REMOTE_OPEN_SOURCE, thuoclDesc.source)
        val thuoclFile = File(sharedDir, thuoclDesc.relativeFilePath)
        assertTrue(thuoclFile.isFile)
        val thuoclContent = thuoclFile.readText(StandardCharsets.UTF_8)
        assertTrue(thuoclContent.contains("name: user_remote_thuocl_it"))
        assertTrue(thuoclContent.contains("字符串\tzi fu chuan\t"))
        assertFalse("Raw 395499 weight must be smoothly compressed", thuoclContent.contains("395499"))

        // 2. Streaming Rime .dict.yaml (Wiktionary/Wikipedia format) -> header rewrite without OOM
        val wikiPreset = RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_ZHWIKTIONARY)!!
        val wikiSample = """
            # Rime dictionary
            ---
            name: zhwiktionary
            version: "20261018"
            sort: by_weight
            ...
            阿尔卡拉斯	a er ka la si	100
            黑神话悟空	hei shen hua wu kong	150
            invalidAscii	abc	10
        """.trimIndent()
        val wikiDesc = dm.installRemoteOpenLexiconFromStreamSync(
            preset = wikiPreset,
            inputStream = ByteArrayInputStream(wikiSample.toByteArray(StandardCharsets.UTF_8))
        )
        assertEquals(2, wikiDesc.wordCount)
        val wikiFile = File(sharedDir, wikiDesc.relativeFilePath)
        val wikiContent = wikiFile.readText(StandardCharsets.UTF_8)
        assertTrue(wikiContent.contains("name: user_remote_zhwiktionary"))
        assertTrue(wikiContent.contains("阿尔卡拉斯\ta er ka la si\t100"))
        assertTrue(wikiContent.contains("黑神话悟空\thei shen hua wu kong\t150"))

        val rimeIceYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertTrue(rimeIceYaml.contains("- cn_dicts/user_remote_thuocl_it"))
        assertTrue(rimeIceYaml.contains("- cn_dicts/user_remote_zhwiktionary"))

        // L1 prefix index picks up small THUOCL phrases
        val prefixIndex = LexiconPrefixIndex()
        prefixIndex.rebuildFromRimeSharedDir(sharedDir)
        assertTrue("架构" in prefixIndex.querySuffixes("微服务"))

        // Remove uninstalls cleanly from disk & rime_ice.dict.yaml
        assertTrue(dm.removeRemoteOpenLexicon(RemoteLexiconCatalog.ID_THUOCL_IT))
        assertFalse(thuoclFile.exists())
        val afterRemoveYaml = File(sharedDir, "rime_ice.dict.yaml").readText(StandardCharsets.UTF_8)
        assertFalse(afterRemoveYaml.contains("- cn_dicts/user_remote_thuocl_it"))
        assertTrue(afterRemoveYaml.contains("- cn_dicts/user_remote_zhwiktionary"))
    }
}
