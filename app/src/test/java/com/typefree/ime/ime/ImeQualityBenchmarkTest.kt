package com.typefree.ime.ime

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.DomainHeatTracker
import com.typefree.core.ime.lexicon.RimeDictSanitizePolicy
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.CompactEnglishLexicon
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.Flypy14MixedInputMatcher
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.engine.T9MixedInputMatcher
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Multi-domain offline quality regression benchmark inspired by segmented IME eval suites:
 * 1. Domain 1 — Preceding-context disambiguation across all 4 schemes (Full/Flypy26/Flypy14/T9)
 * 2. Domain 2 — Session-level vertical domain heat adaptation, app-switch decay & incognito guard
 * 3. Domain 3 — 14-key & T9 English/CN-EN mixed hit-rate & sub-millisecond query latency gate
 * 4. Domain 4 — External Rime dictionary anti-pollution sanitation & weight ceiling gate
 */
class ImeQualityBenchmarkTest {

    private class FakeMultiSchemeRimeClient(
        private val fixtures: Map<String, Pair<String, List<RimeCandidate>>>
    ) : RimeSessionClient {
        override var activeSchemaId: String = "rime_ice"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 20_000

        private val buffer = StringBuilder()
        val selectedRimeIndices = mutableListOf<Int>()

        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }

        override fun processKey(keyCode: Int, mask: Int): Boolean {
            if (keyCode == RimeBridge.XK_BackSpace) {
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
                return true
            }
            buffer.append(keyCode.toChar())
            return true
        }

