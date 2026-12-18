package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.*
import org.junit.Assert.*
import org.junit.Test

/** Independent checks on ranking, browse snapshots, commit indices and the key path. */
class Flypy14P3AcceptanceTest {
    private fun native(text: String, comment: String = "bu", full: Boolean = true) =
        RimeCandidate(text, comment, isFullCoverage = full)

    private val words = ("不步布部补捕卜怖簿埠哺埔卟钚逋晡醭瓿钸蔀" +
        "你尼泥拟逆腻霓倪妮昵匿睨溺旎鲵坭猊怩铌伲" +
        "比笔必闭逼壁毕鼻币避彼碧臂毙弊鄙蔽庇辟匕" +
        "怒努奴弩驽").mapIndexed { i, c ->
        native(c.toString(), listOf("bu", "ni", "bi", "nu")[i / 20])
    }
    private fun single(
        scores: (List<String>) -> FloatArray,
        protect: String? = null,
        meta: List<RimeCandidate> = words,
        known: (Char) -> Boolean? = { true }
    ): SingleCharNeuralReranker.ExpandedPoolRefinement? {
        val original = meta.take(24)
        val list = original.map { FlypyCandidate(it.text, "") }
        val map = IntArray(list.size) { it }
        val eligible = SingleCharNeuralReranker.slots(list, map, original, "BU", protect)
        return SingleCharNeuralReranker.refineExpandedPool(
            "希望", NeuralSentenceScorer { _, texts -> scores(texts) },
            list, map, eligible, original, "BU", protectedText = protect, expandedMeta = meta, isKnownChar = known
        )
    }

    @Test fun expandedPoolScoresOnceAndPreservesNativeTail() {
        var calls = 0
        val ranked = single({ texts ->
            calls++
            assertEquals(48, texts.size)
            assertEquals(texts.distinct(), texts)
            FloatArray(texts.size) { when (it) { 23 -> 4f; 24 -> 10f; else -> 0f } }
        })!!
        assertEquals(1, calls)
        assertEquals(23, ranked.indices[0])
        assertEquals(24, ranked.indices[1])
        assertEquals(words.indices.toList(), ranked.indices.sorted())
        assertEquals(words.size, ranked.candidates.size)
        ranked.indices.forEachIndexed { i, j -> assertEquals(words[j].text, ranked.candidates[i].text) }
    }

    @Test fun unseenHanziCannotStealTheLeadAndStayReachableByNativeIndex() {
        val excluded = setOf(words[15].text, words[27].text)
        var scored: List<String> = emptyList()
        val ranked = single({ texts ->
            scored = texts.toList()
            FloatArray(texts.size) { if (texts[it] in excluded) 30f else if (it == 12) 5f else 0f }
        }, known = { it.toString() !in excluded })!!
        assertEquals(48, scored.size)
        assertTrue(scored.none { it in excluded })
        assertEquals(12, ranked.indices.first())
        assertEquals(15, ranked.indices[15])
        assertEquals(words.indices.toList(), ranked.indices.sorted())
        assertTrue(ranked.indices.indexOf(27) >= 24)
        assertEquals(1, ranked.candidates.count { it.text == words[27].text })
    }

    @Test fun smallAdvantageDoesNotReplacePreviousTopAndInvalidScoresAbort() {
        val result = single({ texts -> FloatArray(texts.size) { if (it == 12) 1.4f else 0f } })!!
        assertEquals(0, result.indices[0])
        assertEquals(12, result.indices[1])
        assertNull(single({ floatArrayOf(1f) }))
        assertNull(single({ FloatArray(it.size) { Float.NaN } }))
        assertNull(single({ error("scorer unavailable") }))
    }

    @Test fun pinnedAndWrongReadingAndPartialAreNeverScored() {
        val meta = words.toMutableList()
        meta[1] = native("好", "hao")
        meta[2] = native("哦", "bu", false)
        meta[30] = native("是", "shi")
        meta[31] = native("欢", "bu", false)
        val result = single({ texts ->
            assertFalse(texts.any { it in setOf("不", "好", "哦", "是", "欢") })
            FloatArray(texts.size) { it.toFloat() }
        }, "不", meta)!!
        assertEquals(listOf(0, 1, 2), result.indices.take(3))
    }

    @Test fun staleAndChangedRawSnapshotsAreNotMerged() {
        val large = RimeContextSnapshot(rawInput = "BU", preedit = "BU", candidates = words)
        val base = large.copy(candidates = words.take(24), hasMore = true)
        fun accepted(s: RimeContextSnapshot) = SingleCharNeuralReranker.isValidExpandedSnapshot(base, s, "BU")
        assertTrue(accepted(large))
        assertFalse(accepted(base))
        assertFalse(accepted(large.copy(rawInput = "CU")))
        assertFalse(accepted(large.copy(candidates = words.reversed())))
    }

