package com.typefree.ime.ime

import com.typefree.ime.ime.engine.*
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeCandidate
import com.typefree.ime.data.InputScheme
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Independent P2 acceptance. No device dictionary, remote model or editor is required. */
class Flypy14P2AcceptanceTest {
    private class FakeRimeClient : RimeSessionClient {
        var snapshot = RimeContextSnapshot()
        var failures = 0
        var deployments = 0
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = false
        override var wordCount: Int = 42_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean {
            deployments++
            if (failures > 0) { failures--; isDeployed = false; return false }
            if (schemaId.isNotBlank()) activeSchemaId = schemaId
            isDeployed = true
            return true
        }
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = true
        override fun processKeyText(keys: String): RimeContextSnapshot = RimeContextSnapshot()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot = snapshot
        override fun selectCandidate(index: Int): String? = null
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-fake"
    }

    private fun buildValidGramPayload(size: Int = 4096, fill: Byte = 0x33): ByteArray {
        require(size >= 64)
        val out = ByteArray(size) { i -> ((fill.toInt() + i) and 0x7F).toByte() }
        val magic = "Rime::Grammar/1.0\u0000".toByteArray(Charsets.US_ASCII)
        magic.copyInto(out)
        return out
    }


    private val schema = "double_pinyin_flypy_14"
    private val id = GrammarModelPolicy.MODEL_ID_BGC_COMPACT

