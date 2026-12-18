package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.candidates.CandidateFilter
import com.typefree.ime.ime.candidates.CandidatePanelPolicy
import com.typefree.ime.ime.candidates.StrokeIndex
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CandidateRetrievalTest {
    private class FakeClient : RimeSessionClient {
        override var activeSchemaId: String = "rime_ice"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 10_000
        private val buf = StringBuilder()

        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean {
            if (keyCode.toChar().isLetterOrDigit()) {
                buf.append(keyCode.toChar())
                return true
            }
            return false
        }
        override fun processKeyText(keys: String): RimeContextSnapshot = getContext(pageSize)
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            val code = buf.toString()
            if (code.isEmpty()) return RimeContextSnapshot()
            return RimeContextSnapshot(code, code, items.take(maxCandidates),
                hasMore = items.size > maxCandidates)
        }
        var items = List(157) { RimeCandidate((0x4e00 + it).toChar().toString(), "shi", false, true) }
        var chosen = -1
        override fun selectCandidate(index: Int): String {
            chosen = index
            return items[index].text
        }
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() { buf.clear() }
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "stub"
    }


    private fun RimeInputEngine.type(code: String) {
        code.forEach { onKey(KeyInput.CharKey(it)) }
    }

    @Test fun readingSwipeRejectsDiagonalShortAndOutOfBoundsMotion() {
        val options = listOf("shi", "chu", "chi", "shu")
        fun target(active: String, dx: Float, dy: Float = 0f) =
            CandidatePanelPolicy.adjacent(options, active, dx, dy, 36f)
        assertEquals("shi", target("", -90f))
        assertEquals("chu", target("shi", -200f))
        assertEquals("shi", target("chu", 100f, -20f))
        assertEquals("", target("shi", 40f))
        assertNull(target("", 150f))
        assertNull(target("shu", -150f))
        assertNull(target("shi", -20f))
        assertNull(target("shi", -60f, 60f))
        assertNull(target("shi", 40f, -200f))
    }

    @Test fun equalHeightPanelFitsNineColumnsAndFiveRowsAtDefaultSize() {
        val units = CandidatePanelPolicy.columns(395f, 1f) * 2
        assertEquals(18, units)
        assertEquals(5, CandidatePanelPolicy.rows(210f, 1f))
        assertEquals(4, CandidatePanelPolicy.rows(168f, 1f))
        assertEquals(3, CandidatePanelPolicy.span("时间", 395f / units, 1f, units))
        assertEquals(2, CandidatePanelPolicy.span("𫚪", 395f / units, 1f, units))
        assertTrue(CandidatePanelPolicy.columns(395f, 2f) < 9)
    }

    @Test fun everyPageAppendsAndKeepsNativeIndices() {
        for ((scheme, code) in listOf(InputScheme.RIME_PINYIN to "shi",
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 to "UU", InputScheme.RIME_T9_PINYIN to "744",
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY to "ui")) {
            val client = FakeClient()
            val engine = RimeInputEngine(client, scheme)
            engine.type(code)
            var last = engine.state.value.candidates
            for (size in listOf(60, 120, 157)) {
                engine.requestMoreCandidates()
                val state = engine.state.value
                assertEquals(last, state.candidates.take(last.size))
                assertEquals(size, state.candidates.count { it.text.first().code >= 0x4e00 })
                assertEquals(size < 157, state.hasMore)
                last = state.candidates
            }
            engine.select(last.indexOfFirst { it.text == client.items[139].text })
            assertEquals(139, client.chosen)
            engine.type(code)
            assertTrue(engine.state.value.candidates.size < 30)
        }
    }

    @Test fun deepChoiceRecalledUnderSameCodeOnlyAndUndoRestoresPreviousOrder() {
        val client = FakeClient()
        val engine = RimeInputEngine(client)
        val history = SelectionHistory()
        engine.selectionHistory = history
        val target = client.items[90].text
        engine.type("shi")
        engine.requestMoreCandidates(120)
        engine.select(engine.state.value.candidates.indexOfFirst { it.text == target })
        engine.type("shi")
        assertEquals(target, engine.state.value.candidates[2].text)
        engine.select(2)
        assertEquals(90, client.chosen)
        history.deleted(target)
        engine.type("shi")
        assertEquals(target, engine.state.value.candidates[2].text)
        engine.clear()
        engine.type("si")
        assertFalse(engine.state.value.candidates.any { it.text == target })
        engine.clear()
        engine.type("shi")
        engine.select(2)
        engine.type("shi")
        assertEquals(target, engine.state.value.candidates.first().text)
    }

    @Test fun fixedPrivateAndSensitiveInputsSkipLearningAndRecall() {
        val client = FakeClient()
        val engine = RimeInputEngine(client)
        val history = SelectionHistory()
        engine.selectionHistory = history
        for (mode in 1..3) {
            engine.setFixedCandidateOrder(mode == 1)
            engine.setIncognitoMode(mode == 2)
            engine.allowPersonalization = { mode != 3 }
            engine.type("shi")
            engine.select(14)
            assertTrue(history.snapshot().isEmpty())
        }
    }

    @Test fun memoryRestoresDecaysAndOnlyRollsBackWholeWords() {
        var now = 1000L
        val history = SelectionHistory(clock = { now })
        history.record("k", "接口", 70)
        history.deleted("口")
        assertNotNull(history.best("k"))
        history.deleted("接")
        assertNull(history.best("k"))
        history.restore(sequenceOf("k\t接口\t1.45\t70\t1000"))
        now += 6000
        history.deleted("接口")
        assertNotNull(history.best("k"))
        now += 90L * 86400000
        assertNull(history.best("k"))
    }

    @Test fun strokePrefixAndTypePreserveOriginalIndices() {
        val asset = listOf("src/main/assets", "app/src/main/assets").map { File(it, "predict/strokes.tsv") }.first { it.exists() }
        asset.useLines { StrokeIndex.load(it) }
        val map = StrokeIndex.entries.value
        assertTrue(map.size >= 8105)
        val items = listOf("是", "UI", "时间", "诗", "世").map { FlypyCandidate(it) }
        assertEquals(listOf(0, 3, 4), CandidateFilter.CHAR.indices(items, "", map))
        assertEquals(listOf(2), CandidateFilter.WORD.indices(items, "", map))
        assertEquals(listOf(3), CandidateFilter.STROKE.indices(items, "45", map))
        assertEquals(listOf(4), CandidateFilter.STROKE.indices(items, "12", map))
    }

    @Test fun contextualSingleCharOutsideInitialPageCanWinAndKeepNativeIndex() {
        val client = FakeClient()
        val target = client.items[34].text
        val engine = RimeInputEngine(client)
        engine.contextPrevWordsProvider = { null to "合" }
        engine.contextMatchScorer = ContextMatchScorer { _, _, _ -> mapOf(target to 42) }
        engine.type("shi")
        assertEquals(target, engine.state.value.candidates.first().text)
        engine.select(0)
        assertEquals(34, client.chosen)
    }

    @Test fun contextCanRecoverSingleCharBeyondOldWindow() {
        val items = FakeClient().items.take(24).map { FlypyCandidate(it.text) }
        val ranked = CandidateContextReranker().rerank(items, prevWord = "合",
            contextScorer = ContextMatchScorer { _, _, _ -> mapOf(items[18].text to 42) })
        assertEquals(18, ranked.first().originalRimeIndex)
    }

    @Test fun bundledContextResolvesHomophonesBeforeModelRuns() {
        val asset = listOf("src/main/assets", "app/src/main/assets")
            .map { File(it, StaticPredictor.BUNDLED_BIGRAMS_ASSET_PATH) }.first { it.isFile }
        val predictor = StaticPredictor()
        asset.inputStream().use { predictor.loadBundledFromTsvStream(it) }
        val scorer = CandidateContextReranker.defaultScorer(PredictionStore.inMemory(), predictor)
        for ((prev, first, target) in listOf(
            Triple("调用", "借口", "接口"),
            Triple("数学", "公示", "公式"),
            Triple("会议", "既要", "纪要"),
            Triple("订单", "乡情", "详情")
        )) {
            val ranked = CandidateContextReranker().rerank(
                listOf(FlypyCandidate(first), FlypyCandidate(target)),
                prevWord = prev, contextScorer = scorer
            )
            assertEquals(prev, target, ranked.first().candidate.text)
            assertEquals(1, ranked.first().originalRimeIndex)
        }
    }

    @Test fun shortPhraseDisambiguationPreservesSlotsAndSelection() {
        val client = FakeClient().apply {
            items = listOf(RimeCandidate("公示", "gong shi", false, true),
                RimeCandidate("工", "gong", false, false),
                RimeCandidate("攻势", "gong shi", false, true),
                RimeCandidate("公式", "gong shi", false, true),
                RimeCandidate("公司", "gong si", false, true))
        }
        val tasks = mutableListOf<Runnable>()
        var calls = 0
        val engine = RimeInputEngine(client, neuralAsyncDispatcher = { tasks.add(it) },
            neuralSentenceScorer = NeuralSentenceScorer { ctx, words ->
                calls++
                assertEquals("请代入数学", ctx)
                assertEquals(listOf("公示", "攻势", "公式"), words)
                floatArrayOf(-5f, -6f, -1f)
            })
        engine.surroundingContextProvider = { "请代入数学" }
        engine.type("gongshi")
        assertEquals("公示", engine.state.value.candidates.first().text)
        tasks.forEach { it.run() }
        assertEquals(1, calls)
        assertEquals(listOf("公式", "工", "公示", "攻势", "公司"), engine.state.value.candidates.map { it.text })
        engine.select(0)
        assertEquals(3, client.chosen)
        tasks.clear()
        engine.type("gongshi")
        engine.freezeCandidates()
        tasks.forEach { it.run() }
        assertEquals(1, calls)
        assertEquals("公示", engine.state.value.candidates.first().text)
        tasks.clear()
        engine.setFixedCandidateOrder(true)
        engine.type("a")
        assertTrue(tasks.isEmpty())
        engine.clear()
        engine.setFixedCandidateOrder(false)
        engine.setIncognitoMode(true)
        engine.type("gongshi")
        assertTrue(tasks.isEmpty())
    }

    @Test fun noShortPhraseOverrideForMissingModelLowConfidenceOrOtherReadings() {
        val cands = listOf(FlypyCandidate("开始"), FlypyCandidate("开市"))
        val indices = intArrayOf(0, 1)
        for (scores in listOf(floatArrayOf(), floatArrayOf(0f, 0.9f), floatArrayOf(0f, Float.NaN))) {
            assertNull(ShortPhraseReranker.refine("即将", NeuralSentenceScorer { _, _ -> scores },
                cands, indices, listOf(0, 1)))
        }
        val meta = cands.map { RimeCandidate(it.text, "", false, true) }
        assertTrue(ShortPhraseReranker.slots(cands, indices, meta, false).isEmpty())
        assertEquals(listOf(0, 1), ShortPhraseReranker.slots(cands, indices, meta, true))
        assertTrue(ShortPhraseReranker.slots(cands, indices, listOf(meta[0], meta[1].copy(isFullCoverage = false)), true).isEmpty())
    }

    @Test fun compactDictionaryHasDailyAndTechnicalWordsAndReadings() {
        val root = listOf("src/main/assets", "app/src/main/assets").map { File(it, "rime/cn_dicts") }.first { it.exists() }
        val rows = listOf("base", "oral_guard").flatMap { name ->
            File(root, "$name.dict.yaml").readLines().filter { it.contains('\t') && !it.startsWith("#") }
        }.map { it.split('\t') }.associate { it[0] to it[1] }
        assertEquals("hou xuan ci", rows["候选词"])
        assertEquals("jie kou", rows["接口"])
        assertEquals("wai mai", rows["外卖"])
        assertEquals("da mo xing", rows["大模型"])
        assertEquals("wan an", rows["晚安"])
        assertEquals("zi ci", rows["字词"])
        assertEquals("hui hua", rows["会话"])
        assertEquals("ci ku", rows["词库"])
    }

    @Test fun flypy14GeneratedAndNativeCandidatesCommitExactlyWhatIsShown() {
        val client = FakeClient()
        client.items = listOf(
            RimeCandidate("令觉人才", "ling jue ren cai", true, true),
            RimeCandidate("令觉认真", "ling jue ren zhen", true, true),
            RimeCandidate("令", "ling")
        )
        val engine = RimeInputEngine(client, InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            flypy14SlotCharIndex = Flypy14DecoderTest.index)
        engine.neuralAvailable = { false }
        engine.flypy14Decoder = Flypy14DecoderTest.decoder()
        engine.surroundingContextProvider = { "强化科技" }
        val code = "lJJTEDCD"
        engine.type(code)
        val page = engine.state.value
        assertEquals("领军人才", page.candidates.first().text)
        assertEquals("ling jun ren cai", page.preedit)
        assertEquals("令觉人才", page.candidates[1].text)
        assertEquals("领军人才", (engine.select(0) as EngineResult.Commit).text)
        assertEquals(-1, client.chosen)
        engine.type(code)
        assertEquals("领军人才", (engine.onKey(KeyInput.Space) as EngineResult.Commit).text)
        engine.type(code)
        assertEquals("领军人才", engine.flush())
        engine.type(code)
        assertEquals("令觉人才", (engine.select(1) as EngineResult.Commit).text)
        assertEquals(0, client.chosen)
        engine.type(code)
        engine.setFixedCandidateOrder(true)
        assertEquals(client.items.map { it.text }, engine.state.value.candidates.map { it.text })
        engine.setFixedCandidateOrder(false)
        assertEquals("领军人才", engine.state.value.candidates.first().text)
        engine.setIncognitoMode(true)
        assertFalse(engine.state.value.candidates.any { it.text == "领军人才" })
    }

    @Test fun flypy14DoesNotLoadForOtherSchemes() {
        val engine = RimeInputEngine(FakeClient(), InputScheme.RIME_PINYIN)
        var requests = 0
        engine.requestFlypy14Decoder = { requests++ }
        engine.setInputScheme(InputScheme.RIME_T9_PINYIN)
        engine.setInputScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY)
        assertEquals(0, requests)
        engine.setInputScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        assertEquals(1, requests)
    }
}