    @Test fun groupedPhraseScoresAreMappedBackToCorrectOriginalIndices() {
        val pairs = listOf("不必","比拟","不比","泥笔","比比","不布","拟定","不闭","步步","比你","泥泥","不腻")
        val raw = pairs.mapIndexed { j,t -> native(t, if(j==6) "ni ding" else when(t[0]){
            '比' -> "bi bi"; '泥' -> "ni bi"; else -> "bu bi"
        }) }
        val list = pairs.map { FlypyCandidate(it,"") }
        val map = IntArray(list.size) { it }
        val slots = ShortPhraseReranker.slots(list,map,raw,false,"BUBU",true)
        assertTrue(slots.size > 8)
        assertFalse(6 in slots)
        val scorer = NeuralSentenceScorer { _, texts ->
            assertEquals(listOf("不必","不比","不布","不闭","不腻"), texts.take(5))
            FloatArray(texts.size) { if (texts[it]=="不腻") 5f else 0f }
        }
        val result = ShortPhraseReranker.refine("读着", scorer, list, map, slots, raw, true)!!
        assertEquals(11, result.second[0])
        assertEquals(6, result.second[6])
        assertEquals(pairs.sorted(),result.first.map{it.text}.sorted())
        assertFalse(ShortPhraseReranker.isEligibleFlypy14TwoCharCode("bubi"))
    }

    @Test fun longerSentencesStartPromotionAtSixAndKeepAllOriginalIndices() {
        val values = listOf("你好吗","你好啊","你","你好","好","号","尼","你好吗呀","你好吧","你好呀")
        val meta = values.map { native(it,"",it.length==3) }
        val native = values.mapIndexed { j,t -> IndexedCandidate(FlypyCandidate(t,""),j) }
        val result = Flypy14CandidateFusion.merge(native,native,native,meta,3,false,
            beamSlotCharLists=listOf("你","好","吗啊吧"), contextReranker=CandidateContextReranker())
        assertEquals(native.take(5),result.take(5))
        assertEquals(8,result[5].originalRimeIndex)
        assertEquals(values.indices.toList(),result.map{it.originalRimeIndex}.sorted())
        assertEquals(9,result.last().originalRimeIndex)
    }

    @Test fun readingOrderUsesRankAndHonorsPrivacyAndLocks() {
        val options = listOf("bu","bi","nu","ni")
        val ni = listOf(native("你","ni"),native("泥","ni"),native("不","bu"))
        val list = ni.map { FlypyCandidate(it.text,"") }
        val map = intArrayOf(0,1,2)
        val order=Flypy14ReadingPolicy.reorderOptions("BU", options, list, map, ni)
        assertEquals("ni",order.first())
        assertEquals(options.sorted(),order.sorted())
        assertEquals(options,Flypy14ReadingPolicy.reorderOptions("BU",options,list,map,ni,isIncognito=true))
        assertEquals(options,Flypy14ReadingPolicy.reorderOptions("BU",options,list,map,ni,hasLockedSyllables=true))
        assertEquals(options,Flypy14ReadingPolicy.reorderOptions("BU",options,list,map,ni,isFixedCandidateOrder=true))
        assertEquals(options,Flypy14ReadingPolicy.reorderOptions("bu",options,list,map,ni))
        assertEquals(options,Flypy14ReadingPolicy.reorderOptions("BU",options,list,map,ni,isFlypy14Mode=false))
    }

    @Test fun adjacentPagesUseCurrentNativeIndicesAndCannotResurrectRemovedItems() {
        val opts = listOf("ni","bu","bi","nu")
        assertEquals(listOf("ni"),Flypy14ReadingPolicy.adjacentTargets(opts,""))
        assertEquals(listOf("bu",""),Flypy14ReadingPolicy.adjacentTargets(opts,"ni"))
        assertEquals(listOf("bi"),Flypy14ReadingPolicy.adjacentTargets(opts,"nu"))
        assertNull(Flypy14ReadingPolicy.resolveLockPlan("BU","ba"))
        val meta = listOf(native("你","ni"),native("不","bu"),native("泥","ni"))
        val pages=Flypy14ReadingPolicy.precomputeAdjacentPages(5L, "BU",0,opts,"",
            meta.map{FlypyCandidate(it.text,"")}, intArrayOf(0,1,2),meta,"BU",true,true)
        val page = pages.getValue("ni")
        assertEquals("ni",page.lockPlan!!.rebuiltCode)
        val now = listOf(native("拟","ni"),native("泥","ni"))
        val recon = Flypy14ReadingPolicy.reconcileWithNativeLockedSnapshot(page,now,true)
        assertEquals(listOf("泥","拟"),recon.candidates.map { it.text })
        assertEquals(listOf(1,0),recon.rimeIndexMap.toList())
    }

