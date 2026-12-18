package com.typefree.ime.ime

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.DomainHeatTracker
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.NeuralBeamDecoder
import com.typefree.ime.ime.engine.NeuralSentenceScorer
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.rime.NeuralBeamCandidate
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class SemanticAssociationClosedLoopTest {

    private class FakeSentenceRimeClient : RimeSessionClient {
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
            if (keyCode in 'a'.code..'z'.code) {
                buf.append(keyCode.toChar())
                return true
            }
            return false
        }
        override fun processKeyText(keys: String): RimeContextSnapshot = getContext(pageSize)
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            val code = buf.toString()
            if (code.isEmpty()) return RimeContextSnapshot()
            return RimeContextSnapshot(
                preedit = code,
                candidates = listOf(
                    RimeCandidate("去医院检查", "qu yi yuan jian cha", isSentence = true, isFullCoverage = true),
                    RimeCandidate("去一院见察", "qu yi yuan jian cha", isSentence = true, isFullCoverage = true)
                ),
                hasMore = false
            )
        }
        override fun selectCandidate(index: Int): String? = null
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() { buf.clear() }
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "stub"
    }

    // =========================================================================
    // P0-1: Long-sentence semantic tail extraction & sliding-window domain heat
    // =========================================================================

    @Test
    fun p0_1_longSentenceUsesSemanticTailForPredictionAndAvoidsPollutingL2() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = PredictionStore.inMemory()
            val staticPredictor = StaticPredictor()
            val stateFlow = MutableStateFlow(ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true))

            // Direct StaticPredictor multi-char tail backoff: "今天下午去公司开会" -> tail "开会" -> "讨论"
            val staticPreds = staticPredictor.predictWords("今天下午去公司开会", limit = 6)
            assertEquals("讨论", staticPreds.first())
            assertTrue(staticPreds.contains("纪要"))

            // Coordinator anchors on semantic tail ("公司", "开会") without writing 9-char full sentence into L2
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                predictionStore = store,
                staticPredictor = staticPredictor
            )
            coordinator.onWordCommitted("之前")
            coordinator.onWordCommitted("今天下午去公司开会")

            assertEquals("开会", coordinator.lastCommittedWord)
            assertEquals("公司", coordinator.secondLastCommittedWord)
            assertEquals(0, store.totalBigramCount())
            assertEquals("讨论", stateFlow.value.predictionCandidates.first().text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun p0_1_domainHeatTrackerScansSubPhrasesInsideAssembledSentencesWithoutDoubleHeating() {
        val tracker = DomainHeatTracker()

        // Incognito long sentence must not heat any domain
        tracker.recordCommittedWord("今晚一起打王者荣耀排位赛吧", isIncognito = true)
        assertEquals(0, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))

        // Normal long sentence containing 2 gaming words heats gaming domain by +1 (not +2)
        tracker.recordCommittedWord("今晚一起打王者荣耀排位赛吧", isIncognito = false)
        assertEquals(1, tracker.currentHeat(CuratedLexiconCatalog.PACK_ID_GAMING))
    }

    // =========================================================================
    // P0-2: 64-char surrounding context fed into neural reranker & incognito guard
    // =========================================================================

    @Test
    fun p0_2_surroundingContextUpTo64CharsFlowsToNeuralRerankerAndRespectsIncognito() {
        val capturedContexts = mutableListOf<String>()
        val fakeScorer = NeuralSentenceScorer { ctx, cands ->
            capturedContexts.add(ctx)
            FloatArray(cands.size) { if (cands[it] == "去医院检查") -1.0f else -4.0f }
        }

        val longParagraph = "上周五单位组织的年度全面体检报告今天刚出来，昨天医生专门打电话提醒我，这周几项关键体检指标有点异常，建议尽快安排时间复查一下血常规，所以明天早上我打算先请个假，"
        assertTrue(longParagraph.length > CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
        val engine = RimeInputEngine(
            rimeBridge = FakeSentenceRimeClient(),
            initialScheme = InputScheme.RIME_PINYIN,
            neuralSentenceScorer = fakeScorer
        ).apply {
            surroundingContextProvider = { longParagraph }
        }

        engine.onKey(KeyInput.CharKey('q'))
        assertEquals(1, capturedContexts.size)
        assertEquals(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS, capturedContexts[0].length)
        assertEquals(longParagraph.takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS), capturedContexts[0])

        // Incognito mode MUST hard-isolate neural reranking completely (0 neural invocations, ADR-010)
        capturedContexts.clear()
        engine.clear()
        engine.setIncognitoMode(true)
        engine.onKey(KeyInput.CharKey('q'))
        assertEquals(0, capturedContexts.size)

        // Beam decoder also receives precedingContextOverride directly
        var beamCapturedCtx = ""
        val reranker = CandidateContextReranker()
        val beamDecoder = NeuralBeamDecoder { ctx, _ ->
            beamCapturedCtx = ctx
            listOf(NeuralBeamCandidate("去医院检查", -1.2f))
        }
        reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("去一院见察")),
            rimeCandidateMeta = listOf(RimeCandidate("去一院见察", isSentence = true, isFullCoverage = true)),
            prevWord = "请假",
            precedingContextOverride = "医生提醒我明天一定要记得，",
            beamSlotCharLists = listOf("去", "医", "院", "检", "查"),
            neuralBeamDecoder = beamDecoder
        )
        assertEquals("医生提醒我明天一定要记得，", beamCapturedCtx)
    }

    // =========================================================================
    // P0-3: Decayed L2 context scoring, smooth trigram ramp, and prefix boost
    // =========================================================================

    @Test
    fun p0_3_contextRerankerUsesRecencyDecaySmoothTrigramRampAndPrefixBoost() {
        val dayMs = 86_400_000L
        val nowMs = 1_750_000_000_000L
        val store = PredictionStore.inMemory()
        val staticPredictor = StaticPredictor(
            initialCustomBigrams = mapOf("明天" to listOf("开会", "下午"))
        )
        val scorer = CandidateContextReranker.defaultScorer(
            predictionStore = store,
            staticPredictor = staticPredictor,
            nowMsProvider = { nowMs }
        )

        // 1. Stale 90-day-old single trigram (decayed = 0.125 < 0.35) gets 0 boost
        store.recordTrigram("我们", "周末", "加班", nowMs = nowMs - 90L * dayMs)
        val staleScores = scorer.scoreCandidates("我们", "周末", listOf("加班"))
        assertEquals(0, staleScores["加班"] ?: 0)

        // 2. Fresh single trigram gets +26 (not full +42), preventing a single accidental hit from overriding rank 3
        store.recordTrigram("我们", "周末", "露营", nowMs = nowMs)
        val freshOneScores = scorer.scoreCandidates("我们", "周末", listOf("露营"))
        assertEquals(CandidateContextReranker.TRIGRAM_BASE_BOOST, freshOneScores["露营"])

        val reranker = CandidateContextReranker()
        val rank3Protected = reranker.rerank(
            rimeCandidates = listOf(
                FlypyCandidate("看书"),
                FlypyCandidate("逛街"),
                FlypyCandidate("休息"),
                FlypyCandidate("露营")
            ),
            prevPrevWord = "我们",
            prevWord = "周末",
            contextScorer = scorer
        )
        // Rank 3 base = 64; 64 + 26 = 90 < 100, so rank 0 ("看书") stays protected
        assertEquals("看书", rank3Protected[0].candidate.text)

        // Repeated fresh trigram ramps up to MAX_CONTEXT_BOOST (42) and CAN promote from rank 3 (64 + 42 = 106 > 100)
        repeat(7) { store.recordTrigram("我们", "周末", "露营", nowMs = nowMs) }
        val rank3Promoted = reranker.rerank(
            rimeCandidates = listOf(
                FlypyCandidate("看书"),
                FlypyCandidate("逛街"),
                FlypyCandidate("休息"),
                FlypyCandidate("露营")
            ),
            prevPrevWord = "我们",
            prevWord = "周末",
            contextScorer = scorer
        )
        assertEquals("露营", rank3Promoted[0].candidate.text)

        // 3. 3+ char phrase prefix boost: after "明天", "开会讨论" gets prefix boost from "开会" (L1)
        val prefixBoostScores = scorer.scoreCandidates(null, "明天", listOf("开会讨论", "开会"))
        val exactScore = prefixBoostScores["开会"] ?: 0
        val prefixScore = prefixBoostScores["开会讨论"] ?: 0
        assertTrue("Expected prefix boost > 0, got $prefixScore", prefixScore in 1..CandidateContextReranker.MAX_PREFIX_CONTEXT_BOOST)
        assertTrue("Exact match ($exactScore) must strictly outrank prefix match ($prefixScore)", exactScore > prefixScore)
    }

    // =========================================================================
    // P1-4: Smoothed L2/L1 mixing, domain heat, and async neural prediction rerank
    // =========================================================================

    @Test
    fun p1_4_predictionBarDemotesStaleL2AppliesDomainHeatAndRunsAsyncNeuralRerank() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dayMs = 86_400_000L
            val nowMs = 1_750_000_000_000L
            val store = PredictionStore.inMemory()
            val staticPredictor = StaticPredictor()
            val stateFlow = MutableStateFlow(ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true))

            // Stale 90-day-old single bigram (decayed = 0.125 < 0.5) should drop behind top L1 collocations
            store.recordBigram("今天", "陈旧词", nowMs = nowMs - 90L * dayMs)
            // Fresh bigram (decayed = 1.0 >= 0.5) stays ahead of L1
            store.recordBigram("今天", "发版", nowMs = nowMs)

            val pendingTasks = mutableListOf<Runnable>()
            val tracker = DomainHeatTracker().apply {
                recordCommittedWord("王者荣耀", isIncognito = false)
                recordCommittedWord("排位赛", isIncognito = false)
            }
            val customStatic = StaticPredictor(
                initialCustomBigrams = mapOf(
                    "明天" to listOf("开会", "逛街", "丝血反杀", "检查")
                )
            )
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                surroundingTextReader = { "昨天医生说体检指标异常，明天" },
                predictionStore = store,
                staticPredictor = customStatic,
                domainHeatScorer = { tracker.scoreBoostFor(it) },
                neuralSentenceScorer = NeuralSentenceScorer { ctx, cands ->
                    // In hospital context, "检查" scores highest
                    FloatArray(cands.size) { i ->
                        when {
                            ctx.contains("医生") && cands[i] == "检查" -> -0.5f
                            cands[i] == "开会" -> -3.5f
                            else -> -4.0f
                        }
                    }
                },
                neuralAsyncDispatcher = { task -> pendingTasks.add(task) },
                nowMsProvider = { nowMs }
            )

            // 1. Verify stale L2 demotion vs fresh L2 priority
            val mergedToday = coordinator.mergePredictions("今天", limit = 6, nowMs = nowMs).map { it.text }
            assertEquals("发版", mergedToday.first())
            val staleIdx = mergedToday.indexOf("陈旧词")
            assertTrue("Stale L2 should not hijack slot #0", staleIdx == -1 || staleIdx > 1)

            // 2. Verify synchronous domain-heat lift within L1 before async neural finishes
            coordinator.onWordCommitted("明天")
            val syncPreds = stateFlow.value.predictionCandidates.map { it.text }
            assertTrue("Domain-heated L1 item should rise near top", syncPreds.indexOf("丝血反杀") <= 1)
            assertEquals(1, pendingTasks.size)

            // 3. Execute queued async neural rerank -> hospital context pushes "检查" to #0
            pendingTasks.removeAt(0).run()
            assertEquals("检查", stateFlow.value.predictionCandidates.first().text)

            // 4. Stale async task after user starts typing must be dropped by generation guard
            coordinator.onWordCommitted("明天")
            assertEquals(1, pendingTasks.size)
            coordinator.onComposingStarted()
            pendingTasks.removeAt(0).run()
            assertTrue(stateFlow.value.predictionCandidates.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // P1-5: Backspace negative-feedback undo & PredictionStore capacity pruning
    // =========================================================================

    @Test
    fun p1_5_backspaceUndoRollsBackMistakenLearningAndStorePrunesOverCapacity() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val clock = AtomicLong(1_750_000_000_000L)
            val store = PredictionStore.inMemory(maxBigrams = 10, maxTrigrams = 10)
            val stateFlow = MutableStateFlow(ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true))
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                predictionStore = store,
                staticPredictor = StaticPredictor(),
                nowMsProvider = { clock.get() }
            )

            // Commit "今天" -> "误选" (2 chars)
            coordinator.onWordCommitted("今天")
            coordinator.onWordCommitted("误选")
            assertEquals(1, store.getBigramCount("今天", "误选"))

            // Composing-buffer backspace (deletedChars = 0) must NOT roll back learning
            coordinator.onBackspacePressed(deletedChars = 0)
            assertEquals(1, store.getBigramCount("今天", "误选"))

            // Re-commit "今天" -> "误选" -> "错词" and delete through "错词" (2 backspaces within 5s)
            coordinator.onWordCommitted("今天")
            coordinator.onWordCommitted("误选")
            coordinator.onWordCommitted("错词")
            assertEquals(2, store.getBigramCount("今天", "误选"))
            assertEquals(1, store.getBigramCount("误选", "错词"))
            assertEquals(1, store.getTrigramCount("今天", "误选", "错词"))

            clock.addAndGet(500L)
            coordinator.onBackspacePressed(deletedChars = 1)
            assertEquals(1, store.getBigramCount("误选", "错词")) // Only 1 of 2 chars deleted so far
            clock.addAndGet(300L)
            coordinator.onBackspacePressed(deletedChars = 1)
            // Full word deleted -> both newly learned bigram & trigram rolled back!
            assertEquals(0, store.getBigramCount("误选", "错词"))
            assertEquals(0, store.getTrigramCount("今天", "误选", "错词"))

            // Session avoidance prevents just-reverted transition from popping back immediately
            store.recordBigram("误选", "错词", nowMs = clock.get())
            val predsAfterRevert = coordinator.mergePredictions("误选", limit = 5).map { it.text }
            assertFalse("Recently reverted transition should be suppressed in session", predsAfterRevert.contains("错词"))

            // Capacity pruning: insert 12 distinct bigrams into maxBigrams=10 store
            val pruneStore = PredictionStore.inMemory(maxBigrams = 10, maxTrigrams = 10)
            val baseNow = 1_750_000_000_000L
            val dayMs = 86_400_000L
            // 1 hot frequent bigram that MUST survive pruning
            repeat(5) { pruneStore.recordBigram("核心", "高频词", nowMs = baseNow) }
            // 10 stale/cold one-off bigrams (triggers prune when total > 10)
            for (i in 1..10) {
                pruneStore.recordBigram("冷门$i", "旧词$i", nowMs = baseNow - (100L - i) * dayMs)
            }
            assertTrue(
                "Store should prune below maxBigrams=10, actual=${pruneStore.totalBigramCount()}",
                pruneStore.totalBigramCount() <= 10
            )
            assertEquals("Hot frequent bigram must survive pruning", 5, pruneStore.getBigramCount("核心", "高频词"))
            assertEquals("Oldest lowest-decayed bigram should be evicted", 0, pruneStore.getBigramCount("冷门1", "旧词1"))
        } finally {
            scope.cancel()
        }
    }
}