    private fun checkGrammar(body: suspend (RimeDataManager, FakeRimeClient) -> Unit) {
        val root = Files.createTempDirectory("p2-profile").toFile()
        try {
            val client = FakeRimeClient()
            val shared = File(root, "shared").apply { mkdirs() }
            val user = File(root, "user").apply { mkdirs() }
            val manager = RimeDataManager(shared, user, client)
            File(shared, "$id.gram").writeBytes(buildValidGramPayload())
            manager.syncGrammarPatches(id)
            runBlocking { body(manager, client) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun patch(dm: RimeDataManager, name: String = schema) =
        File(dm.sharedDir, "$name.custom.yaml")

    @Test fun isolatedModesAndFreshManager() = checkGrammar { dm, client ->
        client.activeSchemaId = "t9"
        val gram = File(dm.sharedDir, "$id.gram")
        val bytes = gram.readBytes()
        val standard = patch(dm).readText()
        val others = (GrammarModelPolicy.TARGET_SCHEMAS - schema).associateWith { patch(dm, it).readText() }
        assertEquals(Flypy14GrammarMode.STANDARD, dm.flypy14GrammarMode.value)
        assertEquals(GrammarModelPolicy.buildPatchYaml(schema, id), standard)
        assertTrue(standard.contains("weak_collocation_penalty: -20"))
        assertTrue(standard.contains("translator/max_homophones: 8"))
        for (mode in listOf(Flypy14GrammarMode.LIGHT, Flypy14GrammarMode.OFF, Flypy14GrammarMode.STANDARD)) {
            assertTrue(dm.setFlypy14GrammarMode(mode) is RimeDeploymentState.Ready)
            assertEquals("t9", client.activeSchemaId)
            assertEquals(mode, dm.flypy14GrammarMode.value)
            val restored = RimeDataManager(dm.sharedDir, dm.userDir, client)
            assertEquals(mode, restored.flypy14GrammarMode.value)
            restored.syncGrammarPatches(id)
            assertArrayEquals(bytes, gram.readBytes())
            for ((name, value) in others) assertEquals(value, patch(dm, name).readText())
            when (mode) {
                Flypy14GrammarMode.LIGHT -> {
                    assertNotEquals(standard, patch(dm).readText())
                    assertTrue(patch(dm).readText().contains(id))
                }
                Flypy14GrammarMode.OFF -> assertFalse(patch(dm).exists())
                Flypy14GrammarMode.STANDARD -> assertEquals(standard, patch(dm).readText())
            }
        }
    }

    @Test fun failedDeploymentDoesNotChangeModeOrPersistBrokenPatch() = checkGrammar { dm, client ->
        val before = patch(dm).readText()
        client.failures = 1
        val result = runCatching { dm.setFlypy14GrammarMode(Flypy14GrammarMode.OFF) }
        assertFalse(result.getOrNull() is RimeDeploymentState.Ready)
        assertEquals(before, patch(dm).readText())
        assertEquals(Flypy14GrammarMode.STANDARD, dm.flypy14GrammarMode.value)
        assertEquals(Flypy14GrammarMode.STANDARD,
            RimeDataManager(dm.sharedDir, dm.userDir, client).flypy14GrammarMode.value)
        assertTrue(dm.setFlypy14GrammarMode(Flypy14GrammarMode.LIGHT) is RimeDeploymentState.Ready)
    }

    @Test fun disabledSurvivesModelReplacementAndMissingModel() = checkGrammar { dm, client ->
        dm.setFlypy14GrammarMode(Flypy14GrammarMode.OFF)
        File(dm.sharedDir, "$id.gram").delete()
        dm.syncGrammarPatches(null)
        for (name in GrammarModelPolicy.TARGET_SCHEMAS) assertFalse(patch(dm, name).exists())
        val next = GrammarModelPolicy.MODEL_ID_BGW_COMPACT
        File(dm.sharedDir, "$next.gram").writeBytes(buildValidGramPayload())
        val fresh = RimeDataManager(dm.sharedDir, dm.userDir, client)
        fresh.syncGrammarPatches(next)
        assertFalse(patch(fresh).exists())
        assertTrue(patch(fresh, "t9").readText().contains(next))
        fresh.setFlypy14GrammarMode(Flypy14GrammarMode.STANDARD)
        assertTrue(patch(fresh).readText().contains(next))
    }

    @Test fun adaptiveTimingBoundedFastAndSlowPaths() {
        var t = 1000L
        val policy = Flypy14AdaptiveInference(clock = Flypy14AdaptiveClock { t })
        policy.recordKeystroke()
        assertFalse(policy.decide(6).shouldCoalesce)
        t += 50
        policy.recordKeystroke()
        policy.recordInferenceLatency(60)
        assertFalse(policy.decide(1).shouldCoalesce)
        assertFalse(policy.decide(2).shouldCoalesce)
        assertFalse(policy.decide(7, fromKeystroke = false).shouldCoalesce)
        assertTrue(policy.decide(3).coalesceDelayMs in 51..120)
        assertTrue(policy.decide(9).coalesceDelayMs in 51..100)
        t += 400
        policy.recordKeystroke()
        assertFalse(policy.decide(7).shouldCoalesce)
        repeat(8) { policy.recordInferenceLatency(5) }
        t += 45
        policy.recordKeystroke()
        assertEquals(5L, policy.averageInferenceLatencyMs())
        assertFalse(policy.decide(7).shouldCoalesce)
        policy.resetAll()
        assertEquals(0, policy.latencySampleCount())
        assertFalse(policy.decide(7).shouldCoalesce)
    }

    @Test fun exactScoringCacheIsScopedToOneQueryContextAndPreservesOrder() {
        val calls = mutableListOf<List<String>>()
        var active = true
        val score = object : NeuralSentenceScorer {
            override fun scoreSentences(precedingContext: String, sentences: List<String>) =
                FloatArray(sentences.size) { -99f }
            override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray {
                calls.add(sentences)
                return FloatArray(sentences.size) { -(precedingContext.length + sentences[it].length).toFloat() }
            }
        }
        val cache = Flypy14ScopedExactScoreCache(score) { active }
        val words = listOf("下班", "开会了", "下班")
        assertArrayEquals(floatArrayOf(-4f,-5f,-4f),cache.scoreSentencesExact("今天", words),0f)
        assertEquals(listOf("下班","开会了"), calls.single())
        assertArrayEquals(floatArrayOf(-5f,-6f),cache.scoreSentencesExact("今天", listOf("开会了","可以出发")),0f)
        assertEquals(listOf("可以出发"), calls.last())
        assertEquals(-99f, cache.scoreSentences("今天", words)[0], 0f)
        assertEquals(-3f, cache.scoreSentencesExact("明", words)[0], 0f)
        assertEquals(3, calls.size)
        active = false
        assertTrue(cache.scoreSentencesExact("今天", words).isEmpty())
        assertEquals(3, calls.size)
        Flypy14ScopedExactScoreCache(score).scoreSentencesExact("今天", words)
        assertEquals(4, calls.size)
    }

    @Test fun invalidScoresDoNotPoisonSubsequentCalls() {
        var calls = 0
        val cache = Flypy14ScopedExactScoreCache(NeuralSentenceScorer { _, _ ->
            when (++calls) {
                1 -> floatArrayOf()
                2 -> floatArrayOf(Float.NaN)
                else -> floatArrayOf(-1f)
            }
        })
        val words = listOf("天气")
        assertTrue(cache.scoreSentencesExact("", words).isEmpty())
        assertFalse(cache.scoreSentencesExact("", words).singleOrNull()?.isFinite() == true)
        repeat(2) { assertEquals(-1f, cache.scoreSentencesExact("", words).single(), 0f) }
        assertEquals(3, calls)
    }

    @Test fun timersAreSupersededSpacePromotesAndOldCallbacksCannotStealNewRequest() {
        val c = NeuralRefinementCoordinator()
        val timers = mutableListOf<Runnable>()
        val ran = mutableListOf<Int>()
        val clock = Flypy14AdaptiveScheduler { _, action ->
            timers.add(action)
            Flypy14ScheduledTask { /* deliberately fire cancelled callbacks later */ }
        }
        val direct: (Runnable) -> Unit = { it.run() }
        repeat(100) { n -> c.schedule(c.nextGeneration(), direct, 60, clock) { ran.add(n) } }
        assertTrue(c.hasDelayedPending())
        assertTrue(ran.isEmpty())
        c.awaitCurrentIfPending(45)
        assertEquals(listOf(99), ran)
        timers.forEach { it.run() }
        assertEquals(listOf(99), ran)
        val stale = c.nextGeneration()
        c.schedule(stale, direct, 60, clock) { fail() }
        c.invalidate()
        c.schedule(c.nextGeneration(), direct, 60, clock) { ran.add(100) }
        c.schedule(stale, direct, 60, clock) { fail() }
        timers.reversed().forEach { it.run() }
        assertEquals(listOf(99, 100), ran)
        assertFalse(c.hasDelayedPending())
        c.schedule(c.nextGeneration(), direct, 50, Flypy14AdaptiveScheduler { _, _ ->
            throw java.util.concurrent.RejectedExecutionException()
        }) { ran.add(101) }
        assertEquals(101, ran.last())
    }

    @Test fun timingPolicyEliminatesRedundantMidSentenceWorkOnlyWhenUseful() {
        fun simulate(interval: Long, cost: Long): List<Int> {
            var now = 0L
            val p = Flypy14AdaptiveInference(clock = Flypy14AdaptiveClock { now })
            p.recordInferenceLatency(cost)
            val c = NeuralRefinementCoordinator()
            val calls = mutableListOf<Int>()
            var timer: Runnable? = null
            var deadline = Long.MAX_VALUE
            val scheduler = Flypy14AdaptiveScheduler { delay, action ->
                timer = action
                deadline = now + delay
                Flypy14ScheduledTask { if (timer === action) timer = null }
            }
            for (n in 1..20) {
                now += interval
                if (now >= deadline) timer?.run()
                p.recordKeystroke()
                val gen = c.nextGeneration()
                if (n >= 6 && n % 2 == 0) {
                    val delay = p.decide(n/2).coalesceDelayMs
                    c.schedule(gen, { it.run() }, delay, scheduler) { calls.add(n) }
                }
            }
            timer?.run()
            return calls
        }
        assertEquals(listOf(20), simulate(50, 60))
        assertEquals((6..20 step 2).toList(), simulate(50, 5))
        assertEquals((6..20 step 2).toList(), simulate(200, 60))
        var now = 0L
        val policy = Flypy14AdaptiveInference(clock = Flypy14AdaptiveClock { now })
        policy.recordInferenceLatency(80)
        policy.recordKeystroke()
        now += 130
        policy.recordKeystroke()
        assertFalse(policy.decide(7).shouldCoalesce)
    }

    @Test fun productionKeyPathDefersOnlyDuringBurstAndSpacePromotesCurrentRequest() {
        var now = 0L
        val client = FakeRimeClient()
        val timers = ArrayList<Runnable>()
        var calls = 0
        val engine = RimeInputEngine(
            rimeBridge = client, initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                calls++
                FloatArray(words.size) { if (words[it].startsWith("你")) -1f else -7f }
            }, neuralAsyncDispatcher = { it.run() }
        )
        engine.flypy14AdaptiveInference = Flypy14AdaptiveInference(clock = Flypy14AdaptiveClock { now })
        engine.flypy14AdaptiveSchedulerOverride = Flypy14AdaptiveScheduler { _, task ->
            timers.add(task)
            Flypy14ScheduledTask { }
        }
        fun enter() {
            for ((n,ch) in "BUCUDETE".withIndex()) {
                now += 40
                val length = (n + 1) / 2
                client.snapshot = if (n !in listOf(5, 7)) RimeContextSnapshot() else
                    RimeContextSnapshot(candidates = listOf(
                        RimeCandidate("不住的也".take(length), "", true, true),
                        RimeCandidate("你住的也".take(length), "", true, true)
                    ))
                engine.onKey(KeyInput.CharKey(ch))
            }
        }
        enter()
        assertEquals(0, calls)
        assertEquals(2, timers.size)
        assertEquals("不住的也", engine.state.value.candidates.first().text)
        timers.first().run()
        assertEquals(0, calls)
        assertEquals("你住的也", (engine.onKey(KeyInput.Space) as EngineResult.Commit).text)
        assertEquals(1, calls)
        timers.last().run()
        assertEquals(1, calls)
        engine.flypy14AdaptiveInference.resetAll()
        enter()
        engine.freezeCandidates()
        timers.last().run()
        assertEquals(1, calls)
        assertEquals("不住的也", engine.state.value.candidates.first().text)
        engine.clear()
        enter()
        timers.last().run()
        assertEquals(2, calls)
        assertEquals("你住的也", engine.flush())
    }

    @Test fun rollbackRestoresWorkingRuntimeAndReportsDoubleFailure() = checkGrammar { dm, client ->
        client.activeSchemaId = "rime_ice"
        assertTrue(dm.setFlypy14GrammarMode(Flypy14GrammarMode.LIGHT) is RimeDeploymentState.Ready)
        val prev = patch(dm).readText()
        val count = client.deployments
        client.failures = 1
        assertTrue(dm.setFlypy14GrammarMode(Flypy14GrammarMode.OFF) is RimeDeploymentState.Error)
        assertEquals(count + 2, client.deployments)
        assertTrue(client.isDeployed)
        assertEquals("rime_ice", client.activeSchemaId)
        assertEquals(Flypy14GrammarMode.LIGHT, dm.flypy14GrammarMode.value)
        assertTrue(dm.deploymentState.value is RimeDeploymentState.Ready)
        assertEquals(prev, patch(dm).readText())
        client.failures = 2
        assertTrue(dm.setFlypy14GrammarMode(Flypy14GrammarMode.STANDARD) is RimeDeploymentState.Error)
        assertTrue(dm.deploymentState.value is RimeDeploymentState.Error)
        assertFalse(client.isDeployed)
        assertEquals(prev, patch(dm).readText())
        assertEquals(Flypy14GrammarMode.LIGHT, dm.flypy14GrammarMode.value)
    }
}
