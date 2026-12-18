package com.typefree.ime.localai

import android.content.ComponentCallbacks2
import com.typefree.core.offline.OfflineModelCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SlmBatchScoringContractTest {

    private class FakeScoreableSlmEngine(
        override val isAvailable: Boolean = true,
        initialModelId: String? = OfflineModelCatalog.ID_SLM_CORE_0_8B,
        var scoreHandler: (prefix: String, candidates: Array<String>, timeoutMs: Int, requestId: Long) -> FloatArray =
            { _, candidates, _, _ -> FloatArray(candidates.size) { idx -> -1.0f - idx * 0.25f } },
        var generateHandler: (requestId: Long, request: GenRequest, cancelled: AtomicBoolean, onTokenBatch: (String, Int) -> Unit) -> Result<LocalSlmRuntimeResult> =
            { _, _, _, onTokenBatch ->
                onTokenBatch("测", 1)
                onTokenBatch("试", 1)
                Result.success(LocalSlmRuntimeResult(text = "测试", ttftMs = 10L, totalMs = 20L, totalTokens = 2))
            }
    ) : LocalSlmEngine {

        @Volatile
        override var loadedModelId: String? = initialModelId

        val unloadCount = AtomicInteger(0)
        val unloadLatchRef = AtomicReference<CountDownLatch?>(null)
        val generateCallCount = AtomicInteger(0)
        val scoreCallCount = AtomicInteger(0)
        val cancelledScoreRequests = CopyOnWriteArrayList<Long>()
        val cancelLatchRef = AtomicReference<CountDownLatch?>(null)
        val lastPrefix = AtomicReference<String?>(null)
        val lastCandidates = AtomicReference<List<String>?>(null)

        override fun loadModel(modelId: String, modelDirPath: String): Result<Unit> {
            loadedModelId = modelId
            return Result.success(Unit)
        }

        override fun unload() {
            loadedModelId = null
            unloadCount.incrementAndGet()
            unloadLatchRef.get()?.countDown()
        }

        override fun clearSessionState() = Unit

        override fun probe(modelId: String, modelDirPath: String): Result<Unit> {
            loadedModelId = modelId
            return Result.success(Unit)
        }

        override fun generate(
            requestId: Long,
            request: GenRequest,
            cancelled: AtomicBoolean,
            onTokenBatch: (chunk: String, tokenCount: Int) -> Unit
        ): Result<LocalSlmRuntimeResult> {
            generateCallCount.incrementAndGet()
            return generateHandler(requestId, request, cancelled, onTokenBatch)
        }

        override fun scoreCandidatesBatch(
            prefixContext: String,
            candidates: Array<String>,
            timeoutMs: Int,
            requestId: Long
        ): FloatArray {
            scoreCallCount.incrementAndGet()
            lastPrefix.set(prefixContext)
            lastCandidates.set(candidates.toList())
            return scoreHandler(prefixContext, candidates, timeoutMs, requestId)
        }

        override fun cancelScoreRequest(requestId: Long) {
            cancelledScoreRequests.add(requestId)
            cancelLatchRef.get()?.countDown()
        }
    }

    private class FakeTrackableAsrEngine(
        initialModelId: String? = OfflineModelCatalog.ID_ASR_SENSEVOICE_SMALL
    ) : LocalAsrEngine {
        @Volatile
        override var loadedModelId: String? = initialModelId
        val unloadCount = AtomicInteger(0)
        val unloadLatchRef = AtomicReference<CountDownLatch?>(null)

        override fun loadModel(modelId: String, modelDirPath: String): Result<Unit> {
            loadedModelId = modelId
            return Result.success(Unit)
        }

        override fun unload() {
            loadedModelId = null
            unloadCount.incrementAndGet()
            unloadLatchRef.get()?.countDown()
        }

        override fun probe(modelId: String, modelDirPath: String): Result<Unit> {
            loadedModelId = modelId
            return Result.success(Unit)
        }

        override fun transcribeStream(
            sessionId: Long,
            pcmStream: InputStream,
            params: AsrParams,
            cancelled: AtomicBoolean,
            onPartial: (finalized: String, interim: String) -> Unit
        ): Result<LocalAsrRuntimeResult> = Result.success(LocalAsrRuntimeResult("", 1L))

        override fun transcribeFile(
            requestId: Long,
            wavPath: String,
            params: AsrParams,
            cancelled: AtomicBoolean,
            onPartial: (finalized: String, interim: String) -> Unit
        ): Result<LocalAsrRuntimeResult> = Result.success(LocalAsrRuntimeResult("", 1L))
    }

    private fun bindClientToController(controller: LocalAiRuntimeController): LocalAiServiceClient {
        val aidlBridge = object : ILocalAiService.Default() {
            override fun protocolVersion(): Int = controller.protocolVersion()
            override fun generate(rid: Long, req: GenRequest?, cb: ITokenCallback?) {
                if (req != null && cb != null) controller.generate(rid, req, cb)
            }
            override fun cancel(rid: Long) = controller.cancel(rid)
            override fun prewarmSlot(slot: Int, modelId: String?, modelDirPath: String?) {
                if (!modelId.isNullOrBlank() && !modelDirPath.isNullOrBlank()) {
                    controller.prewarmSlot(slot, modelId, modelDirPath)
                }
            }
            override fun unloadSlot(slot: Int) = controller.unloadSlot(slot)
            override fun unloadAll() = controller.unloadAll()
            override fun probeModel(slot: Int, modelId: String?, modelDirPath: String?): String =
                if (modelId.isNullOrBlank() || modelDirPath.isNullOrBlank()) "invalid"
                else controller.probeModel(slot, modelId, modelDirPath)
            override fun getRuntimeMetrics(): RuntimeMetrics = controller.getRuntimeMetrics()
            override fun scoreCandidatesBatch(
                prefixContext: String?,
                candidates: Array<out String>?,
                timeoutMs: Int,
                requestId: Long
            ): FloatArray {
                if (candidates == null || candidates.isEmpty()) return FloatArray(0)
                val sanitized = Array(candidates.size) { idx ->
                    val raw: Any? = candidates[idx]
                    (raw as? String).orEmpty()
                }
                return controller.scoreCandidatesBatch(
                    prefixContext = prefixContext.orEmpty(),
                    candidates = sanitized,
                    timeoutMs = timeoutMs,
                    requestId = requestId
                )
            }
            override fun cancelScoreRequest(requestId: Long) = controller.cancelScoreRequest(requestId)
        }
        return LocalAiServiceClient.createForTesting(serviceProvider = { aidlBridge })
    }

    // -------------------------------------------------------------------------
    // 1. AIDL & Client Zero-Batching Contract
    // -------------------------------------------------------------------------

    @Test
    fun `scoreCandidatesBatch returns ordered mean log-probs directly without ChatML or TokenBatcher`() = runBlocking {
        val slm = FakeScoreableSlmEngine(
            scoreHandler = { prefix, candidates, _, _ ->
                // Assert raw prefix passes straight through (no ChatML / <think> injection).
                assertEquals("今天天气真", prefix)
                assertFalse(prefix.contains("<|im_start|>"))
                assertFalse(prefix.contains("<think>"))
                FloatArray(candidates.size) { idx ->
                    when (candidates[idx]) {
                        "好呀" -> -0.82f
                        "好啊" -> -0.95f
                        else -> -4.50f - idx
                    }
                }
            }
        )
        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = slm
        )
        try {
            val client = bindClientToController(controller)
            val candidates = arrayOf("豪雅", "好呀", "号牙", "浩亚", "好啊", "好雅")

            val scores = client.scoreCandidatesBatch(
                prefixContext = "今天天气真",
                candidates = candidates,
                timeoutMs = 500,
                requestId = 1001L
            )

            assertEquals(candidates.size, scores.size)
            assertArrayEquals(
                floatArrayOf(-4.50f, -0.82f, -6.50f, -7.50f, -0.95f, -9.50f),
                scores,
                1e-5f
            )
            assertEquals("今天天气真", slm.lastPrefix.get())
            assertEquals(candidates.toList(), slm.lastCandidates.get())
            assertEquals(1, slm.scoreCallCount.get())
            assertEquals("Scoring path must never invoke generate() or TokenBatcher", 0, slm.generateCallCount.get())

            // Edge cases return empty FloatArray cleanly
            assertEquals(0, client.scoreCandidatesBatch("前文", emptyArray(), 200, 1002L).size)
            assertEquals(0, client.scoreCandidatesBatch("前文", candidates, 0, 1003L).size)
            assertEquals(0, client.scoreCandidatesBatch("前文", candidates, -10, 1004L).size)

            // Unloaded model fails fast without blocking
            slm.loadedModelId = null
            assertEquals(0, client.scoreCandidatesBatch("前文", candidates, 200, 1005L).size)
            assertEquals("Unloaded model should short-circuit before calling engine", 1, slm.scoreCallCount.get())
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `scoreCandidatesBatch returns empty array when SLM is unavailable or score length mismatches`() = runBlocking {
        // 1. Open-source NoOpLocalSlmEngine
        val noOpController = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = NoOpLocalSlmEngine
        )
        try {
            val noOpClient = bindClientToController(noOpController)
            val emptyScores = noOpClient.scoreCandidatesBatch("前文", arrayOf("候选一", "候选二"), 200, 1101L)
            assertEquals(0, emptyScores.size)
        } finally {
            noOpController.shutdown()
        }

        // 2. Mismatched length from native/engine is discarded safely
        val badSlm = FakeScoreableSlmEngine(
            scoreHandler = { _, _, _, _ -> floatArrayOf(-1.0f) } // wrong length for 3 candidates
        )
        val badController = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = badSlm
        )
        try {
            val badClient = bindClientToController(badController)
            val scores = badClient.scoreCandidatesBatch("前文", arrayOf("甲", "乙", "丙"), 200, 1102L)
            assertEquals(0, scores.size)
        } finally {
            badController.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Timeout, Cancellation, Binder Death & Priority Preemption Fallbacks
    // -------------------------------------------------------------------------

    @Test
    fun `scoreCandidatesBatch enforces timeoutMs and forwards cancelScoreRequest to engine`() = runBlocking {
        val enteredLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val cancelReceived = CountDownLatch(1)

        val slowSlm = FakeScoreableSlmEngine(
            scoreHandler = { _, candidates, _, _ ->
                enteredLatch.countDown()
                releaseLatch.await(3, TimeUnit.SECONDS)
                FloatArray(candidates.size) { -1.0f }
            }
        )
        slowSlm.cancelLatchRef.set(cancelReceived)

        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = slowSlm
        )
        try {
            val client = bindClientToController(controller)
            val scores = client.scoreCandidatesBatch(
                prefixContext = "我们需要讨论一下",
                candidates = arrayOf("方案一", "方案二"),
                timeoutMs = 50,
                requestId = 2001L
            )

            assertEquals("Timed-out scoring must fall back to empty array", 0, scores.size)
            assertTrue("Engine must receive cancelScoreRequest on timeout", cancelReceived.await(2, TimeUnit.SECONDS))
            assertTrue(slowSlm.cancelledScoreRequests.contains(2001L))
        } finally {
            releaseLatch.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun `cancelScoreRequest cancels both pre-cancelled and in-flight requests cleanly`() = runBlocking {
        val enteredLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val cancelReceived = CountDownLatch(1)

        val slm = FakeScoreableSlmEngine(
            scoreHandler = { _, candidates, _, _ ->
                enteredLatch.countDown()
                releaseLatch.await(3, TimeUnit.SECONDS)
                FloatArray(candidates.size) { -2.0f }
            }
        )
        slm.cancelLatchRef.set(cancelReceived)

        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = slm
        )
        try {
            val client = bindClientToController(controller)

            // A. Pre-cancelled requestId must never reach engine scoring
            client.cancelScoreRequest(3001L)
            val preCancelled = client.scoreCandidatesBatch("前文", arrayOf("甲", "乙"), 500, 3001L)
            assertEquals(0, preCancelled.size)
            assertEquals(0, slm.scoreCallCount.get())

            // B. In-flight cancel unblocks caller and propagates to engine
            val pending = async(Dispatchers.IO) {
                client.scoreCandidatesBatch("前文", arrayOf("甲", "乙"), 2_000, 3002L)
            }
            assertTrue("Engine should enter scoring", enteredLatch.await(2, TimeUnit.SECONDS))
            client.cancelScoreRequest(3002L)

            val result = pending.await()
            assertEquals(0, result.size)
            assertTrue("Engine must observe cancelScoreRequest(3002)", cancelReceived.await(2, TimeUnit.SECONDS))
            assertTrue(slm.cancelledScoreRequests.contains(3002L))
        } finally {
            releaseLatch.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun `scoreCandidatesBatch returns empty array immediately on Binder death`() = runBlocking {
        val enteredLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)

        val hangingService = object : ILocalAiService.Default() {
            override fun scoreCandidatesBatch(
                prefixContext: String?,
                candidates: Array<out String>?,
                timeoutMs: Int,
                requestId: Long
            ): FloatArray {
                enteredLatch.countDown()
                releaseLatch.await(5, TimeUnit.SECONDS)
                return floatArrayOf(-1.0f)
            }
        }
        val serviceRef = AtomicReference<ILocalAiService?>(hangingService)
        val client = LocalAiServiceClient.createForTesting(serviceProvider = { serviceRef.get() })

        try {
            val job = async(Dispatchers.IO) {
                client.scoreCandidatesBatch("前文", arrayOf("候选一"), timeoutMs = 5_000, requestId = 4001L)
            }
            assertTrue(enteredLatch.await(2, TimeUnit.SECONDS))

            serviceRef.set(null)
            client.simulateBinderDeathForTesting("Simulated lmkd SIGKILL during batch score")

            val result = job.await()
            assertEquals("Binder death must unblock caller with empty fallback", 0, result.size)
            assertFalse(client.isServiceAlive.value)
        } finally {
            releaseLatch.countDown()
        }
    }

    @Test
    fun `high-priority voice generate preempts active score and blocks new scores while active`() {
        val scoreEntered = CountDownLatch(1)
        val scoreRelease = CountDownLatch(1)
        val scoreCancelLatch = CountDownLatch(1)
        val voiceStarted = CountDownLatch(1)
        val voiceRelease = CountDownLatch(1)
        val voiceDone = CountDownLatch(1)

        val slm = FakeScoreableSlmEngine(
            scoreHandler = { _, candidates, _, _ ->
                scoreEntered.countDown()
                scoreRelease.await(3, TimeUnit.SECONDS)
                FloatArray(candidates.size) { -1.0f }
            },
            generateHandler = { _, _, _, onTokenBatch ->
                voiceStarted.countDown()
                voiceRelease.await(3, TimeUnit.SECONDS)
                onTokenBatch("语音结果", 2)
                Result.success(LocalSlmRuntimeResult("语音结果", 5L, 15L, 2))
            }
        )
        slm.cancelLatchRef.set(scoreCancelLatch)

        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(),
            slmEngine = slm
        )
        try {
            val scoreResultRef = AtomicReference<FloatArray>()
            val scoreThread = Thread {
                scoreResultRef.set(
                    controller.scoreCandidatesBatch("前文", arrayOf("候选A", "候选B"), 2_000, 4501L)
                )
            }
            scoreThread.start()
            assertTrue(scoreEntered.await(2, TimeUnit.SECONDS))

            // High-priority Voice request arrives -> must immediately cancel active score request
            controller.generate(
                rid = 4502L,
                req = GenRequest(
                    modelId = OfflineModelCatalog.ID_SLM_CORE_0_8B,
                    modelDirPath = "/tmp/slm",
                    taskName = "DICTATE",
                    systemPrompt = "净写",
                    userPrompt = "你好",
                    priority = PRIORITY_VOICE
                ),
                cb = object : ITokenCallback.Default() {
                    override fun onCompleted(rid: Long, fullText: String?, generation: Long, ttftMs: Long, totalMs: Long, totalTokens: Int) {
                        voiceDone.countDown()
                    }
                    override fun onError(rid: Long, errorCode: Int, message: String?, generation: Long) {
                        voiceDone.countDown()
                    }
                }
            )
            assertTrue("Active score must be cancelled by voice generate", scoreCancelLatch.await(2, TimeUnit.SECONDS))
            scoreRelease.countDown()
            scoreThread.join(2_000)
            assertEquals(0, scoreResultRef.get()?.size ?: -1)

            // While Voice generate is active, new score requests fast-fail without queueing
            assertTrue(voiceStarted.await(2, TimeUnit.SECONDS))
            val fastRejected = controller.scoreCandidatesBatch("前文", arrayOf("候选C"), 500, 4503L)
            assertEquals(0, fastRejected.size)

            voiceRelease.countDown()
            assertTrue(voiceDone.await(2, TimeUnit.SECONDS))
        } finally {
            scoreRelease.countDown()
            voiceRelease.countDown()
            controller.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 3. 180s Idle Unload Scheduler Logic
    // -------------------------------------------------------------------------

    @Test
    fun `180s idle unload scheduler respects exact timeout, resets on activity, and protects active tasks`() {
        assertEquals(180L, LocalAiRuntimeController.IDLE_UNLOAD_TIMEOUT_SEC)
        assertEquals(180_000L, LocalAiRuntimeController.IDLE_UNLOAD_TIMEOUT_MS)

        val fakeClock = AtomicLong(1_000_000L)
        val slmUnloadLatch = CountDownLatch(1)
        val slm = FakeScoreableSlmEngine(initialModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B)
        slm.unloadLatchRef.set(slmUnloadLatch)

        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(initialModelId = null),
            slmEngine = slm,
            clockMs = { fakeClock.get() },
            idleUnloadTimeoutMs = LocalAiRuntimeController.IDLE_UNLOAD_TIMEOUT_MS
        )
        try {
            val initialGen = controller.currentGeneration

            // Activity at t = 1_000_000L
            val scores1 = controller.scoreCandidatesBatch("前文", arrayOf("甲", "乙"), 500, 5001L)
            assertEquals(2, scores1.size)

            // 179.999s later -> must NOT unload yet
            fakeClock.set(1_000_000L + 179_999L)
            controller.triggerIdleCheckForTesting(SLOT_SLM)
            assertEquals(0, slm.unloadCount.get())
            assertEquals(OfflineModelCatalog.ID_SLM_CORE_0_8B, slm.loadedModelId)

            // New activity at t = 1_179_999L resets the 180s window
            val scores2 = controller.scoreCandidatesBatch("前文追加", arrayOf("甲", "乙"), 500, 5002L)
            assertEquals(2, scores2.size)

            // 1ms past original 180s mark (only 1ms since new activity) -> still loaded!
            fakeClock.set(1_000_000L + 180_000L)
            controller.triggerIdleCheckForTesting(SLOT_SLM)
            assertEquals(0, slm.unloadCount.get())
            assertEquals(OfflineModelCatalog.ID_SLM_CORE_0_8B, slm.loadedModelId)

            // Full 180s after latest activity -> unloads SLM and bumps generation
            fakeClock.set(1_000_000L + 179_999L + 180_000L)
            controller.triggerIdleCheckForTesting(SLOT_SLM)
            assertTrue("SLM must unload once 180s idle elapses", slmUnloadLatch.await(2, TimeUnit.SECONDS))
            assertNull(slm.loadedModelId)
            assertEquals(1, slm.unloadCount.get())
            assertTrue(controller.currentGeneration > initialGen)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `idle unload timer fires automatically in background once idle window expires`() {
        val slmUnloadLatch = CountDownLatch(1)
        val slm = FakeScoreableSlmEngine(initialModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B)
        slm.unloadLatchRef.set(slmUnloadLatch)

        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(initialModelId = null),
            slmEngine = slm,
            idleUnloadTimeoutMs = 60L
        )
        try {
            val scores = controller.scoreCandidatesBatch("前文", arrayOf("一", "二"), 500, 5101L)
            assertEquals(2, scores.size)
            assertTrue(
                "Background idle timer must automatically unload SLM after timeout",
                slmUnloadLatch.await(2, TimeUnit.SECONDS)
            )
            assertNull(slm.loadedModelId)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `idle unload timer never unloads a slot while inference is actively running`() {
        val fakeClock = AtomicLong(2_000_000L)
        val scoreEntered = CountDownLatch(1)
        val scoreRelease = CountDownLatch(1)
        val slm = FakeScoreableSlmEngine(
            initialModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B,
            scoreHandler = { _, candidates, _, _ ->
                scoreEntered.countDown()
                scoreRelease.await(3, TimeUnit.SECONDS)
                FloatArray(candidates.size) { -1.5f }
            }
        )
        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(initialModelId = null),
            slmEngine = slm,
            clockMs = { fakeClock.get() },
            idleUnloadTimeoutMs = LocalAiRuntimeController.IDLE_UNLOAD_TIMEOUT_MS
        )
        try {
            val worker = Thread {
                controller.scoreCandidatesBatch("前文", arrayOf("一", "二"), 2_000, 5201L)
            }
            worker.start()
            assertTrue(scoreEntered.await(2, TimeUnit.SECONDS))

            // Even if clock jumps > 180s during active inference, slot must NOT be unloaded mid-flight
            fakeClock.addAndGet(300_000L)
            controller.triggerIdleCheckForTesting(SLOT_SLM)
            assertEquals(0, slm.unloadCount.get())
            assertEquals(OfflineModelCatalog.ID_SLM_CORE_0_8B, slm.loadedModelId)

            scoreRelease.countDown()
            worker.join(2_000)
        } finally {
            scoreRelease.countDown()
            controller.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 4. onTrimMemory(level >= TRIM_MEMORY_RUNNING_LOW) Cleanup
    // -------------------------------------------------------------------------

    @Test
    fun `onTrimMemory unloads all models immediately at or above TRIM_MEMORY_RUNNING_LOW only`() {
        val asrUnloadLatch = CountDownLatch(1)
        val slmUnloadLatch = CountDownLatch(1)
        val asr = FakeTrackableAsrEngine(initialModelId = OfflineModelCatalog.ID_ASR_SENSEVOICE_SMALL)
        asr.unloadLatchRef.set(asrUnloadLatch)
        val slm = FakeScoreableSlmEngine(initialModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B)
        slm.unloadLatchRef.set(slmUnloadLatch)

        val controller = LocalAiRuntimeController(
            asrEngine = asr,
            slmEngine = slm
        )
        try {
            val genBefore = controller.currentGeneration

            // Below threshold (TRIM_MEMORY_RUNNING_MODERATE = 5): keep models warm
            assertFalse(controller.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
            assertEquals(0, asr.unloadCount.get())
            assertEquals(0, slm.unloadCount.get())
            assertEquals(genBefore, controller.currentGeneration)

            // At threshold (TRIM_MEMORY_RUNNING_LOW = 10): immediate unload of both slots
            assertTrue(controller.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
            assertTrue("ASR must unload on TRIM_MEMORY_RUNNING_LOW", asrUnloadLatch.await(2, TimeUnit.SECONDS))
            assertTrue("SLM must unload on TRIM_MEMORY_RUNNING_LOW", slmUnloadLatch.await(2, TimeUnit.SECONDS))
            assertNull(asr.loadedModelId)
            assertNull(slm.loadedModelId)
            assertTrue(controller.currentGeneration > genBefore)

            // Higher severity levels also trigger unload
            val secondUnloadLatch = CountDownLatch(1)
            slm.loadedModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B
            slm.unloadLatchRef.set(secondUnloadLatch)
            assertTrue(controller.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
            assertTrue(secondUnloadLatch.await(2, TimeUnit.SECONDS))
            assertNull(slm.loadedModelId)
        } finally {
            controller.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Single-Layer Token Batching Verification
    // -------------------------------------------------------------------------

    @Test
    fun `generate batches single-token pieces once at service TokenBatcher boundary`() {
        val fakeClock = AtomicLong(10_000L)
        val slm = FakeScoreableSlmEngine(
            generateHandler = { _, _, _, onTokenBatch ->
                // Simulate LlamaCppLocalSlmEngine emitting raw single pieces directly (no double batching)
                onTokenBatch("你", 1)
                onTokenBatch("好", 1)
                onTokenBatch("世", 1)
                onTokenBatch("界", 1)
                onTokenBatch("！", 1)
                Result.success(LocalSlmRuntimeResult(text = "你好世界！", ttftMs = 8L, totalMs = 25L, totalTokens = 5))
            }
        )
        val controller = LocalAiRuntimeController(
            asrEngine = FakeTrackableAsrEngine(initialModelId = null),
            slmEngine = slm,
            clockMs = { fakeClock.get() }
        )
        try {
            val batches = CopyOnWriteArrayList<Pair<String, Int>>()
            val doneLatch = CountDownLatch(1)
            val finalText = AtomicReference<String?>(null)

            controller.generate(
                rid = 6001L,
                req = GenRequest(
                    modelId = OfflineModelCatalog.ID_SLM_CORE_0_8B,
                    modelDirPath = "/tmp/slm",
                    taskName = "DICTATE",
                    systemPrompt = "净写",
                    userPrompt = "你好世界"
                ),
                cb = object : ITokenCallback.Default() {
                    override fun onTokenBatch(rid: Long, tokenChunk: String?, tokenCount: Int, generation: Long) {
                        batches.add(tokenChunk.orEmpty() to tokenCount)
                    }
                    override fun onCompleted(rid: Long, fullText: String?, generation: Long, ttftMs: Long, totalMs: Long, totalTokens: Int) {
                        finalText.set(fullText)
                        doneLatch.countDown()
                    }
                    override fun onError(rid: Long, errorCode: Int, message: String?, generation: Long) {
                        doneLatch.countDown()
                    }
                }
            )

            assertTrue(doneLatch.await(2, TimeUnit.SECONDS))
            assertEquals("你好世界！", finalText.get())
            // First 4 tokens flush as one batch (TOKEN_BATCH_MIN_TOKENS = 4), remaining 1 token flushes on completion
            assertEquals(listOf("你好世界" to 4, "！" to 1), batches)
        } finally {
            controller.shutdown()
        }
    }
}