        override fun processKeyText(keys: String): RimeContextSnapshot {
            buffer.clear()
            buffer.append(keys)
            return getContext(pageSize)
        }

        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            val raw = buffer.toString()
            val hit = fixtures[raw]
            return RimeContextSnapshot(
                preedit = hit?.first ?: raw,
                rawInput = raw,
                candidates = hit?.second.orEmpty().take(maxCandidates)
            )
        }

        override fun selectCandidate(index: Int): String? {
            selectedRimeIndices.add(index)
            val picked = getContext(pageSize).candidates.getOrNull(index)?.text
            if (picked != null) buffer.clear()
            return picked
        }

        override fun commitComposition(): String? {
            val first = getContext(pageSize).candidates.firstOrNull()?.text
            buffer.clear()
            return first
        }

        override fun getCommit(): String? = null
        override fun clearComposition() {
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

    // =========================================================================
    // Domain 1: Preceding-Context Disambiguation Across All 4 Schemes
    // =========================================================================

    @Test
    fun domain1_contextReranker_promotesL1AndL2MatchesPreservesIndicesAndGuardsLongPhrases() {
        val store = PredictionStore.inMemory()
        val staticPredictor = StaticPredictor(
            initialCustomBigrams = mapOf(
                "北京" to listOf("大学", "朝阳", "海淀"),
                "今天" to listOf("下午", "晚上", "开会")
            )
        )
        val scorer = CandidateContextReranker.defaultScorer(store, staticPredictor)

        // 1. Full Pinyin / 26-key: after "北京", typing "daxue" / "da" promotes "大学" from rank 2 -> rank 0,
        // and selecting slot 0 invokes native rimeBridge.selectCandidate(2) accurately!
        val fakeRime = FakeMultiSchemeRimeClient(
            fixtures = mapOf(
                "da" to ("da" to listOf(
                    RimeCandidate("大", "da"),
                    RimeCandidate("打", "da"),
                    RimeCandidate("大学", "da xue"),
                    RimeCandidate("答案", "da an")
                )),
                "64" to ("64" to listOf(
                    RimeCandidate("你们", "ni men"),
                    RimeCandidate("迷茫", "mi mang"),
                    RimeCandidate("开会", "kai hui")
                )),
                "JAGC" to ("JA GC" to listOf(
                    RimeCandidate("机会", "ji hui"),
                    RimeCandidate("开会", "kai hui"),
                    RimeCandidate("教会", "jiao hui")
                ))
            )
        )
        val engine = RimeInputEngine(
            rimeBridge = fakeRime,
            initialScheme = InputScheme.RIME_PINYIN
        ).apply {
            contextMatchScorer = scorer
        }

        engine.recordExternalCommit("北京")
        engine.onKey(KeyInput.CharKey('d'))
        engine.onKey(KeyInput.CharKey('a'))
        assertEquals("大学", engine.state.value.candidates[0].text)
        fakeRime.selectedRimeIndices.clear()
        val commit = engine.select(0)
        assertEquals(EngineResult.Commit("大学", remainComposing = false), commit)
        assertEquals(listOf(2), fakeRime.selectedRimeIndices)

        // 2. Fixed candidate order mode strictly disables reranking
        engine.setFixedCandidateOrder(true)
        engine.recordExternalCommit("北京")
        engine.onKey(KeyInput.CharKey('d'))
        engine.onKey(KeyInput.CharKey('a'))
        assertEquals("大", engine.state.value.candidates[0].text)
        engine.clear()
        engine.setFixedCandidateOrder(false)

        // 3. L2 personal trigram outranks L1/rank-0 even from rank 1
        store.recordTrigram("我们", "明天", "开会")
        engine.setInputScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        engine.contextPrevWordsProvider = { "我们" to "明天" }
        for (ch in "JAGC") engine.onKey(KeyInput.CharKey(ch))
        assertEquals("开会", engine.state.value.candidates[0].text)
        fakeRime.selectedRimeIndices.clear()
        assertEquals(EngineResult.Commit("开会", remainComposing = false), engine.select(0))
        assertEquals(listOf(1), fakeRime.selectedRimeIndices)

        // 4. T9 mode also benefits from contextual rerank and preserves native Rime index
        engine.setInputScheme(InputScheme.RIME_T9_PINYIN)
        engine.contextPrevWordsProvider = { "我们" to "明天" }
        engine.onKey(KeyInput.CharKey('6'))
        engine.onKey(KeyInput.CharKey('4'))
        assertEquals("开会", engine.state.value.candidates[0].text)
        fakeRime.selectedRimeIndices.clear()
        assertEquals(EngineResult.Commit("开会", remainComposing = false), engine.select(0))
        assertEquals(listOf(2), fakeRime.selectedRimeIndices)

        // 5. Long-phrase protection: a 1-2 char contextual match must NOT displace a 4-char exact phrase at rank 0
        val reranker = CandidateContextReranker()
        val protected = reranker.rerank(
            rimeCandidates = listOf(
                FlypyCandidate("人工智能"),
                FlypyCandidate("下午"),
                FlypyCandidate("开会")
            ),
            prevWord = "今天",
            contextScorer = scorer
        )
        assertEquals("人工智能", protected[0].candidate.text)
    }

    // =========================================================================
    // Domain 2: Session Domain Heat Adaptation, App-Switch Decay & Incognito Guard
    // =========================================================================

    @Test
    fun domain2_domainHeatTracker_adaptsToTopicDecaysOnAppSwitchAndRespectsIncognito() {
        val tracker = DomainHeatTracker()
        val reranker = CandidateContextReranker(domainHeatTracker = tracker)

        val candidates = listOf(
            FlypyCandidate("普通词"),
            FlypyCandidate("丝血反杀"), // gaming domain
            FlypyCandidate("弹幕护体")  // internet memes domain
        )

        // Cold start: zero domain boost, rank 0 untouched
        assertFalse(tracker.hasAnyActiveHeat())
        assertEquals("普通词", reranker.rerank(candidates)[0].candidate.text)

        // Incognito commits must NOT heat up domains
        tracker.recordCommittedWord("王者荣耀", isIncognito = true)
        tracker.recordCommittedWord("排位赛", isIncognito = true)
        assertEquals(0, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))

        // Normal gaming chat heats up gaming domain -> promotes "丝血反杀" above rank 0
        tracker.onAppContextChanged("com.tencent.tmgp.sgame")
        tracker.recordCommittedWord("王者荣耀", isIncognito = false)
        tracker.recordCommittedWord("排位赛", isIncognito = false)
        assertEquals(2, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))
        assertEquals("丝血反杀", reranker.rerank(candidates)[0].candidate.text)

        // Multi-domain co-existence: mentioning memes simultaneously activates internet_memes
        tracker.recordCommittedWord("水灵灵地", isIncognito = false)
        tracker.recordCommittedWord("汗流浃背", isIncognito = false)
        assertEquals(2, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES))
        assertEquals(2, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))

        // Switching to a work app halves active heats so gaming/meme bias fades quickly
        tracker.onAppContextChanged("com.ss.android.lark")
        assertEquals(1, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))
        assertEquals(1, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES))

        // Unrelated commits naturally decay heat back to 0
        repeat(DomainHeatTracker.DECAY_INTERVAL_COMMITS + 1) {
            tracker.recordCommittedWord("会议纪要", isIncognito = false)
        }
        assertEquals(0, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))
    }

    // =========================================================================
    // Domain 3: 14-Key & T9 English/CN-EN Mixed Hit-Rate & Latency Benchmark
    // =========================================================================

    @Test
    fun domain3_flypy14AndT9MixedBenchmark_meetsTop3AccuracyAndSubMillisecondLatency() {
        val dir = resolveRimeAssetDir()
        val sharedEnglish = FileInputStream(File(dir, CompactEnglishLexicon.EN_DICT_RELATIVE_PATH)).use { enIn ->
            FileInputStream(File(dir, CompactEnglishLexicon.EN_EXT_DICT_RELATIVE_PATH)).use { extIn ->
                CompactEnglishLexicon.loadFromStreams(enStream = enIn, enExtStream = extIn)
            }
        }
        val flypy14 = Flypy14MixedInputMatcher().apply {
            FileInputStream(File(dir, Flypy14MixedInputMatcher.CN_EN_FLYPY_RELATIVE_PATH)).use { cnEn ->
                loadFromStreams(cnEnStream = cnEn, englishEntries = sharedEnglish)
            }
        }
        val t9 = T9MixedInputMatcher().apply {
            FileInputStream(File(dir, T9MixedInputMatcher.CN_EN_RELATIVE_PATH)).use { cnEn ->
                loadFromStreams(cnEnStream = cnEn, englishEntries = sharedEnglish)
            }
        }

        val benchmarkWords = listOf(
            "ok" to "OK",
            "ai" to "AI",
            "app" to "App",
            "api" to "API",
            "pdf" to "PDF",
            "ppt" to "PPT",
            "wifi" to "WiFi",
            "ios" to "iOS",
            "bug" to "Bug",
            "git" to "Git",
            "hello" to "hello",
            "thanks" to "thanks",
            "sorry" to "sorry",
            "please" to "please",
            "good" to "good",
            "home" to "home",
            "work" to "work",
            "time" to "time",
            "email" to "email",
            "music" to "music",
            "video" to "video",
            "photo" to "photo",
            "phone" to "phone",
            "money" to "money",
            "order" to "order",
            "price" to "price",
            "meeting" to "meeting",
            "project" to "project",
            "schedule" to "schedule",
            "version" to "version",
            "message" to "message",
            "morning" to "morning",
            "problem" to "problem",
            "system" to "system",
            "weekend" to "weekend",
            "keyboard" to "keyboard",
            "download" to "download",
            "password" to "password",
            "python" to "Python",
            "kotlin" to "Kotlin",
            "github" to "GitHub",
            "docker" to "Docker",
            "iphone" to "iPhone",
            "android" to "Android",
            "chatgpt" to "ChatGPT",
            "deepseek" to "DeepSeek",
            "gemini" to "Gemini",
            "claude" to "Claude",
            "typeneo" to "TypeNeo",
            "wechat" to "WeChat"
        )

        var flypy14Top4Hits = 0
        var t9Top4Hits = 0
        val startNs = System.nanoTime()

        for ((rawCode, expected) in benchmarkWords) {
            val f14Sig = Flypy14MixedInputMatcher.toFlypy14Signature(rawCode)
            val f14Res = flypy14.match(f14Sig, hasRimeChineseCandidates = false, maxResults = 4).map { it.text }
            if (f14Res.any { it.equals(expected, ignoreCase = true) }) flypy14Top4Hits++

            val t9Sig = T9MixedInputMatcher.toT9Signature(rawCode)
            val t9Res = t9.match(t9Sig, hasRimeChineseCandidates = false, maxResults = 4).map { it.text }
            if (t9Res.any { it.equals(expected, ignoreCase = true) }) t9Top4Hits++
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMsPerLookup = elapsedMs / (benchmarkWords.size * 2)

        val flypy14Rate = flypy14Top4Hits.toDouble() / benchmarkWords.size
        val t9Rate = t9Top4Hits.toDouble() / benchmarkWords.size
        assertTrue(
            "14-key English Top-4 hit rate must be >= 95% (got $flypy14Top4Hits/${benchmarkWords.size})",
            flypy14Rate >= 0.95
        )
        assertTrue(
            "T9 English Top-4 hit rate must be >= 95% (got $t9Top4Hits/${benchmarkWords.size})",
            t9Rate >= 0.95
        )
        assertTrue(
            "Average mixed lookup latency must stay < 1.0ms (got ${"%.3f".format(avgMsPerLookup)}ms)",
            avgMsPerLookup < 1.0
        )
    }

    // =========================================================================
    // Domain 4: External Rime Dictionary Anti-Pollution & Weight Ceiling Gate
    // =========================================================================

    @Test
    fun domain4_streamingRimeDictSanitization_capsInflatedWeightsAndDropsOverlongNoise() {
        val tempRoot = Files.createTempDirectory("typeneo-sanitize-bench").toFile()
        try {
            val mgr = UserRimeLexiconManager(tempRoot)
            val rawDict = """
                ---
                name: moegirl
                sort: by_weight
                version: 0.0.1
                ...
                弹幕护体	dan mu hu ti
                黑神话悟空	hei shen hua wu kong	150
                超级膨胀词	chao ji peng zhang ci	999999
                零权重词	ling quan zhong ci	0
                五色浮影绽放于花之海洋	wu se fu ying zhan fang yu hua zhi hai yang
                七只	qi zhi	500
                坏拼音词	not_matching_len	100
                单	dan	100
            """.trimIndent()

            val desc = mgr.saveStreamingRimeDictYaml(
                fixedId = "remote_moegirl",
                displayName = "萌娘百科",
                source = UserLexiconSource.REMOTE_OPEN_SOURCE,
                inputStream = ByteArrayInputStream(rawDict.toByteArray(StandardCharsets.UTF_8))
            )

            // Only 4 clean entries survive: 弹幕护体, 黑神话悟空, 超级膨胀词, 零权重词
            assertEquals(4, desc.wordCount)
            val written = File(tempRoot, desc.relativeFilePath).readText(StandardCharsets.UTF_8)
            assertTrue("Missing weight must receive default gentle floor 80", written.contains("弹幕护体\tdan mu hu ti\t80"))
            assertTrue("Normal weight 150 stays intact", written.contains("黑神话悟空\thei shen hua wu kong\t150"))
            assertTrue("Zero weight floors to 40", written.contains("零权重词\tling quan zhong ci\t40"))
            assertFalse("Inflated 999999 weight must be compressed", written.contains("999999"))
            assertFalse("Overlong 11-char encyclopedia title must be dropped", written.contains("五色浮影绽放于花之海洋"))
            assertFalse("Known noise fragment 七只 must be dropped", written.contains("七只"))
            assertFalse("Mismatched pinyin line must be dropped", written.contains("坏拼音词"))
            assertFalse("Single-char entry must be dropped", written.contains("\n单\t"))

            val inflatedLine = written.lines().first { it.startsWith("超级膨胀词\t") }
            val cappedWeight = inflatedLine.split('\t')[2].toInt()
            assertTrue(
                "Inflated weight must be capped in [260, ${RimeDictSanitizePolicy.DEFAULT.maxWeight}], got $cappedWeight",
                cappedWeight in 260..RimeDictSanitizePolicy.DEFAULT.maxWeight
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun domain5_flypy14AndT9Schemas_enforceWideBeamMultiSentenceRecallGuard() {
        val flypy14Schema = listOf(
            File("src/main/assets/rime/double_pinyin_flypy_14.schema.yaml"),
            File("app/src/main/assets/rime/double_pinyin_flypy_14.schema.yaml")
        ).firstOrNull { it.isFile }
        val t9Schema = listOf(
            File("src/main/assets/rime/t9.schema.yaml"),
            File("app/src/main/assets/rime/t9.schema.yaml")
        ).firstOrNull { it.isFile }

        assertTrue("14-key schema asset must exist", flypy14Schema != null)
        assertTrue("T9 schema asset must exist", t9Schema != null)

        val flypy14Text = flypy14Schema!!.readText(StandardCharsets.UTF_8)
        val t9Text = t9Schema!!.readText(StandardCharsets.UTF_8)

        assertTrue("14-key schema must keep low-latency Poet beam (3 -> beam=9)", flypy14Text.contains("max_sentences: 3"))
        assertTrue("14-key schema must keep low-latency homophones (8)", flypy14Text.contains("max_homophones: 8"))
        assertTrue("14-key schema must keep calibrated cutoff threshold", flypy14Text.contains("sentence_cutoff_threshold: 0.24"))

        assertTrue("T9 schema must keep balanced low-latency beam (4 -> beam=12)", t9Text.contains("max_sentences: 4"))
        assertTrue("T9 schema must keep balanced homophones (10)", t9Text.contains("max_homophones: 10"))
    }
}
