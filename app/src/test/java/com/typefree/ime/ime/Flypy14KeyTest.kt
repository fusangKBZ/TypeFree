package com.typefree.ime.ime

import android.view.inputmethod.InputConnection
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InMemoryKeyValueStore
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.JvmAesGcmCipher
import com.typefree.ime.data.SecretVault
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import com.typefree.ime.ime.engine.Flypy14MixedInputMatcher
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.panels.EmojiCatalog
import com.typefree.ime.ime.panels.EmojiCategory
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Flypy14KeyTest {

    private class FakeFlypy14RimeClient : RimeSessionClient {
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 18000

        private val buffer = StringBuilder()
        private var partialPrefix: String = ""

        private val fixtures: Map<String, Pair<String, List<RimeCandidate>>> = mapOf(
            "CA" to ("CA" to listOf(
                RimeCandidate("中", "zhong"),
                RimeCandidate("从", "cong"),
                RimeCandidate("扎", "zha"),
                RimeCandidate("擦", "ca")
            )),
            "CAGO" to ("CA GO" to listOf(
                RimeCandidate("中国", "zhong guo"),
                RimeCandidate("从过", "cong guo")
            )),
            "vs'GO" to ("vs'GO" to listOf(
                RimeCandidate("中国", "zhong guo"),
                RimeCandidate("钟锅", "zhong guo")
            )),
            "cs'GO" to ("cs'GO" to listOf(
                RimeCandidate("从过", "cong guo"),
                RimeCandidate("从", "cong")
            )),
            "va'GO" to ("va'GO" to listOf(
                RimeCandidate("扎锅", "zha guo")
            )),
            "vs'go" to ("vs'go" to listOf(
                RimeCandidate("中国", "zhong guo")
            )),
            "vA" to ("vA" to listOf(
                RimeCandidate("中", "zhong"),
                RimeCandidate("扎", "zha")
            )),
            "lO" to ("lO" to listOf(
                RimeCandidate("落", "luo"),
                RimeCandidate("列", "lie")
            )),
            "BCJ" to ("BC J" to listOf(
                RimeCandidate("冰激", "bing ji"),
                RimeCandidate("表姐", "biao jie")
            )),
            "BUGC" to ("BU GC" to listOf(
                RimeCandidate("你好", "ni hao"),
                RimeCandidate("不会", "bu hui"),
                RimeCandidate("你会", "ni hui"),
                RimeCandidate("不好", "bu hao")
            )),
            "BU'GC" to ("BU'GC" to listOf(
                RimeCandidate("你好", "ni hao"),
                RimeCandidate("不会", "bu hui"),
                RimeCandidate("你会", "ni hui"),
                RimeCandidate("不好", "bu hao")
            )),
            "bu'hv" to ("bu'hv" to listOf(
                RimeCandidate("不会", "bu hui")
            )),
            "bu'GC" to ("bu'GC" to listOf(
                RimeCandidate("不会", "bu hui"),
                RimeCandidate("不好", "bu hao")
            )),
            "ni'hc" to ("ni'hc" to listOf(
                RimeCandidate("你好", "ni hao")
            )),
            "ni'GC" to ("ni'GC" to listOf(
                RimeCandidate("你好", "ni hao"),
                RimeCandidate("你会", "ni hui")
            )),
            "BUGCmA" to ("BU GC mA" to listOf(
                RimeCandidate("你好吗", "ni hao ma"),
                RimeCandidate("你好", "ni hao"),
                RimeCandidate("不会", "bu hui")
            )),
            "ni'hc'mA" to ("ni'hc'mA" to listOf(
                RimeCandidate("你好吗", "ni hao ma")
            ))
        )

        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }

        override fun processKey(keyCode: Int, mask: Int): Boolean {
            if (keyCode == RimeBridge.XK_BackSpace) {
                if (partialPrefix.isNotEmpty()) {
                    partialPrefix = ""
                } else if (buffer.isNotEmpty()) {
                    buffer.deleteCharAt(buffer.length - 1)
                }
                return true
            }
            buffer.append(keyCode.toChar())
            return true
        }

        override fun processKeyText(keys: String): RimeContextSnapshot {
            partialPrefix = ""
            buffer.clear()
            buffer.append(keys)
            return getContext(pageSize)
        }

        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            val raw = buffer.toString()
            if (partialPrefix.isNotEmpty() && raw == "cs'GO") {
                return RimeContextSnapshot(
                    preedit = "${partialPrefix}GO",
                    rawInput = raw,
                    candidates = listOf(RimeCandidate("过", "guo"), RimeCandidate("国", "guo"))
                )
            }
            val hit = fixtures[raw]
            return RimeContextSnapshot(
                preedit = hit?.first ?: raw,
                rawInput = raw,
                candidates = hit?.second.orEmpty().take(maxCandidates)
            )
        }

        override fun selectCandidate(index: Int): String? {
            val raw = buffer.toString()
            if (raw == "cs'GO" && index == 1) {
                partialPrefix = "从"
                return null
            }
            val picked = getContext(pageSize).candidates.getOrNull(index)?.text
            if (picked != null) {
                partialPrefix = ""
                buffer.clear()
            }
            return picked
        }

        override fun commitComposition(): String? {
            val first = getContext(pageSize).candidates.firstOrNull()?.text
            partialPrefix = ""
            buffer.clear()
            return first
        }

        override fun getCommit(): String? = null
        override fun clearComposition() {
            partialPrefix = ""
            buffer.clear()
        }

        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "fake-1.17.0"
    }

    @Test
    fun keyLayout_coversAll26LettersOnce_withXiaoheHints_and14KeysTotal() {
        val allSpecs = Flypy14KeyHelper.KEY_ROWS.flatten()
        assertEquals(14, allSpecs.size)
        assertEquals(listOf(5, 5, 4), Flypy14KeyHelper.KEY_ROWS.map { it.size })

        val coveredLetters = mutableListOf<Char>()
        val dualTokens = mutableSetOf<Char>()
        for (spec in allSpecs) {
            coveredLetters.add(spec.leftChar)
            assertTrue("Left hint missing for ${spec.leftChar}", spec.leftHint.isNotBlank())
            if (spec.isDual) {
                coveredLetters.add(spec.rightChar!!)
                assertTrue("Right hint missing for ${spec.rightChar}", spec.rightHint.isNotBlank())
                assertTrue("Duplicate dual tap token ${spec.tapToken}", dualTokens.add(spec.tapToken))
            } else {
                assertTrue(spec.leftChar in setOf('l', 'm'))
                assertEquals(spec.leftChar, spec.tapToken)
            }
        }
        assertEquals(26, coveredLetters.size)
        assertEquals(('a'..'z').toSet(), coveredLetters.toSet())
        assertEquals(12, dualTokens.size)
        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "~", "!", "@", "?"),
            allSpecs.map { it.topSymbol }
        )
    }

    @Test
    fun xiaoheMapAndSyllableMatcher_handlesZeroInitialsMixedSwipesAndSoloKeys() {
        assertEquals("a", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["aa"])
        assertEquals("ai", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["ad"])
        assertEquals("ai", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["ai"])
        assertEquals("an", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["aj"])
        assertEquals("ang", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["ah"])
        assertEquals("er", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["er"])
        assertEquals("zhong", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["vs"])
        assertEquals("nve", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["nt"])
        assertEquals("lv", Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN["lv"])

        val ca = Flypy14KeyHelper.matchLeadingSyllables("CA", preferredSyllable = "zhong")
        assertEquals("zhong", ca.first())
        assertTrue(ca.containsAll(listOf("zhong", "cong", "zha", "ca")))

        val mixedLeftSwipe = Flypy14KeyHelper.matchLeadingSyllables("vA")
        assertEquals(setOf("zhong", "zha"), mixedLeftSwipe.toSet())

        val soloL = Flypy14KeyHelper.matchLeadingSyllables("lO")
        assertTrue(soloL.containsAll(listOf("luo", "lie")))

        val singleC = Flypy14KeyHelper.matchLeadingSyllables("C")
        assertEquals(listOf("zh", "c"), singleC)

        // Zero-initial `ai` disambiguation picks `ad` for AD and `ai` for AU
        assertEquals("ad", Flypy14KeyHelper.resolveReplacementForSlot("ai", "AD"))
        assertEquals("ai", Flypy14KeyHelper.resolveReplacementForSlot("ai", "AU"))

        // Skips already-exact 2-letter prefix `vs` and targets `GO`
        val slot = Flypy14KeyHelper.findFirstAmbiguousSlot("vsGO")
        assertEquals(2, slot?.startIndex)
        assertEquals("GO", slot?.rawTokens)
        assertEquals(1, slot?.syllableIndex)
    }

    @Test
    fun formatFlypy14Preedit_rendersCleanPinyinAndTrailingPartialToken() {
        assertEquals(
            "zhong guo",
            Flypy14KeyHelper.formatFlypy14Preedit(rimePreedit = "CA GO", topCandidateComment = "zhong guo")
        )
        assertEquals(
            "今天 zhong g/h",
            Flypy14KeyHelper.formatFlypy14Preedit(rimePreedit = "今天vs'G", topCandidateComment = "zhong")
        )
    }

    @Test
    fun rimeInputEngine_flypy14TapSwipeLockAndBackspaceRollback() {
        val client = FakeFlypy14RimeClient()
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            externalEnhancedSchemePredicate = { false }
        )
        assertEquals("double_pinyin_flypy_14", client.activeSchemaId)

        // Tap C, A, G, O
        for (ch in "CAGO") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        val state1 = engine.state.value
        assertTrue(state1.isComposing)
        assertEquals("中国", state1.candidates.firstOrNull()?.text)
        assertEquals("zhong guo", state1.preedit)
        assertTrue("zhong" in state1.t9Syllables)

        // Lock first ambiguous slot to "zhong" -> "vs'GO"; automatically advances to next syllable ("guo")
        engine.lockT9Syllable("zhong")
        val stateLocked1 = engine.state.value
        assertEquals("vs'GO", stateLocked1.rawCode)
        assertEquals(listOf("zhong"), stateLocked1.lockedSyllables)
        assertTrue("guo" in stateLocked1.t9Syllables)

        // Continuously lock second syllable "guo" -> "vs'go", ready to select whole phrase "中国"
        engine.lockT9Syllable("guo")
        val stateLocked2 = engine.state.value
        assertEquals("vs'go", stateLocked2.rawCode)
        assertEquals(listOf("zhong", "guo"), stateLocked2.lockedSyllables)
        assertTrue(stateLocked2.t9Syllables.isEmpty())
        assertEquals("中国", stateLocked2.candidates.firstOrNull()?.text)

        // Tapping locked syllable[1] ("guo") unlocks just the 2nd syllable back to "vs'GO"
        engine.unlockFlypy14SyllableAt(1)
        val stateUnlocked2 = engine.state.value
        assertEquals("vs'GO", stateUnlocked2.rawCode)
        assertEquals(listOf("zhong"), stateUnlocked2.lockedSyllables)
        assertTrue("guo" in stateUnlocked2.t9Syllables)

        // Tapping locked syllable[0] ("zhong") unlocks back to "CA'GO" and restores 1st syllable options
        engine.unlockFlypy14SyllableAt(0)
        val stateUnlocked1 = engine.state.value
        assertEquals(emptyList<String>(), stateUnlocked1.lockedSyllables)
        assertTrue(stateUnlocked1.t9Syllables.containsAll(listOf("zhong", "cong", "zha", "ca")))

        // Re-lock "zhong" -> "vs'GO", then backspace O, G -> "vs", then unlock "vs" -> "CA"
        engine.lockT9Syllable("zhong")
        engine.onKey(KeyInput.Backspace())
        engine.onKey(KeyInput.Backspace())
        assertEquals("vs", engine.state.value.rawCode)
        engine.onKey(KeyInput.Backspace())
        assertEquals("CA", engine.state.value.rawCode)
        assertEquals("中", engine.state.value.candidates.firstOrNull()?.text)

        // Enter commits Chinese candidate rather than raw uppercase tokens
        val committed = engine.onKey(KeyInput.Enter) as? EngineResult.Commit
        assertEquals("中", committed?.text)
        assertFalse(engine.state.value.isComposing)
    }

    @Test
    fun swipeSwitchesTheSameSlotAndKeepsTheNativeSelectionInSync() {
        val engine = RimeInputEngine(FakeFlypy14RimeClient(), InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        "CAGO".forEach { engine.onKey(KeyInput.CharKey(it)) }
        val pages = engine.state.value.t9Syllables
        engine.browseSyllable("cong")
        assertEquals("从过", engine.state.value.candidates.first().text)
        assertEquals(pages, engine.syllableBrowse?.options)
        engine.browseSyllable("zhong")
        assertEquals("vs'GO", engine.state.value.rawCode)
        assertEquals(listOf("zhong"), engine.state.value.lockedSyllables)
        engine.browseSyllable("")
        assertEquals("CAGO", engine.state.value.rawCode)
        assertTrue(engine.state.value.lockedSyllables.isEmpty())
        engine.browseSyllable("cong")
        engine.browseSyllable("zhong")
        assertEquals(EngineResult.Commit("钟锅", false), engine.select(1))
        assertEquals(null, engine.syllableBrowse)
    }

    @Test
    fun browsingCombosRestoresOriginalSlotsAndAllowsPickingTheNextSound() {
        val engine = RimeInputEngine(FakeFlypy14RimeClient(), InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        "BUGC".forEach { engine.onKey(KeyInput.CharKey(it)) }
        engine.browseSyllable("ni hao")
        assertEquals("ni'hc", engine.state.value.rawCode)
        engine.browseSyllable("bu")
        assertEquals("bu'GC", engine.state.value.rawCode)
        engine.browseSyllable(null)
        assertEquals(null, engine.syllableBrowse)
        engine.browseSyllable("hui")
        assertEquals("bu'hv", engine.state.value.rawCode)
        assertEquals(listOf("bu", "hui"), engine.state.value.lockedSyllables)
        engine.browseSyllable("")
        assertEquals("bu'GC", engine.state.value.rawCode)
        engine.browseSyllable("hui")
        engine.onKey(KeyInput.Backspace())
        assertEquals(null, engine.syllableBrowse)
        assertEquals("bu'GC", engine.state.value.rawCode)
    }

    @Test
    fun partialSelection_clearsLockedSyllables_andAdvancesPinyinOptionsToNextSyllable() {
        val client = FakeFlypy14RimeClient()
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            externalEnhancedSchemePredicate = { false }
        )
        for (ch in "CAGO") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        engine.lockT9Syllable("cong")
        assertEquals(listOf("cong"), engine.state.value.lockedSyllables)

        // Partial selection (index 1 picks "从" while "GO" remains)
        val res = engine.select(1)
        assertEquals(EngineResult.Consumed, res)
        val afterPartial = engine.state.value
        assertTrue(afterPartial.isComposing)
        assertEquals(emptyList<String>(), afterPartial.lockedSyllables)
        assertEquals("过", afterPartial.candidates.firstOrNull()?.text)
        assertTrue("guo" in afterPartial.t9Syllables)
    }

    @Test
    fun insertSpace_chainsPredictionCandidatesBeforeInsertingLiteralSpace() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = AppRepository(
                appContext = null,
                publicStore = InMemoryKeyValueStore(),
                secretVault = SecretVault(store = InMemoryKeyValueStore(), cipher = JvmAesGcmCipher())
            )
            val committed = mutableListOf<String>()
            val state = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true,
                    activeInputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
                    predictionCandidates = listOf(FlypyCandidate(text = "方案"), FlypyCandidate(text = "计划"))
                )
            )
            val host = object : ImeHostCallbacks {
                override val scope: CoroutineScope = scope
                override val repository: AppRepository = repo
                override val aiEngine: AiPipelineEngine = AiPipelineEngine()
                override val stateFlow: MutableStateFlow<ImeUiState> = state
                override fun currentInputConnection(): InputConnection? = null
                override fun performKeyFeedback(strong: Boolean) {}
                override fun performHaptic(strong: Boolean) {}
                override fun showQuickActionToast(message: String) {}
                override fun commitDirectText(
                    text: String,
                    recordUndo: Boolean,
                    markManualEdit: Boolean,
                    playFeedback: Boolean
                ) {
                    committed.add(text)
                }
                override fun pushUndoSnapshot(snapshot: UndoSnapshot?) {}
                override fun peekTopUndoSnapshot(): UndoSnapshot? = null
                override fun recordManualEditTouch() {}
                override fun tryAutoLearnFromRecentEdit() {}
                override fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String) {}
                override fun clearAutoLearnBaseline() {}
                override fun readSelectedTextSafely(): String = ""
                override fun readSurroundingBeforeCursor(maxChars: Int): String = ""
                override fun readFullEditorTextSafely(): String = ""
                override fun readSystemClipboardText(): String = ""
                override fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean) {}
                override fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File = wavFile
                override fun getLastRecordingWavFile(): File = File("dummy.wav")
                override fun hasRetryWavFile(): Boolean = false
            }

            val controller = TypingController(host = host)

            // 1st Space confirms prediction[0] ("方案") instead of inserting space
            controller.insertSpace()
            assertEquals(listOf("方案"), committed)

            // Simulate next chained prediction and confirm via 2nd Space
            state.update { it.copy(predictionCandidates = listOf(FlypyCandidate(text = "评审"))) }
            controller.insertSpace()
            assertEquals(listOf("方案", "评审"), committed)

            // Once predictions are empty, Space inserts literal " "
            state.update { it.copy(predictionCandidates = emptyList()) }
            controller.insertSpace()
            assertEquals(listOf("方案", "评审", " "), committed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun schemaAsset_isPresentInRimeAssetsAndRegisteredInDataManager() {
        val schemaFile = listOf(
            File("src/main/assets/rime/double_pinyin_flypy_14.schema.yaml"),
            File("app/src/main/assets/rime/double_pinyin_flypy_14.schema.yaml")
        ).firstOrNull { it.isFile }
        assertTrue("double_pinyin_flypy_14.schema.yaml must exist", schemaFile != null)
        val text = schemaFile!!.readText(Charsets.UTF_8)
        assertTrue(text.contains("schema_id: double_pinyin_flypy_14"))
        assertTrue(text.contains("prism: double_pinyin_flypy_14"))
        assertTrue(text.contains("derive/^[cv](.)$/C$1/"))
        assertTrue(text.contains("derive/^(.)[cv]$/$1C/"))
        assertTrue(text.contains("table_translator@melt_eng"))
        assertTrue(text.contains("table_translator@cn_en"))
        assertTrue(text.contains("user_dict: en_dicts/cn_en_flypy"))
        assertTrue("double_pinyin_flypy_14.schema.yaml" in RimeDataManager.BUILTIN_ASSET_FILES)
    }

    @Test
    fun flypy14MixedInput_supportsAmbiguousTapsSwipeConstraintsDynamicCommandsAndSnippets() {
        val matcher = Flypy14MixedInputMatcher()
        val cnEnFile = listOf(
            File("src/main/assets/rime/en_dicts/cn_en_flypy.txt"),
            File("app/src/main/assets/rime/en_dicts/cn_en_flypy.txt")
        ).firstOrNull { it.isFile }
        assertTrue("en_dicts/cn_en_flypy.txt asset must exist", cnEnFile != null)
        val loaded = cnEnFile!!.inputStream().use { matcher.loadCnEnFlypyStream(it) }
        assertTrue("Expected >= 200 cn_en_flypy entries loaded (got $loaded)", loaded >= 200)

        // 1. Ambiguous dual-key tap matching & hybrid swipe constraints
        assertTrue("BCJ" in setOf(Flypy14MixedInputMatcher.toFlypy14Signature("bvj")))
        assertEquals("B站", matcher.match("BCJ", hasRimeChineseCandidates = true).firstOrNull()?.text)
        assertEquals("B站", matcher.match("bCJ", hasRimeChineseCandidates = true).firstOrNull()?.text)
        assertFalse("nCJ must not match B站", matcher.match("nCJ", hasRimeChineseCandidates = true).any { it.text == "B站" })
        assertEquals("WiFi", matcher.match("QUDU", hasRimeChineseCandidates = false).firstOrNull()?.text)
        assertEquals("PDF", matcher.match("ODD", hasRimeChineseCandidates = false).firstOrNull()?.text)
        assertTrue(matcher.match("CGAT", hasRimeChineseCandidates = false).any { it.text == "ChatGPT" })
        assertTrue(matcher.match("DEEO", hasRimeChineseCandidates = false).any { it.text == "DeepSeek" })
        assertTrue(matcher.match("deep", hasRimeChineseCandidates = false).any { it.text == "DeepSeek" })

        // 2. Engine integration: Chinese #0 stays anchored while mixed candidate surfaces at #1 and commits cleanly
        val client = FakeFlypy14RimeClient()
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            externalEnhancedSchemePredicate = { false },
            flypy14MixedMatcher = matcher
        )
        engine.updateSnippets(
            listOf(
                SnippetEntry(title = "邮箱", voiceTriggers = "", flypyCode = ";yx", content = "demo@typeneo.dev", enabled = true)
            )
        )

        for (ch in "BCJ") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        val bcjCands = engine.state.value.candidates.map { it.text }
        assertEquals("冰激", bcjCands[0])
        assertEquals("B站", bcjCands[1])

        // Tapping mixed candidate at index 1 must commit directly and exit composing (never trigger Rime partial selection)
        val pickMixed = engine.select(1) as? EngineResult.Commit
        assertEquals("B站", pickMixed?.text)
        assertFalse(engine.state.value.isComposing)

        // 3. Pure English via 14-key taps when Rime has no Chinese match ("QUDU" -> "WiFi" at index 0)
        for (ch in "QUDU") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        assertEquals("WiFi", engine.state.value.candidates.firstOrNull()?.text)
        val pickWifi = engine.select(0) as? EngineResult.Commit
        assertEquals("WiFi", pickWifi?.text)
        assertFalse(engine.state.value.isComposing)

        // 4. Exact lowercase swipe fallback ("typeneo" -> "TypeNeo")
        for (ch in "typeneo") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        assertEquals("TypeNeo", engine.state.value.candidates.firstOrNull()?.text)
        engine.clear()

        // 5. Dynamic date command works via both exact swipe ("orq") and 14-key tap ("OEQ")
        for (ch in "OEQ") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        assertTrue(
            "14-key OEQ must surface formatted date command",
            engine.state.value.candidates.any { it.text.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
        )
        engine.clear()

        // 6. Idle `/` commits literal `/` directly without entering snippet mode; `;q` quick symbol still works
        val slashRes = engine.onKey(KeyInput.CharKey('/')) as? EngineResult.Commit
        assertEquals("/", slashRes?.text)
        assertFalse(engine.state.value.isComposing)
        assertEquals(EngineResult.Consumed, engine.onKey(KeyInput.CharKey(';')))
        assertEquals(EngineResult.Consumed, engine.onKey(KeyInput.CharKey('q')))
        assertTrue(engine.state.value.candidates.any { it.text == "：“" })
        engine.clear()
    }

    @Test
    fun emojiCatalog_coversMainstreamSocialEmojis_andPrependsRecentsWithoutDuplicates() {
        assertEquals(6, EmojiCategory.entries.size)
        for (cat in EmojiCategory.entries) {
            assertTrue("Category ${cat.name} must not be empty", EmojiCatalog.emojisFor(cat).isNotEmpty())
        }
        assertTrue("Expected >= 450 unique universal Unicode emojis", EmojiCatalog.totalUniqueCount() >= 450)

        val all = EmojiCategory.entries.flatMap { EmojiCatalog.emojisFor(it) }.toSet()
        for (essential in listOf("😂", "🤣", "😭", "🥹", "🙏", "👍", "❤️", "🔥", "🤡", "🐶", "🍉", "☕")) {
            assertTrue("Essential emoji $essential must be present", essential in all)
        }
        for (entry in all) {
            assertFalse("Platform-specific bracket shortcode must not be present: $entry", entry.startsWith("[") || entry.startsWith("#("))
        }

        val withRecent = EmojiCatalog.emojisFor(
            category = EmojiCategory.RECENT,
            recentEmojis = listOf("🍉", "🤡")
        )
        assertEquals("🍉", withRecent[0])
        assertEquals("🤡", withRecent[1])
        assertEquals("Recents must be deduped", withRecent.size, withRecent.distinct().size)
    }

    @Test
    fun formatSyllableOptionLabel_joinsCombosAndInsertsZeroInitialApostrophe() {
        assertEquals("ni", Flypy14KeyHelper.formatSyllableOptionLabel("ni"))
        assertEquals("nihao", Flypy14KeyHelper.formatSyllableOptionLabel("ni hao"))
        assertEquals("buhui", Flypy14KeyHelper.formatSyllableOptionLabel("bu hui"))
        assertEquals("nihui", Flypy14KeyHelper.formatSyllableOptionLabel("ni hui"))
        assertEquals("xi'an", Flypy14KeyHelper.formatSyllableOptionLabel("xi an"))
        assertEquals("tian'anmen", Flypy14KeyHelper.formatSyllableOptionLabel("tian an men"))
    }

    @Test
    fun matchSyllableCombinations_surfacesMultiSyllableCombosForNihcAndUsesAttestedPairs() {
        val index = Flypy14SlotCharIndex()
        index.loadBaseAttestationFromLines(
            sequenceOf(
                "...",
                "不会\tbu hui\t850000",
                "你好\tni hao\t720000",
                "你会\tni hui\t510000",
                "不好\tbu hao\t480000"
            )
        )
        val attestedPairs = index.topPinyinPairsForSlotPair('B', 'U', 'G', 'C')
        assertEquals(listOf("bu hui", "ni hao", "ni hui", "bu hao"), attestedPairs)

        val options = Flypy14KeyHelper.matchSyllableCombinations(
            tailCode = "BUGC",
            candidateComments = listOf("ni hao", "bu hui", "ni hui"),
            attestedTwoSyllablePairs = attestedPairs,
            preferredSyllable = "ni"
        )
        assertEquals("nihao", Flypy14KeyHelper.formatSyllableOptionLabel(options.first()))
        val combos = options.filter { it.contains(' ') }
        val singles = options.filter { !it.contains(' ') }
        assertTrue("Expected top attested word combos in $combos", combos.map { Flypy14KeyHelper.formatSyllableOptionLabel(it) }.containsAll(listOf("nihao", "buhui", "nihui")))
        assertTrue(singles.containsAll(listOf("ni", "bu", "bi", "nu")))
        assertEquals("ni", singles.first())

        // With real 8105 char weights + base word weights: slot 0 is strictly 1 multi-syllable lead,
        // and the tail interleaves single-char syllables and 2-char word combos by frequency
        // instead of stacking all multi-syllables ahead of single syllables.
        val weighted = Flypy14KeyHelper.matchSyllableCombinations(
            tailCode = "BUGCmA",
            candidateComments = listOf("ni hao ma", "bu hui ma", "ni hao", "bu hui"),
            attestedPairWeights = listOf("bu hui" to 500_926, "ni hao" to 332_885, "ni hui" to 180_000),
            singleSyllableWeights = mapOf("ni" to 5_200_000, "bu" to 2_985_809, "bi" to 450_000, "nu" to 80_000),
            preferredSyllable = "ni"
        )
        assertEquals("ni hao ma", weighted.first())
        val threeSylCount = weighted.count { it.split(' ').size >= 3 }
        assertEquals("At most 1 multi-syllable (3+) combo may appear in top Pinyin bar", 1, threeSylCount)
        assertTrue(
            "Single syllable 'ni' must appear right after lead combo (not pushed behind 5 combos): $weighted",
            weighted.indexOf("ni") in 1..2
        )
        assertTrue(
            "High-freq 2-char word 'bu hui' should interleave ahead of rare single 'nu': $weighted",
            weighted.indexOf("bu hui") in 1 until weighted.indexOf("nu")
        )
    }

    @Test
    fun rimeInputEngine_flypy14MultiSyllableComboLockUnlockAndBackspace() {
        val client = FakeFlypy14RimeClient()
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            externalEnhancedSchemePredicate = { false }
        )

        for (ch in "BUGC") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        val state1 = engine.state.value
        assertTrue("Expected 'ni hao' combo in ${state1.t9Syllables}", "ni hao" in state1.t9Syllables)
        assertTrue("Expected 'bu hui' combo in ${state1.t9Syllables}", "bu hui" in state1.t9Syllables)
        assertTrue("Expected 'ni hui' combo in ${state1.t9Syllables}", "ni hui" in state1.t9Syllables)
        assertTrue("Expected single syllable 'ni' in ${state1.t9Syllables}", "ni" in state1.t9Syllables)

        // One-tap lock of multi-syllable combo "bu hui" -> locks both slots as independent segments
        engine.lockT9Syllable("bu hui")
        val lockedCombo = engine.state.value
        assertEquals("bu'hv", lockedCombo.rawCode)
        assertEquals(listOf("bu", "hui"), lockedCombo.lockedSyllables)
        assertTrue(lockedCombo.t9Syllables.isEmpty())
        assertEquals("不会", lockedCombo.candidates.firstOrNull()?.text)

        // Unlocking index 1 ("hui") unlocks only the 2nd syllable back to "bu'GC"
        engine.unlockFlypy14SyllableAt(1)
        val unlockedSecond = engine.state.value
        assertEquals("bu'GC", unlockedSecond.rawCode)
        assertEquals(listOf("bu"), unlockedSecond.lockedSyllables)
        assertTrue(unlockedSecond.t9Syllables.containsAll(listOf("hao", "hui", "gao", "gui")))

        // Unlocking index 0 restores both ambiguous slots and multi-syllable combos
        engine.unlockFlypy14SyllableAt(0)
        val unlockedAll = engine.state.value
        assertEquals(emptyList<String>(), unlockedAll.lockedSyllables)
        assertTrue("ni hao" in unlockedAll.t9Syllables)
        assertTrue("bu hui" in unlockedAll.t9Syllables)

        // Lock "ni hao" then Backspace unlocks only the trailing locked syllable ("hao")
        engine.lockT9Syllable("ni hao")
        assertEquals("ni'hc", engine.state.value.rawCode)
        engine.onKey(KeyInput.Backspace())
        assertEquals("ni'GC", engine.state.value.rawCode)
        assertEquals(listOf("ni"), engine.state.value.lockedSyllables)
        engine.clear()

        // 3-slot input: locking leading 2-syllable combo keeps the 3rd slot intact
        for (ch in "BUGCmA") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        val state3 = engine.state.value
        assertTrue("Expected 3-syllable combo 'ni hao ma' in ${state3.t9Syllables}", "ni hao ma" in state3.t9Syllables)
        assertTrue("Expected 2-syllable combo 'ni hao' in ${state3.t9Syllables}", "ni hao" in state3.t9Syllables)
        engine.lockT9Syllable("ni hao")
        val lockedLeadingTwo = engine.state.value
        assertEquals("ni'hc'mA", lockedLeadingTwo.rawCode)
        assertEquals(listOf("ni", "hao"), lockedLeadingTwo.lockedSyllables)
    }
}
