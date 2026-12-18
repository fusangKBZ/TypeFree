package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.*
import org.junit.Assert.*
import org.junit.Test

import com.typefree.ime.ime.candidates.Flypy14WidthPolicy
import java.nio.file.Files
import java.io.File

/** End-to-end checks for the 14-key selection, dictionary and display-index contracts. */
class Flypy14P4AcceptanceTest {
    private val nativeWords = "不步布部补捕卜怖簿埠哺埔".map {
        RimeCandidate(it.toString(), "bu", isFullCoverage = true)
    }
    private fun engine(history: SelectionHistory, fake: FakeRimeClient, context: String = "我也") =
        RimeInputEngine(
            rimeBridge = fake, initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = null, neuralBeamDecoder = null
        ).apply {
            selectionHistory = history
            surroundingContextProvider = { context }
        }
    private fun fake() = FakeRimeClient {
        RimeContextSnapshot(preedit = "BU", rawInput = "BU", candidates = nativeWords)
    }
    private fun typeCode(engine: RimeInputEngine, code: String = "BU"): List<String> {
        engine.clear()
        code.forEach { engine.onKey(KeyInput.CharKey(it)) }
        return engine.state.value.candidates.map { it.text }
    }

    @Test fun explicitSelectionPersistsWithoutPlaintextContextAndPreservesNativeIndex() {
        var now = 100_000L
        val hist = SelectionHistory(clock = {now})
        val ctx = "这段模拟前文不能落盘"
        val bridge = fake()
        val ime = engine(hist, bridge, ctx)
        val base = typeCode(ime)
        val target = "捕"
        val original = base.indexOf(target)
        assertTrue(original > 2)
        repeat(6) {
            now += 10_000
            val order = typeCode(ime)
            val index = order.indexOf(target)
            assertTrue(index >= 0)
            val commit = ime.select(index) as EngineResult.Commit
            assertEquals(target, commit.text)
            assertEquals(5, bridge.lastSelectedIndex)
        }
        val lines = hist.exportLines()
        assertTrue(lines.isNotEmpty())
        assertFalse(lines.any { it.contains("落盘") || it.contains(ctx) })
        val restored = SelectionHistory(clock = {now})
        restored.restore(lines.asSequence())
        val result = typeCode(engine(restored, fake(), ctx))
        assertTrue(result.toString(), result.indexOf(target) in 0 until original)
        assertEquals(base.sorted(), result.sorted())
        restored.clear()
        assertEquals(base, typeCode(engine(restored, fake(), ctx)))
    }

    @Test fun privateFixedAndPersonalizationDisabledSessionsDoNotLearn() {
        for (mode in 0..2) {
            val hist = SelectionHistory()
            val ime = engine(hist, fake())
            when (mode) {
                0 -> ime.setIncognitoMode(true)
                1 -> ime.setFixedCandidateOrder(true)
                2 -> ime.allowPersonalization = { false }
            }
            val words = typeCode(ime)
            assertEquals("捕", (ime.select(words.indexOf("捕")) as EngineResult.Commit).text)
            assertTrue(hist.exportLines().isEmpty())
            typeCode(ime)
            ime.onKey(KeyInput.Space)
            assertTrue(hist.exportLines().isEmpty())
        }
    }

    @Test fun partialCandidatesDoNotTrainAndUndoDoesNotPromote() {
        var now = 200_000L
        val history = SelectionHistory(clock = {now})
        val bridge = fake()
        val ime = engine(history, bridge)
        val base = typeCode(ime)
        val target = base[5]
        ime.select(5)
        now += 30
        history.deleted(target)
        val next = typeCode(ime)
        assertTrue(next.indexOf(target) >= 5)
        val partialHist = SelectionHistory()
        val partial = engine(partialHist, bridge)
        val list = typeCode(partial, "BUGC")
        partial.select(list.indexOf("捕"))
        assertTrue(partialHist.exportLines().isEmpty())
    }

