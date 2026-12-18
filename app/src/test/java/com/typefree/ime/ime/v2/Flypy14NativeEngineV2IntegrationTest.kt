package com.typefree.ime.ime.v2

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.EngineCoreMode
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardTabMode
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.engine.v2.EngineRouter
import com.typefree.ime.ime.engine.v2.Flypy14NativeEngineV2
import com.typefree.ime.ime.engine.v2.Tdat2DeltaWriter
import com.typefree.ime.ime.engine.v2.V2NativeGateway
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.imecore.V2Candidate
import com.typefree.imecore.V2DecodeRequest
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

class Flypy14NativeEngineV2IntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeV2Gateway(
        var nativeLoaded: Boolean = true,
        var neuralLoaded: Boolean = false
    ) : V2NativeGateway {
        var pass1Handler: (V2DecodeRequest) -> List<V2Candidate> = { emptyList() }
        var neuralHandler: (V2DecodeRequest) -> List<V2Candidate> = { emptyList() }
        var predictHandler: (String, Int, Boolean) -> List<V2Candidate> = { _, _, _ -> emptyList() }

        val pass1Requests = CopyOnWriteArrayList<V2DecodeRequest>()
        val upserts = CopyOnWriteArrayList<Triple<String, String, Float>>()
        val pinBlocks = CopyOnWriteArrayList<Triple<String, String, Int>>()
        val deletedUserEntries = CopyOnWriteArrayList<Pair<String, String>>()
        val undoRejections = CopyOnWriteArrayList<String>()
        val sessionUpdates = CopyOnWriteArrayList<SessionPush>()
        val clearSessionCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)

        data class SessionPush(val before: String, val after: String, val chat: String, val domainId: Int)

        override fun isNativeLoaded(): Boolean = nativeLoaded
        override fun isNeuralLoaded(): Boolean = neuralLoaded
        override fun decodePass1(req: V2DecodeRequest): List<V2Candidate> {
            pass1Requests.add(req)
            return pass1Handler(req)
        }
        override fun decodeNeuralBeam(req: V2DecodeRequest): List<V2Candidate> = neuralHandler(req)
        override fun predictNextPhrases(precedingContext: String, maxResults: Int, incognito: Boolean): List<V2Candidate> =
            predictHandler(precedingContext, maxResults, incognito)
        override fun cancelPending(clearPrefixCache: Boolean) { cancelCalls.incrementAndGet() }
        override fun upsertUserEntry(canonicalPinyin: String, text: String, logBoost: Float, flags: Int): Boolean {
            upserts.add(Triple(canonicalPinyin, text, logBoost))
            return true
        }
        override fun deleteUserEntry(canonicalPinyin: String, text: String): Boolean {
            deletedUserEntries.add(canonicalPinyin to text)
            return true
        }
        override fun setPinOrBlock(canonicalPinyin: String, text: String, state: Int): Boolean {
            pinBlocks.add(Triple(canonicalPinyin, text, state))
            return true
        }
        override fun clearUserLayer() = Unit
        override fun updateSessionCache(beforeCtx: String, afterCtx: String, chatCtx: String, appDomainId: Int) {
            sessionUpdates.add(SessionPush(beforeCtx, afterCtx, chatCtx, appDomainId))
        }
        override fun clearSessionCache() { clearSessionCalls.incrementAndGet() }
        override fun recordUndoRejection(text: String) { undoRejections.add(text) }
        override fun mapPunctuation(asciiKey: Char, fullShape: Boolean): String = when {
            !fullShape -> asciiKey.toString()
            asciiKey == ',' -> "，"
            asciiKey == '.' -> "。"
            else -> asciiKey.toString()
        }
        override fun convertTraditional(text: String, openCcDir: String, mode: Int): String = text
    }

    private class StubRimeClient : RimeSessionClient {
        override val activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = true
        override val isDeployed: Boolean = true
        override val wordCount: Int = 100
        private var buf: String = ""

        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean = true
        override fun processKey(keyCode: Int, mask: Int): Boolean {
            if (keyCode in 32..126) buf += keyCode.toChar()
            return true
        }
        override fun processKeyText(keys: String): RimeContextSnapshot {
            buf += keys
            return getContext(pageSize)
        }
        override fun getContext(maxCandidates: Int): RimeContextSnapshot =
            if (buf.isEmpty()) {
                RimeContextSnapshot()
            } else {
                RimeContextSnapshot(
                    preedit = buf,
                    rawInput = buf,
                    candidates = listOf(RimeCandidate(text = "经典候选", comment = buf))
                )
            }
        override fun selectCandidate(index: Int): String? {
            if (buf.isEmpty()) return null
            buf = ""
            return "经典候选"
        }
        override fun commitComposition(): String? {
            val out = buf.ifEmpty { return null }
            buf = ""
            return out
        }
        override fun getCommit(): String? = null
        override fun clearComposition() { buf = "" }
        override fun setOption(option: String, value: Boolean) = Unit
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "stub"
    }

    private fun cand(text: String, reading: String, score: Float, consumed: Int = 4) = V2Candidate(
        text = text,
        reading = reading,
        score = score,
        wordLogProb = score,
        neuralLogProb = 0f,
        flags = V2Candidate.FLAG_WORD,
        consumedKeys = consumed
    )

    @Test
    fun engineRouter_switchesBetweenClassicAndV2_andFallsBackWhenSchemeUnsupportedOrUnavailable() {
        var settings = AppSettings(
            inputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            engineCoreMode = EngineCoreMode.CLASSIC_P65
        )
        val classic = RimeInputEngine(rimeBridge = StubRimeClient(), initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = { req -> listOf(cand("原生引擎", "yuan sheng", -1.0f, req.rawCode.length)) }
        }
        val v2 = Flypy14NativeEngineV2(gateway = gw, typingNeuralDispatcher = null).apply {
            isBaseLexiconReady = true
            settingsProvider = { settings }
        }
        val router = EngineRouter(classicEngine = classic, v2Engine = v2, settingsProvider = { settings })

        // Default CLASSIC_P65 routes to classic RimeInputEngine
        assertFalse(router.isV2Active())
        router.onKey(KeyInput.CharKey('B'))
        router.onKey(KeyInput.CharKey('U'))
        assertEquals("经典候选", router.state.value.candidates.firstOrNull()?.text)

        // Flip to NATIVE_V2 -> clears classic and routes directly to zero-Rime v2
        settings = settings.copy(engineCoreMode = EngineCoreMode.NATIVE_V2)
        assertTrue(router.isV2Active())
        router.onKey(KeyInput.CharKey('B'))
        router.onKey(KeyInput.CharKey('U'))
        assertEquals("原生引擎", router.state.value.candidates.firstOrNull()?.text)
        assertFalse(classic.state.value.isComposing)

        // 26-key Flypy is also supported by Native V2
        settings = settings.copy(inputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY)
        router.syncModeAndScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY)
        assertTrue(router.isV2Active())

        // T9 falls back transparently to Classic Rime
        settings = settings.copy(inputScheme = InputScheme.RIME_T9_PINYIN)
        router.syncModeAndScheme(InputScheme.RIME_T9_PINYIN)
        assertFalse(router.isV2Active())

        // Base lexicon unavailable falls back transparently to Classic Rime
        settings = settings.copy(inputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        v2.isBaseLexiconReady = false
        assertFalse(router.isV2Active())
    }

    @Test
    fun nativeEngineV2_16msSilentFusion_andStrictWysiwygSpaceContract() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = true)
            gw.pass1Handler = { req ->
                listOf(
                    cand("伤旅", "shang lv", -1.5f, req.rawCode.length),
                    cand("商旅", "shang lv", -1.6f, req.rawCode.length)
                )
            }
            val lateRelease = CountDownLatch(1)
            val lateApplied = CountDownLatch(1)
            var delayNeural = false
            gw.neuralHandler = { req ->
                if (delayNeural) {
                    lateRelease.await(2, TimeUnit.SECONDS)
                }
                listOf(
                    cand("商旅", "shang lv", -0.8f, req.rawCode.length),
                    cand("上律", "shang lv", -1.1f, req.rawCode.length)
                )
            }

            val v2 = Flypy14NativeEngineV2(
                gateway = gw,
                typingNeuralDispatcher = { r -> executor.execute(r) },
                singleFrameFusionWindowMs = 80L,
                spaceUnseenWaitMs = 20L
            ).apply {
                isBaseLexiconReady = true
                onAsyncCandidatesUpdated = { lateApplied.countDown() }
            }

            // 1. Fast L1 neural finishes inside single-frame fusion window -> merged silently on Frame 1!
            delayNeural = false
            v2.onKey(KeyInput.CharKey('U'))
            v2.onKey(KeyInput.CharKey('G'))
            assertEquals("商旅", v2.state.value.candidates.firstOrNull()?.text)

            // 2. Slow L1 arrives AFTER Frame 1 is painted (slot0Pinned = true) -> NEVER swaps visible slot 0!
            v2.clear()
            v2.singleFrameFusionWindowMs = 1L
            delayNeural = true
            v2.onKey(KeyInput.CharKey('U'))
            v2.onKey(KeyInput.CharKey('G'))
            assertEquals("伤旅", v2.state.value.candidates[0].text)
            v2.onUiFrameRendered(v2.state.value.rawCode, v2.state.value.candidates)
            assertTrue(v2.isSlot0Pinned())

            lateRelease.countDown()
            assertTrue(lateApplied.await(2, TimeUnit.SECONDS))
            // Slot 0 remained strictly pinned ("伤旅"), while slot 1 refined to neural winner ("商旅")
            assertEquals("伤旅", v2.state.value.candidates[0].text)
            assertEquals("商旅", v2.state.value.candidates[1].text)

            // Space commits visible slot 0 in 0ms (WYSIWYG)
            val spaceRes = v2.onKey(KeyInput.Space)
            assertEquals(EngineResult.Commit("伤旅", remainComposing = false), spaceRes)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun nativeEngineV2_l2Arbiter_insertsAtSlot1WhenPinned_andRespectsIncognitoAndTouchFreeze() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val l2Called = AtomicInteger(0)
            val fakeBackend = object : L2ScoreBackend {
                override val isReady: Boolean = true
                override suspend fun scoreCandidatesBatch(
                    prefixContext: String,
                    candidates: Array<String>,
                    timeoutMs: Int,
                    requestId: Long
                ): FloatArray {
                    l2Called.incrementAndGet()
                    delay(15)
                    // Strong L2 preference for candidate[2] ("北京商旅酒店") over slot0 ("北京伤旅酒店")
                    return FloatArray(candidates.size) { idx -> if (idx == 2) -0.4f else -2.6f }
                }
                override fun cancelScoreRequest(requestId: Long) = Unit
            }
            val arbiter = L2ArbiterCoordinator(backend = fakeBackend, enabledProvider = { true })
            val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
                pass1Handler = { req ->
                    listOf(
                        cand("北京伤旅酒店", "bei jing shang lv jiu dian", -2.0f, req.rawCode.length),
                        cand("背景商旅酒店", "bei jing shang lv jiu dian", -2.3f, req.rawCode.length),
                        cand("北京商旅酒店", "bei jing shang lv jiu dian", -2.5f, req.rawCode.length)
                    )
                }
            }
            val asyncLatch = CountDownLatch(1)
            val settings = AppSettings(engineCoreMode = EngineCoreMode.NATIVE_V2, v2L2ArbiterEnabled = true)
            val v2 = Flypy14NativeEngineV2(
                gateway = gw,
                l2Arbiter = arbiter,
                scope = scope,
                typingNeuralDispatcher = null
            ).apply {
                isBaseLexiconReady = true
                settingsProvider = { settings }
                onAsyncCandidatesUpdated = { asyncLatch.countDown() }
            }

            // Type 8 keys (4 syllables) with ambiguous margin (0.3f < 0.8f), then mark Frame 1 painted
            for (ch in "bQjGUGlT") v2.onKey(KeyInput.CharKey(ch))
            v2.onUiFrameRendered(v2.state.value.rawCode, v2.state.value.candidates)

            assertTrue("L2 arbitration should publish slot-1 update", asyncLatch.await(2, TimeUnit.SECONDS))
            assertEquals("北京伤旅酒店", v2.state.value.candidates[0].text) // pinned slot 0 untouched
            assertEquals("北京商旅酒店", v2.state.value.candidates[1].text) // L2 winner cleanly placed at slot 1

            // Incognito strictly suppresses L2 backend calls
            val callsBeforeIncognito = l2Called.get()
            v2.setIncognitoMode(true)
            v2.clear()
            for (ch in "bQjGUGlT") v2.onKey(KeyInput.CharKey(ch))
            delay(50)
            assertEquals(callsBeforeIncognito, l2Called.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun nativeEngineV2_pinUnpinBlock_updatesUserMemoryAndNativeGateway_andReordersImmediately() {
        val mem = UnifiedUserMemory(InMemoryUserMemoryStore())
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = { req ->
                listOf(
                    cand("伤旅", "shang lv", -1.0f, req.rawCode.length),
                    cand("商旅", "shang lv", -1.3f, req.rawCode.length),
                    cand("上律", "shang lv", -1.5f, req.rawCode.length)
                )
            }
        }
        val v2 = Flypy14NativeEngineV2(gateway = gw, userMemory = mem, typingNeuralDispatcher = null).apply {
            isBaseLexiconReady = true
        }

        v2.onKey(KeyInput.CharKey('U'))
        v2.onKey(KeyInput.CharKey('G'))
        assertEquals(listOf("伤旅", "商旅", "上律"), v2.state.value.candidates.map { it.text })

        // Pin "商旅" -> immediately jumps to slot 0 & persists PIN_STATE_PINNED
        assertTrue(v2.pinCandidate("商旅"))
        assertEquals("商旅", v2.state.value.candidates.first().text)
        assertTrue("商旅" in v2.pinnedWordsForCurrentCandidates())
        assertTrue(gw.pinBlocks.any { it.second == "商旅" && it.third == UnifiedUserMemory.PIN_STATE_PINNED })

        // Block "伤旅" -> disappears immediately from candidates & persists PIN_STATE_BLOCKED
        assertTrue(v2.blockCandidate("伤旅"))
        assertFalse(v2.state.value.candidates.any { it.text == "伤旅" })
        assertTrue(mem.isBlocked("shang lv", "伤旅", incognito = false))

        // Unpin "商旅" -> restores normal state
        assertTrue(v2.unpinCandidate("商旅"))
        assertFalse("商旅" in v2.pinnedWordsForCurrentCandidates())

        // Incognito blocks Pin/Block mutations completely
        v2.setIncognitoMode(true)
        assertFalse(v2.pinCandidate("上律"))
        assertFalse(v2.blockCandidate("上律"))
    }

    @Test
    fun nativeEngineV2_afterCursorAndSessionCache_propagatesDomainAndWipesOnIncognito() {
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = { req -> listOf(cand("代码", "dai ma", -1.0f, req.rawCode.length)) }
        }
        val v2 = Flypy14NativeEngineV2(gateway = gw, typingNeuralDispatcher = null).apply {
            isBaseLexiconReady = true
            precedingContextProvider = { "我在看 DeepSeek 仓库，邮箱 test@example.com " }
            afterContextProvider = { "的接口文档需要更新，后续还要补充更多测试说明超过三十二个字符的部分截断" }
            chatContextProvider = { "同事说 DeepSeek 速度很快" }
            targetPackageProvider = { "com.github.android" }
        }

        v2.onKey(KeyInput.CharKey('D'))
        v2.onKey(KeyInput.CharKey('D'))

        val req = gw.pass1Requests.last()
        assertEquals(SessionCacheContextExtractor.DOMAIN_TECH_CODE, req.appDomainId)
        assertEquals(32, req.afterContext.length)
        assertTrue(req.afterContext.startsWith("的接口文档"))
        assertFalse(req.incognito)

        val pushed = gw.sessionUpdates.last()
        assertEquals(SessionCacheContextExtractor.DOMAIN_TECH_CODE, pushed.domainId)
        assertFalse("PII email must be redacted before native cache push", pushed.before.contains("test@example.com"))
        assertTrue("Salient entity from chat must reach native session cache", pushed.chat.contains("DeepSeek"))

        // Switching to incognito wipes session cache immediately and sends empty context
        val clearsBefore = gw.clearSessionCalls.get()
        v2.setIncognitoMode(true)
        assertTrue(gw.clearSessionCalls.get() > clearsBefore)
        v2.onKey(KeyInput.CharKey('m'))
        val incogReq = gw.pass1Requests.last()
        assertTrue(incogReq.incognito)
        assertEquals("", incogReq.precedingContext)
        assertEquals("", incogReq.afterContext)
    }

    @Test
    fun nativeEngineV2_touchSpatialTelemetry_andUndoNegativeFeedback_andReplayFlywheel() {
        val nowMs = AtomicLong(10_000L)
        val mem = UnifiedUserMemory(InMemoryUserMemoryStore(), clockMs = { nowMs.get() })
        val replayFile = File(tempFolder.root, "replay_v2.jsonl")
        val replay = LocalReplayCollector(storageFile = replayFile, enabledProvider = { true }, clockMs = { nowMs.get() })
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = { req ->
                listOf(
                    cand("你好", "ni hao", -1.0f, req.rawCode.length),
                    cand("拟好", "ni hao", -1.2f, req.rawCode.length)
                )
            }
        }
        val settings = AppSettings(engineCoreMode = EngineCoreMode.NATIVE_V2, v2SpatialCorrectionEnabled = true)
        val v2 = Flypy14NativeEngineV2(
            gateway = gw,
            userMemory = mem,
            replayCollector = replay,
            typingNeuralDispatcher = null,
            clockMs = { nowMs.get() }
        ).apply {
            isBaseLexiconReady = true
            settingsProvider = { settings }
        }

        // Edge tap on 'E' (left edge normX=0.08 -> neighbor 'Q') + center tap on 'T' (normX=0.50 -> no alt key)
        v2.recordNormalizedTap('E', normX = 0.08f, normY = 0.50f)
        v2.onKey(KeyInput.CharKey('E'))
        v2.recordNormalizedTap('T', normX = 0.50f, normY = 0.50f)
        v2.onKey(KeyInput.CharKey('T'))

        val lastReq = gw.pass1Requests.last()
        assertTrue(lastReq.enableSpatial)
        assertEquals(2, lastReq.spatialKeys.size)
        assertEquals('Q', lastReq.spatialKeys[0].altKey1)
        assertEquals('\u0000', lastReq.spatialKeys[1].altKey1)

        // Pick non-top1 candidate ("拟好") -> records user memory + non_top1_pick replay event
        val pickRes = v2.select(1)
        assertEquals(EngineResult.Commit("拟好", remainComposing = false), pickRes)
        assertEquals(1, replay.count())
        assertTrue(mem.lookup("ni hao", incognito = false).any { it.text == "拟好" })

        // Backspace/swipe-up undo within 5s -> rolls back freshly created entry + logs undo_5s replay event
        nowMs.addAndGet(1_500L)
        v2.onUndoDeletedText("拟好")
        assertTrue(mem.lookup("ni hao", incognito = false).none { it.text == "拟好" })
        assertTrue(gw.deletedUserEntries.any { it.first == "ni hao" && it.second == "拟好" })
        assertEquals(2, replay.count())
        assertTrue(replay.readAllLines().last().contains(LocalReplayCollector.REASON_UNDO_CORRECTION_5S))
    }

    @Test
    fun predictionCoordinator_defaultsToNo4sAutoDismiss_seedsOnEditorSettle_andMergesNativePhrases() = runBlocking {
        // Legacy 4s constant preserved for older unit tests, while new default is 0L (auto-dismiss disabled)
        assertEquals(4_000L, PredictionCoordinator.IDLE_DISMISS_MS)
        assertEquals(0L, PredictionCoordinator.DEFAULT_IDLE_DISMISS_MS)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val uiState = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true
                )
            )
            val store = PredictionStore.inMemory()
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = uiState,
                settingsProvider = { AppSettings(predictionEnabled = true) },
                predictionStore = store,
                staticPredictor = StaticPredictor(),
                neuralAsyncDispatcher = null, // synchronous for deterministic assertion
                nativePhrasePredictor = { ctx, _, incognito ->
                    if (incognito) emptyList()
                    else if (ctx.contains("天气")) listOf("出门散步", "晒太阳")
                    else emptyList()
                }
            )

            // Cursor settle on existing editor text seeds predictions immediately & merges native generative phrases
            coordinator.onEditorContextSettled("今天天气", isComposing = false)
            val seeded = uiState.value.predictionCandidates.map { it.text }
            assertTrue("Expected native generative phrase in seeded predictions: $seeded", "出门散步" in seeded)
            assertTrue("Expected second native phrase in seeded predictions: $seeded", "晒太阳" in seeded)

            // Trailing punctuation does not seed predictions
            coordinator.dismissPredictions(resetChain = true)
            coordinator.onEditorContextSettled("今天天气真好，", isComposing = false)
            assertTrue(uiState.value.predictionCandidates.isEmpty())

            // Incognito never seeds predictions
            coordinator.setIncognitoMode(true)
            coordinator.onEditorContextSettled("今天天气", isComposing = false)
            assertTrue(uiState.value.predictionCandidates.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tdat2DeltaWriter_buildsValidBinaryShardWithMagicCrc32AndSha256Footer() {
        val dictFile = File(tempFolder.root, "hotwords.dict.yaml")
        dictFile.writeText(
            """
            ---
            name: live_hotwords
            version: "1.0"
            ...
            黑神话悟空	hei shen hua wu kong	50000
            低空经济	di kong jing ji	25000
            DeepSeek	deepseek	80000
            Qwen3.5	qwen3.5	60000
            B站	b zhan	40000
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
        val outTdat = File(tempFolder.root, "live_hotwords.tdat")
        val summary = Tdat2DeltaWriter.buildDeltaFromRimeDictFile(
            dictFile = dictFile,
            outFile = outTdat,
            shardName = "live_hotwords",
            tombstones = listOf("旧词条")
        )
        assertNotNull(summary)
        assertEquals(2, summary!!.wordEntryCount)
        assertEquals(3, summary.enMixedEntryCount)
        assertEquals(1, summary.tombstoneCount)
        assertTrue(outTdat.isFile)

        val bytes = outTdat.readBytes()
        assertEquals(summary.byteSize, bytes.size)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // Verify magic, version=2, layer_id=1 (DELTA), flags
        val magic = String(bytes, 0, 5, StandardCharsets.US_ASCII)
        assertEquals("TDAT2", magic)
        assertEquals(2, bb.getShort(0x08).toInt() and 0xFFFF)
        val flags = bb.getShort(0x0A).toInt() and 0xFFFF
        assertTrue((flags and Tdat2DeltaWriter.FLAG_HAS_CN_WORDS) != 0)
        assertTrue((flags and Tdat2DeltaWriter.FLAG_HAS_EN_MIXED) != 0)
        assertTrue((flags and Tdat2DeltaWriter.FLAG_HAS_SHA256_FOOTER) != 0)
        assertTrue((flags and Tdat2DeltaWriter.FLAG_HAS_DELTA_META) != 0)
        assertEquals(Tdat2DeltaWriter.LAYER_DELTA, bytes[0x0C].toInt() and 0xFF)
        assertEquals(bytes.size, bb.getInt(0x10))

        // Verify header IEEE CRC32 (bytes 0..0x38)
        val hdrCrc = CRC32().apply { update(bytes, 0, 0x38) }.value.toInt()
        assertEquals(hdrCrc, bb.getInt(0x38))

        // Verify content IEEE CRC32 and 32-byte SHA-256 footer over payload_body (64 .. size-32)
        val payloadLen = bytes.size - 64 - 32
        val contentCrc = CRC32().apply { update(bytes, 64, payloadLen) }.value.toInt()
        assertEquals(contentCrc, bb.getInt(0x2C))

        val expectedSha = MessageDigest.getInstance("SHA-256").apply { update(bytes, 64, payloadLen) }.digest()
        val actualFooterSha = bytes.copyOfRange(bytes.size - 32, bytes.size)
        assertArrayEquals(expectedSha, actualFooterSha)
    }

    @Test
    fun nativeEngineV2_longSentence_skipsOddKeys_dropsStaleL1Queue_andCachesCompositionContextIpc() {
        val beforeCalls = AtomicInteger(0)
        val afterCalls = AtomicInteger(0)
        val neuralCodes = CopyOnWriteArrayList<String>()
        val firstJobEntered = CountDownLatch(1)
        val releaseFirstJob = CountDownLatch(1)
        val finalJobDone = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = true).apply {
                pass1Handler = { req -> listOf(cand("长句${req.rawCode.length}", "chang ju", -1.5f, req.rawCode.length)) }
                neuralHandler = { req ->
                    neuralCodes.add(req.rawCode)
                    if (req.rawCode.length == 2) {
                        firstJobEntered.countDown()
                        releaseFirstJob.await(2, TimeUnit.SECONDS)
                    }
                    if (req.rawCode.length == 20) finalJobDone.countDown()
                    listOf(cand("神经${req.rawCode.length}", "shen jing", -0.8f, req.rawCode.length))
                }
            }
            val v2 = Flypy14NativeEngineV2(
                gateway = gw,
                typingNeuralDispatcher = { r -> executor.execute(r) },
                singleFrameFusionWindowMs = 0L
            ).apply {
                isBaseLexiconReady = true
                precedingContextProvider = { beforeCalls.incrementAndGet(); "今天去参观故宫" }
                afterContextProvider = { afterCalls.incrementAndGet(); "门票需要预约" }
                targetPackageProvider = { "com.example.chat" }
            }

            // First 2 keys start the slow L1 job on worker thread
            v2.onKey(KeyInput.CharKey('B'))
            v2.onKey(KeyInput.CharKey('U'))
            assertTrue("First even keystroke should start L1 job", firstJobEntered.await(2, TimeUnit.SECONDS))

            // Type 18 more keys (total 20 keys = 10 syllables) while worker is busy with key 2
            for (ch in "CUDCCElUJUDmBGJBEU") {
                v2.onKey(KeyInput.CharKey(ch))
            }
            releaseFirstJob.countDown()
            assertTrue("Latest 20-key L1 job should complete", finalJobDone.await(2, TimeUnit.SECONDS))

            // 1. Odd key lengths must NEVER invoke decodeNeuralBeam
            assertTrue("All neural calls must be on even syllable boundaries: $neuralCodes", neuralCodes.all { it.length % 2 == 0 })
            // 2. Intermediate queued keys (4, 6, 8, ..., 18) must be collapsed to ONLY latest (20)
            assertEquals(listOf("BU", "BUCUDCCElUJUDmBGJBEU"), neuralCodes.toList())
            // 3. Per-composition Binder IPC context cache avoids re-querying providers on keys 2..20
            assertEquals(1, beforeCalls.get())
            assertEquals(1, afterCalls.get())
            assertEquals(1, gw.sessionUpdates.size)
        } finally {
            releaseFirstJob.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun nativeEngineV2_emitsMultiSyllablePinyinOptions_supportsFinalToggle_andPartialSingleCharCommit() {
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = { req ->
                when {
                    req.rawCode == "BUZD" && req.lockedPrefixPinyin == "ni zai" -> listOf(
                        cand("你在", "ni zai", -1.0f, consumed = 4),
                        cand("你", "ni", -1.5f, consumed = 2),
                        cand("尼", "ni", -1.6f, consumed = 2)
                    )
                    req.rawCode == "ZD" && req.lockedPrefixPinyin == "zai" -> listOf(
                        cand("在", "zai", -0.9f, consumed = 2),
                        cand("再", "zai", -1.0f, consumed = 2)
                    )
                    else -> listOf(
                        cand("你在", "ni zai", -1.0f, consumed = 4),
                        cand("不在", "bu zai", -1.2f, consumed = 4)
                    )
                }
            }
        }
        val v2 = Flypy14NativeEngineV2(gateway = gw, typingNeuralDispatcher = null).apply {
            isBaseLexiconReady = true
        }
        for (ch in "BUZD") v2.onKey(KeyInput.CharKey(ch))
        val opts = v2.state.value.t9Syllables
        assertTrue("V2 should emit multi-syllable combo option: $opts", "ni zai" in opts)

        // Picking final-segment multi-syllable combo highlights it (reversible via browseSyllable(""))
        v2.pickFlypy14Reading("ni zai")
        assertEquals("ni zai", v2.state.value.activeSyllable)
        assertEquals(listOf("你在", "你", "尼"), v2.state.value.candidates.map { it.text })

        // Tapping active reading again cancels filter cleanly back to unfiltered
        v2.browseSyllable("")
        assertEquals("", v2.state.value.activeSyllable)

        // Re-pick "ni zai", then pick single char "你" -> partially commits "你" & keeps "zai" locked!
        v2.pickFlypy14Reading("ni zai")
        val partial = v2.select(1)
        assertEquals(EngineResult.Consumed, partial)
        assertEquals("ZD", v2.state.value.rawCode)
        assertEquals(listOf("zai"), v2.state.value.lockedSyllables)
        assertEquals("zai", gw.pass1Requests.last().lockedPrefixPinyin)
        val committed = v2.select(1)
        assertEquals(EngineResult.Commit("你再", remainComposing = false), committed)
    }

    @Test
    fun undoDeletedText_forwardsUndoRejectionAndTdat2HeaderRefreshDetectsSameLengthUpgrade() {
        val gw = FakeV2Gateway(nativeLoaded = true, neuralLoaded = false).apply {
            pass1Handler = {
                listOf(cand("商旅酒店", "shang lv jiu dian", -1.0f, consumed = 8))
            }
        }
        val v2 = Flypy14NativeEngineV2(gateway = gw, typingNeuralDispatcher = null).apply {
            isBaseLexiconReady = true
        }
        for (ch in "UGlCJQDm") v2.onKey(KeyInput.CharKey(ch))
        v2.select(0)
        v2.onUndoDeletedText("商旅酒店")
        assertTrue("Undo must forward negative rejection even without userMemory", "商旅酒店" in gw.undoRejections)

        val f = tempFolder.newFile("base_v2.tdat")
        val hdr1 = ByteArray(64) { i -> (i + 1).toByte() }
        val hdr2 = hdr1.copyOf().also { it[40] = 0x7F }
        f.writeBytes(hdr1 + ByteArray(64))
        assertFalse("Identical 64-byte TDAT2 header should skip copy",
            com.typefree.ime.ime.engine.v2.Tdat2DeltaWriter.needsBaseAssetRefresh(f, hdr1))
        assertTrue("Changed 64-byte TDAT2 header with same file length must trigger refresh",
            com.typefree.ime.ime.engine.v2.Tdat2DeltaWriter.needsBaseAssetRefresh(f, hdr2))
    }
}
