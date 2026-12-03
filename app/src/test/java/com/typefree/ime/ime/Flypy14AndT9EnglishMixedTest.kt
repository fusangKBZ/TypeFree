package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.CompactEnglishLexicon
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.Flypy14MixedInputMatcher
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.engine.T9MixedInputMatcher
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class Flypy14AndT9EnglishMixedTest {

    private class FakeT9RimeClient(
        private val fixtures: Map<String, Pair<String, List<RimeCandidate>>>
    ) : RimeSessionClient {
        override var activeSchemaId: String = "t9"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 18000

        private val buffer = StringBuilder()
        private var partialPrefix: String = ""
        val selectedRimeIndices = mutableListOf<Int>()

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
            if (partialPrefix.isNotEmpty() && raw == "64426") {
                return RimeContextSnapshot(
                    preedit = "${partialPrefix}426",
                    rawInput = raw,
                    candidates = listOf(RimeCandidate("好", "hao"), RimeCandidate("号", "hao"))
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
            selectedRimeIndices.add(index)
            val raw = buffer.toString()
            if (raw == "64426" && index == 1) {
                partialPrefix = "你"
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
            val raw = buffer.toString()
            val first = getContext(pageSize).candidates.firstOrNull()?.text ?: raw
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

    private fun resolveRimeAssetDir(): File {
        return listOf(
            File("app/src/main/assets/rime"),
            File("src/main/assets/rime")
        ).first { it.isDirectory }
    }

    private fun loadRealEnglishLexicon(): List<CompactEnglishLexicon.EnglishWordEntry> {
        val dir = resolveRimeAssetDir()
        val enFile = File(dir, CompactEnglishLexicon.EN_DICT_RELATIVE_PATH)
        val extFile = File(dir, CompactEnglishLexicon.EN_EXT_DICT_RELATIVE_PATH)
        assertTrue("en.dict.yaml must exist", enFile.isFile)
        assertTrue("en_ext.dict.yaml must exist", extFile.isFile)
        return FileInputStream(enFile).use { enIn ->
            FileInputStream(extFile).use { extIn ->
                CompactEnglishLexicon.loadFromStreams(enStream = enIn, enExtStream = extIn)
            }
        }
    }

    @Test
    fun realAssets_compactEnglishLexiconLoadsOver20kWords_andRanksEverydayWordsFirst() {
        val entries = loadRealEnglishLexicon()
        assertTrue("Expected > 20,000 English entries, got ${entries.size}", entries.size > 20_000)

        val byCode = entries.associateBy { it.lowerCode }
        assertTrue("good must be present", byCode.containsKey("good"))
        assertTrue("meeting must be present", byCode.containsKey("meeting"))
        assertTrue("project must be present", byCode.containsKey("project"))
        assertTrue("schedule must be present", byCode.containsKey("schedule"))
        assertTrue("hello must be present", byCode.containsKey("hello"))
        // Common words must outrank rare dictionary words
        assertTrue(
            "good weight (${byCode["good"]!!.weight}) must beat abalone (${byCode["abalone"]!!.weight})",
            byCode["good"]!!.weight > byCode["abalone"]!!.weight
        )
    }

    @Test
    fun flypy14Matcher_withFull25kEnglishLexicon_matchesEverydayEnglishAndPrefixCompletions() {
        val dir = resolveRimeAssetDir()
        val sharedEnglish = loadRealEnglishLexicon()
        val matcher = Flypy14MixedInputMatcher()
        FileInputStream(File(dir, Flypy14MixedInputMatcher.CN_EN_FLYPY_RELATIVE_PATH)).use { cnEn ->
            matcher.loadFromStreams(cnEnStream = cnEn, englishEntries = sharedEnglish)
        }
        assertTrue("14-key matcher should index > 20,000 entries", matcher.entryCount > 20_000)

        // Everyday words not in the old ~180 built-in list now work seamlessly via ambiguous 14-key taps
        val everydayWords = listOf(
            "meeting",
            "project",
            "schedule",
            "version",
            "message",
            "morning",
            "music",
            "video",
            "photo",
            "phone",
            "money",
            "order",
            "price",
            "problem",
            "system",
            "weekend",
            "keyboard",
            "download",
            "password"
        )
        for (word in everydayWords) {
            val sig = Flypy14MixedInputMatcher.toFlypy14Signature(word)
            val hits = matcher.match(sig, hasRimeChineseCandidates = false, maxResults = 6).map { it.text.lowercase() }
            assertTrue("14-key sig '$sig' should match '$word', got $hits", word in hits)
        }

        // Prefix completion via 14-way compact Trie (e.g. `mEET` -> `meeting`, `OEOJ` -> `project`)
        val meetSig = Flypy14MixedInputMatcher.toFlypy14Signature("meet")
        val meetHits = matcher.match(meetSig, hasRimeChineseCandidates = false, maxResults = 6).map { it.text.lowercase() }
        assertTrue("14-key prefix '$meetSig' should suggest 'meeting', got $meetHits", "meeting" in meetHits)

        val projSig = Flypy14MixedInputMatcher.toFlypy14Signature("proj")
        val projHits = matcher.match(projSig, hasRimeChineseCandidates = false, maxResults = 6).map { it.text.lowercase() }
        assertTrue("14-key prefix '$projSig' should suggest 'project', got $projHits", "project" in projHits)

        // 2-key noise guard when Chinese candidates exist: low-frequency 2-letter words must NOT spam
        val twoKeyHits = matcher.match("AD", hasRimeChineseCandidates = true, maxResults = 6).map { it.text }
        assertFalse("2-key noisy words like 'as'/'af' must not spam when Chinese exists: $twoKeyHits", "af" in twoKeyHits)

        // Session boost lifts selected word among same-signature collisions (`need` & `beef` -> `BEED`);
        // incognito mode must not mutate boosts.
        val beedSig = Flypy14MixedInputMatcher.toFlypy14Signature("need")
        assertEquals(beedSig, Flypy14MixedInputMatcher.toFlypy14Signature("beef"))
        matcher.recordWordSelected("beef", isIncognito = true)
        val beforeBoost = matcher.match(beedSig, hasRimeChineseCandidates = false, maxResults = 6).map { it.text }
        assertEquals("need", beforeBoost.first())
        assertTrue("beef should be in BEED candidates: $beforeBoost", "beef" in beforeBoost)
        matcher.recordWordSelected("beef", isIncognito = false)
        val afterBoost = matcher.match(beedSig, hasRimeChineseCandidates = false, maxResults = 6).map { it.text }
        assertEquals("beef", afterBoost.first())
    }

    @Test
    fun t9Matcher_withFull25kEnglishLexicon_matchesCommonEnglishMixedWordsAndPrefixCompletions() {
        val dir = resolveRimeAssetDir()
        val sharedEnglish = loadRealEnglishLexicon()
        val matcher = T9MixedInputMatcher()
        FileInputStream(File(dir, T9MixedInputMatcher.CN_EN_RELATIVE_PATH)).use { cnEn ->
            matcher.loadFromStreams(cnEnStream = cnEn, englishEntries = sharedEnglish)
        }
        assertTrue("T9 matcher should index > 20,000 entries", matcher.entryCount > 20_000)

        // High-frequency T9 English collisions rank common words first
        val hits4663 = matcher.match("4663", hasRimeChineseCandidates = true, maxResults = 6).map { it.text }
        assertTrue("4663 should surface 'good' and 'home' in top 3, got $hits4663", "good" in hits4663.take(3) && "home" in hits4663.take(3))

        val hits2665 = matcher.match("2665", hasRimeChineseCandidates = true, maxResults = 6).map { it.text }
        assertTrue("2665 should surface 'book' or 'cool' in top 3, got $hits2665", "book" in hits2665.take(3) || "cool" in hits2665.take(3))

        // Everyday words & curated brand/tech terms via T9 digits
        val expectedByWord = listOf(
            "hello" to "hello",
            "meeting" to "meeting",
            "project" to "project",
            "schedule" to "schedule",
            "version" to "version",
            "message" to "message",
            "morning" to "morning",
            "music" to "music",
            "video" to "video",
            "python" to "Python",
            "github" to "GitHub",
            "iphone" to "iPhone",
            "wifi" to "WiFi",
            "app" to "App",
            "ok" to "OK"
        )
        for ((code, expected) in expectedByWord) {
            val digits = T9MixedInputMatcher.toT9Signature(code)
            val hits = matcher.match(digits, hasRimeChineseCandidates = false, maxResults = 6).map { it.text }
            assertTrue("T9 digits '$digits' ($code) should include '$expected', got $hits", expected in hits)
        }

        // CN-EN mixed phrases from cn_en.txt / built-ins (e.g. `8726` -> `U盘`, `29426` -> `B站`)
        assertTrue("8726 should include U盘", "U盘" in matcher.match("8726", hasRimeChineseCandidates = true).map { it.text })
        assertTrue("29426 should include B站", "B站" in matcher.match("29426", hasRimeChineseCandidates = true).map { it.text })

        // Prefix completion for 4+ digits (`6338` -> `meeting`, `7765` -> `project`)
        val prefix6338 = matcher.match("6338", hasRimeChineseCandidates = false, maxResults = 6).map { it.text.lowercase() }
        assertTrue("6338 prefix should include 'meeting', got $prefix6338", "meeting" in prefix6338)

        val prefix7765 = matcher.match("7765", hasRimeChineseCandidates = false, maxResults = 6).map { it.text.lowercase() }
        assertTrue("7765 prefix should include 'project', got $prefix7765", "project" in prefix7765)
    }

    @Test
    fun rimeInputEngine_t9Mode_integratesEnglishCandidatesWithoutBreakingChineseSelection() {
        val fakeRime = FakeT9RimeClient(
            fixtures = mapOf(
                // 4663 has both Chinese ("gong"/"hong") and English ("good"/"home")
                "4663" to ("4663" to listOf(
                    RimeCandidate("工作", "gong zuo"),
                    RimeCandidate("红的", "hong de")
                )),
                // 64426 supports partial segment selection ("你" + remaining "426")
                "64426" to ("64426" to listOf(
                    RimeCandidate("你好", "ni hao"),
                    RimeCandidate("你", "ni")
                ))
                // 43556 ("hello") intentionally absent from Rime fixtures -> no Chinese candidates
            )
        )
        val t9Matcher = T9MixedInputMatcher().apply {
            loadFromStreams(englishEntries = loadRealEnglishLexicon())
        }
        val engine = RimeInputEngine(
            rimeBridge = fakeRime,
            initialScheme = InputScheme.RIME_T9_PINYIN,
            t9MixedMatcher = t9Matcher
        )

        // 1. Non-pinyin T9 digits ("43556" = hello): English candidate surfaces at slot 0; Space & flush commit "hello"
        for (d in "43556") {
            engine.onKey(KeyInput.CharKey(d))
        }
        assertEquals("hello", engine.state.value.candidates.firstOrNull()?.text)
        val spaceCommit = engine.onKey(KeyInput.Space)
        assertEquals(EngineResult.Commit("hello", remainComposing = false), spaceCommit)

        // Also verify flush() commits "hello" (not raw "43556") when user hits punctuation/Enter
        for (d in "43556") {
            engine.onKey(KeyInput.CharKey(d))
        }
        assertEquals("hello", engine.flush())

        // 2. Ambiguous T9 digits with Chinese ("4663"): Rime #0 Chinese stays anchored at slot 0, English right after
        for (d in "4663") {
            engine.onKey(KeyInput.CharKey(d))
        }
        val cands4663 = engine.state.value.candidates.map { it.text }
        assertEquals("工作", cands4663[0])
        val goodIdx = cands4663.indexOf("good")
        assertTrue("Expected 'good' in top slots after Chinese #0, got $cands4663", goodIdx in 1..4)
        val pickedGood = engine.select(goodIdx)
        assertEquals(EngineResult.Commit("good", remainComposing = false), pickedGood)

        // 3. Selecting a native Rime candidate after inserted English candidates still maps to exact Rime index (1)
        for (d in "4663") {
            engine.onKey(KeyInput.CharKey(d))
        }
        val candsAfter = engine.state.value.candidates.map { it.text }
        val hongDeIdx = candsAfter.indexOf("红的")
        assertTrue("Expected '红的' in combined list, got $candsAfter", hongDeIdx > 1)
        fakeRime.selectedRimeIndices.clear()
        val pickedChinese = engine.select(hongDeIdx)
        assertEquals(EngineResult.Commit("红的", remainComposing = false), pickedChinese)
        assertEquals(listOf(1), fakeRime.selectedRimeIndices)

        // 4. Native T9 multi-syllable partial selection ("64426" -> select "你" -> finish "好") remains intact
        for (d in "64426") {
            engine.onKey(KeyInput.CharKey(d))
        }
        val niIdx = engine.state.value.candidates.indexOfFirst { it.text == "你" }
        assertTrue("Expected '你' candidate in 64426", niIdx >= 1)
        assertEquals(EngineResult.Consumed, engine.select(niIdx))
        assertTrue(engine.isComposing)
        assertEquals("好", engine.state.value.candidates.firstOrNull()?.text)
        assertEquals(EngineResult.Commit("好", remainComposing = false), engine.select(0))
    }
}