    private class FakeRimeClient(
        private var snapshotProvider: () -> RimeContextSnapshot = { RimeContextSnapshot() }
    ) : RimeSessionClient {
        var lastSelectedIndex: Int = -1
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 45_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = true
        override fun processKeyText(keys: String): RimeContextSnapshot = snapshotProvider()
        val reads=mutableListOf<Int>()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            reads.add(maxCandidates)
            val snapshot = snapshotProvider()
            return snapshot.copy(candidates=snapshot.candidates.take(maxCandidates), hasMore=snapshot.candidates.size>maxCandidates)
        }
        override fun selectCandidate(index: Int): String? {
            lastSelectedIndex = index
            return snapshotProvider().candidates.getOrNull(index)?.text
        }
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-fake"
    }

    private val historyKey = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14.name + ":BU"
    @Test fun contextsBoundedSerializableAndWeakenOnUndo() {
        var now = 1_900_000_000_000L
        val h = SelectionHistory(clock = { now })
        val ctx = "这个测试不该保留前文"
        val losers = listOf("不", "不", "捕", "步", "布", "部", "补", "卜")
        h.recordPairwise(historyKey, "捕", losers, 6, true, ctx)
        val (global, local) = h.pairwiseBuckets(historyKey, ctx)
        assertEquals(4, local!!.edges.size)
        assertTrue(local.edges.values.all { it.winner == "捕" && it.loser != "捕" })
        val edge = local.edges.values.first()
        assertTrue(edge.margin > global!!.edges.values.first().margin)
        assertEquals(edge.margin / 2, edge.decayedMargin(now + 30L*86_400_000), 0.0001)
        assertNull(h.pairwiseBuckets(historyKey, "其他").second)
        val lines = h.exportLines()
        assertTrue(lines.isNotEmpty())
        assertFalse(lines.any { it.contains("前文") })
        val restored = SelectionHistory(clock = { now })
        restored.restore((lines + listOf("W\tbad", "S\tbad\tbad\tNaN")).asSequence())
        assertEquals(4, restored.pairwiseBuckets(historyKey, ctx).second!!.edges.size)
        restored.clear()
        assertNull(restored.pairwiseBuckets(historyKey, ctx).first)
        assertNull(restored.pairwiseBuckets(historyKey, ctx).second)
        now += 150
        h.deleted("捕")
        val rolled = h.pairwiseBuckets(historyKey, ctx).second!!
        assertTrue(rolled.edges.values.none { it.winner == "捕" && it.margin >= edge.margin })
        assertTrue(rolled.suppressions.containsKey("捕"))
    }

    @Test fun learnedChoiceOutweighsSpaceAndPersonalWordsGetPriority() {
        fun learn(explicit: Boolean, personal: Boolean, n: Int): Double {
            val hist = SelectionHistory(clock = { 1_900_000_000_000L })
            repeat(n) { hist.recordPairwise(historyKey, "捕", listOf("不"), if (explicit) 4 else 0,
                    explicit, null, personal) }
            return hist.pairwiseBuckets(historyKey, null).first!!.edges.values.single().margin
        }
        val selected = learn(true, false, 1)
        assertTrue(learn(false, false, 100) < selected)
        assertTrue(learn(true, true, 1) > selected)
        assertTrue(learn(true, false, 100) <= SelectionHistory.MAX_PAIRWISE_MARGIN)
    }

    private fun strip(texts: List<String>, dp: Int, scale: Float, density: Float = 2.625f) =
        Flypy14WidthPolicy.plan(texts.map { FlypyCandidate(it, "") }, dp * density, density, scale,
            alwaysShowExpandButton = true,
            measureTextPx = { t, _, m -> t.codePointCount(0, t.length) * m.textFontSp * density * scale })

    @Test fun stripMappingIsCompleteAndWithinBudgetAcrossWidths() {
        val texts = listOf("这个输入法应该怎样提升命中率", "这个输入法应该如何提升命中率",
            "这个输入法应该尽快提高命中率", "这", "输入", "这个", "𠮷祥") + (0..98).map { "候选" + it }
        for (width in listOf(210, 258, 300, 345, 390, 560, 803)) for (scale in listOf(.85f,1f,1.35f,1.8f)) {
            val p = strip(texts, width, scale)
            val all = listOf(p.primaryChip!!) + p.tailChips
            assertEquals(0, all.first().originalIndex)
            assertTrue(p.showExpandButton)
            assertTrue(p.measuredCount <= Flypy14WidthPolicy.MAX_MEASURE_WINDOW)
            assertEquals(texts.indices.toList(), all.map { it.originalIndex }.sorted())
            for (chip in all) assertEquals(texts[chip.originalIndex], chip.fullText)
            val visible = all.take(p.firstScreenCount)
            val used = visible.sumOf { it.estimatedWidthPx.toDouble() } +
                    2.625 * p.metrics.itemSpacingDp * (visible.size - 1)
            assertTrue("used=$used vs " + p.availableCandidatesPx + " for $width x $scale",
                    used <= p.availableCandidatesPx + 1)
            if (width >= 300 && scale <= 1.35f && visible.none { it.fullText.length <= 2 }) {
                val nextShort = all.first { it.fullText.length == 1 }
                assertTrue(visible.toString(), used + 2.625 * p.metrics.itemSpacingDp +
                        nextShort.estimatedWidthPx > p.availableCandidatesPx - 1)
            }
        }
    }

    @Test fun similarSentencesKeepDifferencesAndFullOriginalStrings() {
        val texts = listOf("今天幼儿园的班主任老师通知各位家长明天上午到教室开会", "今天幼儿园的班主任老师通知各位家长明天下午到教室开会", "今", "今天")
        val p = strip(texts, 395, 1f)
        val first = p.primaryChip!!
        val second = p.tailChips.first { it.originalIndex == 1 }
        assertTrue(first.isTruncated)
        assertTrue(first.displayText, first.displayText.contains("上"))
        assertTrue(second.displayText, second.displayText.contains("下"))
        assertEquals(texts[1], second.fullText)
        assertNull(strip(emptyList(), 260, 1f).primaryChip)
    }


    @Test fun wordIndexHonorsExactSwipesDelimitersAndMalformedKeys() {
        val index = Flypy14GraphIndex.fromDictContentsForTest(
            mapOf("base" to "你好\tni hao\t55000\n你好\tni hao\t25000\n布告\tbu gao\t65000\n金曲奖\tjin qu jiang\t450\n混淆\t35000\n")
        )
        assertTrue(index.isReady)
        val words = index.endingAt("BUGC", 2)
        assertEquals(1, words.count { it.text == "你好" })
        assertTrue(words.any { it.text == "布告" })
        assertTrue(index.endingAt("BU'GC", 2).any { it.text == "你好" })
        assertTrue(index.endingAt("niGC", 2).any { it.text == "你好" })
        assertFalse(index.endingAt("bUGC", 2).any { it.text == "你好" })
        assertTrue(index.endingAt("BUGCJBQUJl", 5).any { it.text == "金曲奖" })
        for (s in listOf("B'UGC", "BUGC'", "BU''GC", "BUG", ";BUGC", "BUGC%")) {
            assertTrue(s, index.endingAt(s,2).isEmpty())
        }
        index.invalidateSource("base")
        assertTrue(index.endingAt("BUGC", 2).isEmpty())
    }

    @Test fun publicIndexRejectsDisabledAndPrivateSourcesAndObsoleteBuilds() {
        val root = Files.createTempDirectory("type-p4-lex").toFile()
        try {
            val dir = root.resolve("cn_dicts").apply {mkdirs()}
            val ids = listOf("builtin_gaming","builtin_tech_internet","contacts","personal","orphan","badkind")
            for (id in ids) dir.resolve("user_" + id + ".dict.yaml").writeText("你好\tni hao\t1100\n")
            val manifest = dir.resolve(".user_lexicons.tsv")
            manifest.writeText("builtin_gaming\t游戏\tcurated\t1\t1\t10000\n" +
                "builtin_tech_internet\t科技\tcurated\t0\t1\t10000\n" +
                "contacts\t通讯录\tcontacts\t1\t1\t10000\n" +
                "personal\t个人\tgboard\t1\t1\t10000\nbadkind\t未知\tunknown\t1\t1\t10000\n")
            val pending = mutableListOf<Runnable>()
            val index = Flypy14GraphIndex(backgroundExecutor = java.util.concurrent.Executor {pending.add(it)})
            index.scheduleRefresh(root)
            assertEquals(0, index.entryCount)
            pending.removeAt(0).run()
            assertEquals(index.activeSources.toString(), 1, index.activeSources.size)
            assertTrue(index.endingAt("BUGC",2).any { it.text == "你好" })
            index.scheduleRefresh(root)
            index.invalidateUserLexicon("builtin_gaming")
            pending.removeAt(0).run()
            assertEquals(0, index.entryCount)
            assertTrue(index.endingAt("BUGC",2).isEmpty())
            manifest.writeText(manifest.readText().replace("curated\t1", "curated\t0"))
            index.refreshFromSharedDirSync(root)
            assertEquals(0, index.entryCount)
        } finally { root.deleteRecursively() }
    }

    @Test fun graphRestoresDroppedCharactersThroughLegalWordAndSingleEdges() {
        val idx = Flypy14DecoderTest.index
        val code = "BUGCmA"
        val inputs = idx.resolveBeamInputsForRawCode(code, 2)!!.copy(
            slotCharLists = listOf("不", "高", "吗"),
            slotPriors = List(3) { floatArrayOf(0f) }
        )
        val entry = Flypy14CandidateGraph.ExternalWordEntry("你好", "nihc", 90000, "base")
        fun graphFor(k: String) = Flypy14CandidateGraph.build(k, inputs, emptyList(), emptyList(),
            graphIndexProvider = { _, end -> if (end == 2) listOf(entry,entry) else emptyList() },
            personalLookup = {_, _ -> emptyList()}, slotCharIndex = idx)
        val graph = graphFor(code)
        assertTrue(graph.hasGraphIndexEdge)
        assertTrue(graph.edgesEndingAt[2].count {it.text == "你好"} == 1)
        assertFalse(graphFor("bUGCmA").hasGraphIndexEdge)
        val scoring = object : Flypy14CandidateGraph.LmScorer {
            override fun charEmission(all:String,historyLen:Int,pos:Int,input:Flypy14SlotCharIndex.ResolvedBeamInputs) = 1
            override fun stepCost(prev:Char,prevPrev:Char,ch:Char,links:String) = 1
            override fun slotPenalty(index:Int,priors:FloatArray) = 0
            override fun finalCost(text:String,baseCost:Int) = baseCost
        }
        val paths = Flypy14CandidateGraph.search(graph, inputs,"",scoring)
        val path = paths.firstOrNull { it.text == "你好吗" }
        assertNotNull(paths.toString(),path)
        assertTrue(path!!.isWordCharHybrid && path.usesGraphIndex && path.recoversPrunedChar)
        assertEquals(-1,path.originalRimeIndex)
        assertEquals(paths.size,paths.map {it.text}.distinct().size)
    }


    @Test fun repeatedPairwiseChoiceAloneIsSufficientToChangeOrderAndSurvivesAsync() {
        val h = SelectionHistory(clock = { 1_900_000_000_000L })
        val ctx = "我也"
        val order = nativeWords.map {it.text}
        val chosen = "部"
        val losers = order.take(3)
        val bridge = fake()
        val ime = engine(h,bridge,ctx)
        val empty = typeCode(ime)
        assertEquals("不", empty.first())
        h.recordPairwise(historyKey,chosen,losers,3,true,ctx)
        assertEquals("不", typeCode(ime).first())
        repeat(4){ h.recordPairwise(historyKey,chosen,losers,3,true,ctx) }
        assertNull(h.best(historyKey,ctx))
        val learned = typeCode(ime)
        assertEquals(learned.toString(),chosen,learned.first())
        assertEquals(empty.sorted(),learned.sorted())
        assertEquals(chosen,(ime.select(0) as EngineResult.Commit).text)
        assertEquals(3,bridge.lastSelectedIndex)
        val asyncHist = SelectionHistory(clock = { 1_900_000_000_000L })
        repeat(4){ asyncHist.recordPairwise(historyKey,chosen,losers,3,true,ctx) }
        val pending = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val testEngine = engine(asyncHist, fake(), ctx)
        testEngine.neuralAsyncDispatcher = {pending.add(it)}
        testEngine.neuralSentenceScorer = NeuralSentenceScorer { _, words ->
            FloatArray(words.size) { if (words[it]=="不") 4f else 0f }
        }
        typeCode(testEngine)
        assertTrue(pending.isNotEmpty())
        while (pending.isNotEmpty()) pending.remove().run()
        assertEquals(chosen, testEngine.state.value.candidates.first().text)
        testEngine.setIncognitoMode(true)
        assertEquals("不",typeCode(testEngine).first())
        testEngine.setIncognitoMode(false)
        testEngine.setFixedCandidateOrder(true)
        assertEquals("不",typeCode(testEngine).first())
    }

    @Test fun commitBySpaceLearnsOnlyWeakPairs() {
        val history = SelectionHistory()
        val ime = engine(history,fake())
        val lead = typeCode(ime).first()
        val commit = ime.onKey(KeyInput.Space) as EngineResult.Commit
        assertEquals(lead,commit.text)
        assertNull(history.best(historyKey,"我也"))
        val local = history.pairwiseBuckets(historyKey,"我也").second!!
        assertTrue(local.edges.isNotEmpty())
        assertTrue(local.edges.values.all { it.winner == lead && it.explicitCount == 0 && it.margin < 0.5 })
    }


    @Test fun publicCacheSurvivesRestartInvalidatesOnSameSizeMutationAndRepairsCorruption() {
        val root = Files.createTempDirectory("p4-cache").toFile()
        try {
            val shared = root.resolve("rime/shared")
            val dict = shared.resolve("cn_dicts").apply { mkdirs() }
            val cache = root.resolve("cache")
            val base = dict.resolve("base.dict.yaml")
            base.writeText("你好\tni hao\t50000\n")
            val mtime = base.lastModified()
            dict.resolve("user_builtin_gaming.dict.yaml").writeText("布告\tbu gao\t70000\n")
            dict.resolve(".user_lexicons.tsv").writeText("builtin_gaming\t游戏\tcurated\t1\t1\t1234\n")
            fun open() = Flypy14GraphIndex().apply { refreshFromSharedDirSync(shared, cache) }
            val cold = open()
            assertTrue(cold.endingAt("BUGC", 2).any { it.text=="你好" })
            assertEquals(1L,cold.diskCacheWritesForTest)
            val file = cache.walkTopDown().filter { it.isFile }.single()
            assertTrue(file.name.contains("base"))
            val warm = open()
            assertEquals(1L,warm.diskCacheHitsForTest)
            assertEquals(cold.endingAt("BUGC",2),warm.endingAt("BUGC",2))
            base.writeText("拟好\tni hao\t50000\n")
            base.setLastModified(mtime)
            val changed = open()
            assertEquals(0L,changed.diskCacheHitsForTest)
            assertTrue(changed.endingAt("BUGC",2).any { it.text=="拟好" })
            assertFalse(changed.endingAt("BUGC",2).any { it.text=="你好" })
            file.writeBytes(byteArrayOf(1,2,3))
            val repaired = open()
            assertEquals(1L,repaired.diskCacheCorruptionsForTest)
            assertEquals(1L,repaired.diskCacheWritesForTest)
            assertEquals(changed.endingAt("BUGC",2),repaired.endingAt("BUGC",2))
            assertEquals(1L,open().diskCacheHitsForTest)
        } finally { root.deleteRecursively() }
    }

    @Test fun graphDoesNoIndexLookupWhileTypingAndUsesStableImmutableRequest() {
        val calls = mutableListOf<String>()
        val external = Flypy14CandidateGraph.ExternalWordEntry("你好","nihc",90000,"base")
        val lm = listOf("src/main/assets", "app/src/main/assets").map(::File)
            .first { it.exists() }.resolve("predict/flypy14_lm.tsv")
        val decoder = lm.useLines { lines -> Flypy14Decoder.loadWithGraphSources(lines,
            graphIndexProvider = { code,end ->
                calls.add(code)
                if (end==2) listOf(external) else emptyList()
            }, personalLookup = {_,_ -> emptyList()}) }
        val index = Flypy14DecoderTest.index
        val code = "BUGCmA"
        val input = index.resolveBeamInputsForRawCode(code,2)!!
        val meta = listOf(RimeCandidate("你", "ni",isFullCoverage=false))
        val list = listOf(IndexedCandidate(FlypyCandidate("你",""),0))
        var request: Flypy14Decoder.AsyncGraphRequest? = null
        decoder.merge(code,input,"今天",list,meta) {request=it}
        assertTrue(calls.isEmpty())
        assertNotNull(request)
        val result1 = decoder.searchGraphAsync(request!!)
        assertTrue(calls.isNotEmpty())
        assertNotNull(result1)
        decoder.reset()
        decoder.merge("JBQUJl", index.resolveBeamInputsForRawCode("JBQUJl",2)!!, "今年",list,meta)
        val result2 = decoder.searchGraphAsync(request!!)
        assertEquals(result1!!.paths,result2!!.paths)
        assertTrue(calls.all {it==code})
    }

    @Test fun shortPhraseScoringPrecedesGraphOnlyWorkAndGraphFallsBackWithoutAModel() {
        val code = "CUZOlE"
        val chars = listOf("只做了", "制作了").map {
            RimeCandidate(it,"zhi zuo le", isFullCoverage = true, isSentence = false)
        }
        val bridge = FakeRimeClient {
            RimeContextSnapshot(preedit = code, rawInput = code, candidates = chars)
        }
        val ime = engine(SelectionHistory(),bridge)
        val lm = listOf("src/main/assets", "app/src/main/assets").map(::File)
            .first { it.exists() }.resolve("predict/flypy14_lm.tsv")
        var lookups = 0
        ime.flypy14Decoder = lm.useLines {
            Flypy14Decoder.loadWithGraphSources(it, graphIndexProvider = {_,_ -> lookups++; emptyList()})
        }
        ime.flypy14SlotCharIndex = Flypy14DecoderTest.index
        var work: Runnable? = null
        ime.neuralAsyncDispatcher = { work=it }
        var calls = 0
        ime.neuralSentenceScorer = NeuralSentenceScorer { _, words ->
            calls++
            FloatArray(words.size){ if (words[it]=="制作了") 7f else -2f }
        }
        assertEquals("只做了",typeCode(ime,code).first())
        assertEquals(0,lookups)
        assertEquals(0,calls)
        assertNotNull(work)
        work!!.run()
        assertTrue(calls>0)
        assertEquals("制作了",ime.state.value.candidates.first().text)
        ime.neuralAvailable = {false}
        ime.neuralSentenceScorer = null
        work = null
        typeCode(ime,code)
        assertEquals(0,lookups)
        assertNotNull(work)
        work!!.run()
        assertTrue(lookups>0)
        work = null
        val previous = lookups
        typeCode(ime,code)
        val stale = work!!
        ime.freezeCandidates()
        stale.run()
        assertEquals(previous,lookups)
    }

    @Test fun longCandidatesThatFitInOldStripRemainCompleteAndInOrder() {
        val cases = listOf(
            listOf("这个景点周边都有啥酒店呀","这个景点周边都有啥酒店吖","这个","这"),
            listOf("当然知道他","当然知道她","当然知道呀","放"),
            listOf("中国文化旅游产业博览会","中国文化旅游产业博览高","中"),
            listOf("支持银行机构在依法合规前提下","支持银行机构在依法合规前提吓","只是")
        )
        for (texts in cases) for (dp in listOf(320,360,393,430,560)) {
            val plan = strip(texts,dp-24,1f)
            val visible = (listOfNotNull(plan.primaryChip)+plan.tailChips).take(plan.firstScreenCount)
            var left = dp-24-50f
            val old = texts.withIndex().takeWhile { (i,t) ->
                left -= (if(i>0) 8f else 0f) + t.length*15.5f+24
                left>=0f
            }.map {it.value}
            assertEquals("$dp $texts",old,visible.take(old.size).map {it.displayText})
        }
    }
    @Test fun pairwiseSignalsStayInContextAcrossPunctuationRestartAndUndo() {
        val one = "当你已经到达时，"
        val same1Char = "明天司机通知时，"
        val novel = "我们吃完午饭，"
        val choices = nativeWords.map { FlypyCandidate(it.text,"") }
        val ids = IntArray(choices.size) {it}
        var now = 1_900_000_000_000L
        fun rank(h: SelectionHistory, context: String?): List<String> =
            Flypy14PairwiseRanker.rerankCandidates(choices,ids,h,historyKey,context,
                "BU",1,nativeWords).first.map { it.text }
        val h = SelectionHistory(clock={now})
        repeat(3) {
            h.recordPairwise(historyKey,"部",listOf("不","步","布"),3,true,one)
            now += 300
        }
        // Tier 1 (2-char Hanzi tail "达时") exact match
        assertEquals("部",rank(h,one).first())
        val oneBuckets = h.pairwiseBackoffBuckets(historyKey,one)
        val same1Buckets = h.pairwiseBackoffBuckets(historyKey,same1Char)
        val novelBuckets = h.pairwiseBackoffBuckets(historyKey,novel)
        assertNotNull(oneBuckets.ctx2)
        assertNull(same1Buckets.ctx2)
        assertNotNull(same1Buckets.ctx1)
        assertNull(novelBuckets.ctx2)
        assertNull(novelBuckets.ctx1)
        assertNotNull(novelBuckets.global)
        // Tier 2 (1-char tail "时") promotes to Top-1; Tier 3 (global transfer from 3 contextual picks)
        // lifts "部" ahead of runners-up in novel contexts without hijacking protected Top-1.
        assertEquals("部",rank(h,same1Char).first())
        assertEquals(1,rank(h,novel).indexOf("部"))

        val saved = h.exportLines()
        assertFalse(saved.any { it.contains("到达") || it.contains("达时") })
        val restored=SelectionHistory(clock={now})
        restored.restore(saved.asSequence())
        assertEquals("部",rank(restored,one).first())
        assertEquals("部",rank(restored,same1Char).first())
        assertEquals(1,rank(restored,novel).indexOf("部"))

        h.deleted("部")
        assertTrue(h.pairwiseBackoffBuckets(historyKey,one).ctx2!!.suppressions.containsKey("部"))
        assertTrue(h.pairwiseBackoffBuckets(historyKey,same1Char).ctx1!!.suppressions.containsKey("部"))
        assertTrue(h.pairwiseBackoffBuckets(historyKey,novel).global!!.suppressions.containsKey("部"))

        // Global pairwise learning transfers to novel contexts, while specific context overrides conflicting global
        val noContext=SelectionHistory(clock={now})
        repeat(5) {
            noContext.recordPairwise(historyKey,"部",listOf("不","步","布"),3,true,null)
            now += 300
        }
        assertEquals("部",rank(noContext,null).first())
        assertEquals("部",rank(noContext,novel).first())
        repeat(3) {
            noContext.recordPairwise(historyKey,"步",listOf("不","部","布"),2,true,novel)
            now += 300
        }
        assertEquals("步",rank(noContext,novel).first())
        assertEquals("部",rank(noContext,same1Char).first())
    }
}