    @Test fun existing14SchemeLoadsDecoderAfterProcessRestart() {
        val engine = RimeInputEngine(rimeBridge = FakeRimeClient(), initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        var calls = 0
        engine.requestFlypy14Decoder = { calls++ }
        // The initial binding also requests loading. Re-selecting the same scheme
        // while the decoder is still missing must reach the idempotent loader.
        val previous = calls
        engine.setInputScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        assertEquals(previous + 1, calls)
    }

    @Test fun silentRefreshKeepsReadyWithAndWithoutFingerprintsWhenOffline() {
        val root = java.nio.file.Files.createTempDirectory("typeneo-p3-offline").toFile()
        try {
            val shared = root.resolve("shared").apply { mkdirs() }
            val manager = RimeDataManager(shared, root.resolve("user").apply { mkdirs() }, FakeRimeClient())
            val preset = com.typefree.core.ime.lexicon.RemoteLexiconCatalog.liveDailyHotwordsPreset()
            val dict = root.resolve("hot.yaml").apply { writeText("美光\tmei guang\t40\n电压钳\tdian ya qian\t50\n") }
            val descriptor = manager.installRemoteOpenLexiconFromTypedFilesSync(
                preset, listOf(dict to com.typefree.core.ime.lexicon.RemoteLexiconFormat.RIME_DICT_YAML)
            )
            val installed = shared.resolve(descriptor.relativeFilePath)
            val original = installed.readBytes()
            val fingerprints = shared.resolve("cn_dicts/.etag_" + preset.id + ".txt")
            assertTrue(manager.isReady)
            val ready = manager.deploymentState.value
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val offline = okhttp3.OkHttpClient.Builder().addInterceptor {
                calls.incrementAndGet()
                assertSame(ready, manager.deploymentState.value)
                throw java.io.IOException("offline")
            }.build()
            for (withSavedTags in listOf(false, true)) {
                if (withSavedTags) {
                    fingerprints.writeText(preset.allTypedSourceParts().mapIndexed { index, _ ->
                        if (index == 0) "scel-v2:sha256:deadbeef" else "etag-v1"
                    }.joinToString("\n"))
                } else assertFalse(fingerprints.exists())
                calls.set(0)
                val failure = runCatching {
                    kotlinx.coroutines.runBlocking {
                        manager.refreshLiveHotwordsIfStale(maxAgeMillis = 0L, httpClient = offline)
                    }
                }.exceptionOrNull()
                assertTrue(failure.toString(), failure is java.io.IOException)
                assertTrue(calls.get() > 0)
                assertSame(ready, manager.deploymentState.value)
                assertArrayEquals(original, installed.readBytes())
            }
        } finally {
            root.deleteRecursively()
        }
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


    @Test fun deepResultSelectedByNativeIdNoNativeCallsFromScoringAndNoDuplicatePages() {
        val fake = FakeRimeClient { RimeContextSnapshot(preedit="BU", rawInput="BU", candidates=words) }
        val jobs = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val engine = RimeInputEngine(rimeBridge=fake, initialScheme=InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralAsyncDispatcher={jobs.add(it)},
            neuralSentenceScorer=NeuralSentenceScorer { _, texts ->
                FloatArray(texts.size) { if(texts[it]==words[30].text) 20f else 0f }
            }).also { it.surroundingContextProvider={"我们"} }
        "BU".forEach {engine.onKey(KeyInput.CharKey(it))}
        assertEquals(24,engine.state.value.candidates.size)
        val reads=fake.reads.toList()
        assertTrue(60 in reads)
        while(jobs.isNotEmpty()) jobs.remove().run()
        assertEquals(reads, fake.reads)
        fun visible()=engine.state.value.candidates.map{it.text}
        assertEquals(words[30].text,visible()[1])
        assertEquals(60,visible().size)
        assertTrue(engine.state.value.hasMore)
        engine.requestMoreCandidates(100)
        assertEquals(words.map{it.text}.sorted(),visible().sorted())
        val committed=engine.select(1) as EngineResult.Commit
        assertEquals(words[30].text,committed.text)
        assertEquals(30,fake.lastSelectedIndex)
    }

    @Test fun freezeInvalidatesBackgroundExpansionAndClearDropsPages() {
        val fake=FakeRimeClient{ RimeContextSnapshot(preedit="BU", rawInput="BU", candidates=words) }
        val jobs=java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val engine=RimeInputEngine(rimeBridge=fake, initialScheme=InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralAsyncDispatcher={jobs.add(it)},
            neuralSentenceScorer=NeuralSentenceScorer { _, texts -> FloatArray(texts.size) { it.toFloat() } }
        ).also { it.surroundingContextProvider={"我想"} }
        "BU".forEach { engine.onKey(KeyInput.CharKey(it)) }
        val original=engine.state.value
        assertTrue(engine.precomputedAdjacentPagesForTest().isNotEmpty())
        engine.freezeCandidates()
        assertTrue(engine.isFlypy14ReadingOrderFrozen)
        assertTrue(jobs.isNotEmpty())
        while(jobs.isNotEmpty()) jobs.remove().run()
        assertEquals(original,engine.state.value)
        engine.clear()
        assertTrue(engine.precomputedAdjacentPagesForTest().isEmpty())
        assertTrue(engine.state.value.candidates.isEmpty())
    }
}
