package com.typefree.ime.ime

import com.typefree.core.ime.lexicon.*
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.rime.*
import java.nio.file.Files
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test

/** Black-box acceptance cases through the same key, selection and dictionary interfaces as the IME. */
class Flypy14P01AcceptanceTest {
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
        override fun getContext(maxCandidates: Int): RimeContextSnapshot = snapshotProvider()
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


    private class Fixture(val raw: String = "BU", val options: List<RimeCandidate> = listOf(
        RimeCandidate("不", "bu", isFullCoverage = true),
        RimeCandidate("你", "ni", isFullCoverage = true),
        RimeCandidate("比", "bi", isFullCoverage = true)
    )) {
        val client = FakeRimeClient { RimeContextSnapshot(preedit = raw, rawInput = raw, candidates = options) }
        val queue = LinkedBlockingQueue<Runnable>()
        var context = "我想见"
        var calls = 0
        var answers: (List<String>) -> FloatArray = { words ->
            FloatArray(words.size) { if (words[it] == "你") -0.1f else -15f }
        }
        val engine = RimeInputEngine(
            rimeBridge = client, initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, texts -> calls++; answers(texts) },
            neuralAsyncDispatcher = { queue.add(it) }
        ).also { it.surroundingContextProvider = { context } }
        fun type() = raw.forEach { engine.onKey(KeyInput.CharKey(it)) }
        fun drain() { while (true) (queue.poll() ?: return).run() }
        fun texts() = engine.state.value.candidates.map { it.text }
    }

    @Test fun prefixReorderAndCommitUseTheSameIndex() {
        for (space in listOf(false, true)) {
            val f = Fixture()
            f.type()
            assertEquals("不", f.texts().first())
            assertEquals(0, f.calls)
            f.drain()
            assertEquals("你", f.texts().first())
            val committed = if (space) f.engine.onKey(KeyInput.Space) else f.engine.select(0)
            assertEquals("你", (committed as EngineResult.Commit).text)
            assertEquals(1, f.client.lastSelectedIndex)
        }
    }

    @Test fun runningInferenceCannotPublishAcrossFreezeOrClear() {
        for (clear in listOf(false, true)) {
            val f = Fixture()
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val answer = f.answers
            f.answers = { started.countDown(); check(resume.await(5, TimeUnit.SECONDS)); answer(it) }
            f.type()
            val worker = Thread { f.drain() }.also { it.start() }
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                if (clear) f.engine.clear() else f.engine.freezeCandidates()
                assertTrue(worker.isAlive)
            } finally {
                resume.countDown()
                worker.join(2000)
            }
            assertFalse(worker.isAlive)
            if (clear) assertTrue(f.texts().isEmpty()) else assertEquals("不", f.texts().first())
        }
    }

    @Test fun ignoreInvalidOrUnrequestedScores() {
        for (mode in 0..7) {
            val f = Fixture()
            when (mode) {
                0 -> f.engine.setIncognitoMode(true)
                1 -> f.engine.setFixedCandidateOrder(true)
                2 -> f.context = ""
                3 -> f.engine.allowPersonalization = { false }
                4 -> f.engine.neuralAvailable = { false }
                5 -> f.answers = { floatArrayOf(-1f) }
                6 -> f.answers = { FloatArray(it.size) { Float.NaN } }
                7 -> f.answers = { error("model unavailable") }
            }
            f.type()
            val before = f.texts()
            f.drain()
            assertEquals("mode=$mode", before, f.texts())
            if (mode < 5) assertEquals("mode=$mode", 0, f.calls)
        }
    }

    @Test fun realManifestPersonalWordOutsideFirstPageSupportsRemovalAndCommit() {
        val dir = Files.createTempDirectory("p01-dict").toFile()
        val index = Flypy14PersonalLexicon.shared
        try {
            val manager = UserRimeLexiconManager(dir)
            val entry = manager.saveLexicon("合成测试", UserLexiconSource.CONTACTS,
                listOf(LexiconWordEntry("单明", "shan ming")), fixedId = "contacts")
            index.refreshFromSharedDirSync(dir)
            val code = "UJmJ"
            assertEquals(listOf("单明"), index.lookup(code))
            assertTrue(index.lookup("iJmJ").isEmpty())
            fun make() = Fixture(code, listOf(RimeCandidate("山明", "shan ming", isFullCoverage = true)))
            val f = make()
            f.type()
            f.drain()
            val slot = f.texts().indexOf("单明")
            assertTrue("rank=$slot", slot in 0..4)
            assertEquals("单明", (f.engine.select(slot) as EngineResult.Commit).text)
            assertEquals(-1, f.client.lastSelectedIndex)
            for (mode in 0..2) {
                val other = make()
                when (mode) {
                    0 -> other.engine.setIncognitoMode(true)
                    1 -> other.engine.setFixedCandidateOrder(true)
                    else -> other.engine.allowPersonalization = { false }
                }
                other.type()
                other.drain()
                assertFalse("mode=$mode", "单明" in other.texts())
            }
            manager.setEnabled(entry.id, false)
            index.refreshFromSharedDirSync(dir)
            assertTrue(index.lookup(code).isEmpty())
            manager.setEnabled(entry.id, true)
            index.refreshFromSharedDirSync(dir)
            assertTrue(index.lookup(code).isNotEmpty())
            manager.deleteLexicon(entry.id)
            index.refreshFromSharedDirSync(dir)
            assertTrue(index.lookup(code).isEmpty())
        } finally {
            index.clear()
            dir.deleteRecursively()
        }
    }

    @Test fun legalCrossReadingRespectsCoverageAndExactKeys() {
        val options = listOf(
            RimeCandidate("不住", "bu zhu", isFullCoverage = true),
            RimeCandidate("你住", "ni zhu", isFullCoverage = true),
            RimeCandidate("比值", "bi zhi", isFullCoverage = false),
            RimeCandidate("你好", "ni hao", isFullCoverage = true)
        )
        for (code in listOf("BUCU", "bUCU", "buvu")) {
            val f = Fixture(code, options)
            val scored = mutableSetOf<String>()
            f.answers = { words ->
                scored.addAll(words)
                FloatArray(words.size) { if (words[it] == "不住") -20f else -0.1f }
            }
            f.type()
            f.drain()
            assertFalse("比值" in scored)
            assertFalse("你好" in scored)
            if (code == "BUCU") {
                assertEquals("你住", f.texts().first())
                assertEquals("你住", (f.engine.select(0) as EngineResult.Commit).text)
                assertEquals(1, f.client.lastSelectedIndex)
            } else {
                assertFalse("你住" in scored)
                assertEquals("不住", f.texts().first())
            }
        }
    }

    @Test fun oldModelOrDifferentEditorCannotChangeResults() {
        // Default validateContextOnWorker = false relies on explicit onContextChanged() invalidation
        // (avoiding off-main-thread Binder IPC) plus model version guards.
        for (change in 0..1) {
            val f = Fixture()
            assertFalse(f.engine.validateContextOnWorker)
            var version = 2L
            f.engine.neuralModelVersion = { version }
            val answer = f.answers
            f.answers = {
                when (change) {
                    0 -> version += 2
                    1 -> f.engine.onContextChanged()
                }
                answer(it)
            }
            f.type()
            f.drain()
            assertEquals(1, f.calls)
            assertEquals("不", f.texts().first())
        }

        // Opt-in validateContextOnWorker = true also rejects silent context mutation on worker.
        val optIn = Fixture()
        optIn.engine.validateContextOnWorker = true
        val answer = optIn.answers
        optIn.answers = {
            optIn.context = "我们"
            answer(it)
        }
        optIn.type()
        optIn.drain()
        assertEquals(1, optIn.calls)
        assertEquals("不", optIn.texts().first())
    }

    @Test fun exactLongPickOutsidePageIsRecalledAndCanBeUnlearned() {
        val code = "BUCUDETETDTElE"
        val word = "你住的也太远了"
        val opts = listOf(RimeCandidate("不住的也太远了", "bu zhu de ye tai yuan le", isFullCoverage = true))
        val history = SelectionHistory()
        repeat(6) {
            val original = Fixture(code, opts + RimeCandidate(word, "ni zhu de ye tai yuan le", isFullCoverage = true))
            original.engine.selectionHistory = history
            original.type()
            val index = original.texts().indexOf(word)
            assertTrue(index >= 0)
            assertEquals(word, (original.engine.select(index) as EngineResult.Commit).text)
        }
        val recalled = Fixture(code, opts)
        recalled.engine.selectionHistory = history
        recalled.type()
        assertTrue(recalled.texts().indexOf(word) in 0..4)
        assertEquals(word, (recalled.engine.select(recalled.texts().indexOf(word)) as EngineResult.Commit).text)
        assertEquals(-1, recalled.client.lastSelectedIndex)
        history.clear()
        recalled.type()
        assertFalse(word in recalled.texts())
    }

    @Test fun contextLearningUndoAndReopen() {
        val dir = Files.createTempDirectory("p01-history").toFile()
        var now = 1700000000000L
        val key = "RIME_DOUBLE_PINYIN_FLYPY_14:BUCUDETETDTElE"
        val a = "你住的也太远了"
        val b = "你住得也太远了"
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        fun open() = SelectionHistory.open(dir, scope) { now }
        fun flush() = kotlinx.coroutines.runBlocking {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
        }
        try {
            val h = open()
            repeat(4) { h.record(key, a, 5, "前文甲乙"); h.record(key, b, 7, "前文丙丁") }
            flush()
            assertFalse(dir.listFiles()!!.any { it.readText().contains("甲乙") })
            val restored = open()
            assertEquals(a, restored.best(key, "甲乙")?.word)
            assertEquals(b, restored.best(key, "丙丁")?.word)
            assertNull(restored.best("OTHER:BUCUDETETDTElE", "甲乙"))
            restored.clear()
            restored.record(key, a, 7)
            restored.deleted("远了")
            assertEquals(a, restored.best(key)?.word)
            restored.deleted("你住的也太")
            assertNull(restored.best(key))
            restored.record(key, a, 7)
            now += 6000
            restored.deleted(a)
            assertEquals(a, restored.best(key)?.word)
            restored.record(key, b, 9, "丙丁")
            restored.cancelUndo()
            restored.deleted(b)
            assertEquals(b, restored.best(key, "丙丁")?.word)
            now += 365L * 86400000L
            assertNull(restored.best(key))
            restored.clear()
            flush()
            assertNull(open().best(key))
        } finally {
            flush()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun onlyLastRequestRunsAfterRapidTypingAndQueueRejection() {
        val queue = ArrayList<Runnable>()
        val coordinator = NeuralRefinementCoordinator()
        val ran = ArrayList<Long>()
        repeat(500) {
            val id = coordinator.nextGeneration()
            coordinator.schedule(id, { queue.add(it) }) { ran.add(id) }
        }
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertEquals(listOf(500L), ran)
        coordinator.schedule(coordinator.nextGeneration(), { throw RejectedExecutionException() }) { fail() }
        coordinator.schedule(coordinator.nextGeneration(), { queue.add(it) }) { ran.add(502L) }
        queue.single().run()
        assertEquals(listOf(500L, 502L), ran)
    }

    @Test fun singleCharacterTimesOutInQueueAndAfterScoring() {
        for (inQueue in listOf(true, false)) {
            val f = Fixture()
            val answer = f.answers
            if (!inQueue) f.answers = { Thread.sleep(225); answer(it) }
            f.type()
            if (inQueue) Thread.sleep(225)
            f.drain()
            assertEquals(if (inQueue) 0 else 1, f.calls)
            assertEquals("不", f.texts().first())
        }
    }

    @Test fun partialNativeCandidateIsNotLearnedAsAFullWord() {
        val f = Fixture("BUCU", listOf(RimeCandidate("你住", "ni zhu", isFullCoverage = false)))
        val history = SelectionHistory()
        f.engine.selectionHistory = history
        f.type()
        f.engine.select(0)
        assertTrue(history.snapshot().isEmpty())
    }

    @Test fun gboardAndContactsDeduplicateAndStaleRefreshCannotRestoreDisabledDictionary() {
        val dir = Files.createTempDirectory("p01-sources").toFile()
        val jobs = mutableListOf<Runnable>()
        val idx = Flypy14PersonalLexicon(backgroundExecutor = Executor { jobs.add(it) })
        try {
            val manager = UserRimeLexiconManager(dir)
            val entry = LexiconWordEntry("单明", "shan ming")
            manager.saveLexicon("姓名", UserLexiconSource.CONTACTS, listOf(entry), fixedId = "contacts")
            val custom = manager.saveLexicon("测试", UserLexiconSource.GBOARD, listOf(
                entry, LexiconWordEntry("山鸣", "shan ming"), LexiconWordEntry("abc", "shan ming")))
            manager.saveLexicon("通用", UserLexiconSource.CURATED_PACK, listOf(LexiconWordEntry("山明", "shan ming")))
            idx.scheduleRefresh(dir)
            assertTrue(idx.lookup("UJmJ").isEmpty())
            jobs.removeAt(0).run()
            assertEquals(setOf("单明", "山鸣"), idx.lookup("UJmJ").toSet())
            assertEquals(2, idx.lookup("UJ'mJ").size)
            assertEquals(1, idx.lookup("UJmJ", 1).size)
            assertTrue(idx.lookup("U'JmJ").isEmpty())
            idx.scheduleRefresh(dir)
            manager.setEnabled(custom.id, false)
            idx.refreshFromSharedDirSync(dir)
            jobs.removeAt(0).run()
            assertEquals(listOf("单明"), idx.lookup("UJmJ"))
            idx.scheduleRefresh(dir)
            idx.clear()
            jobs.removeAt(0).run()
            assertTrue(idx.lookup("UJmJ").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun mergedResultsKeepLocalChoicesAndPartialNativeIndex() {
        val meta = listOf(RimeCandidate("我喜欢", "wo xi huan", true, true)) +
            listOf("我", "握", "窝", "卧", "蜗", "沃", "喔", "我喜").map { RimeCandidate(it, "", false, false) }
        fun entry(text: String, index: Int = -1) = CandidateContextReranker.IndexedCandidate(
            com.typefree.ime.ime.flypy.FlypyCandidate(text, ""), index)
        val native = meta.mapIndexed { n, item -> entry(item.text, n) }
        val anchor = listOf("我喜欢", "我稀罕", "我西环", "我习惯")
        val local = anchor.map { entry(it) } + native
        val neural = listOf(entry("我喜欢"), entry("我细看"), entry("我喜"), entry("你")) + native
        val merged = Flypy14CandidateFusion.merge(native, local, neural, meta, 3, true,
            contextReranker = CandidateContextReranker())
        val page = merged.map { it.candidate.text }
        assertEquals(page.distinct(), page)
        assertTrue(page.take(10).containsAll(anchor))
        assertTrue(page.take(6).any { it.length == 1 })
        assertFalse("你" in page)
        assertEquals(0, merged[page.indexOf("我喜欢")].originalRimeIndex)
        assertEquals(8, merged[page.indexOf("我喜")].originalRimeIndex)
    }
}
