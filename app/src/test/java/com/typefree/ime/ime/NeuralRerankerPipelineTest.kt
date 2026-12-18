package com.typefree.ime.ime

import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.InMemoryKeyValueStore
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SecretCipher
import com.typefree.ime.data.SecretVault
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.NeuralBeamDecoder
import com.typefree.ime.ime.engine.NeuralModelPreset
import com.typefree.ime.ime.engine.NeuralRerankerPolicy
import com.typefree.ime.ime.engine.NeuralSentenceScorer
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.NeuralBeamCandidate
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NeuralRerankerPipelineTest {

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

    private fun buildValidSafetensorsPayload(bodyBytes: Int = 2048): ByteArray {
        val headerJson = """{"__metadata__":{"format":"chinese-ime-lm","version":"1","precision":"int8"}}"""
            .toByteArray(Charsets.UTF_8)
        val out = ByteArray(8 + headerJson.size + bodyBytes)
        ByteBuffer.wrap(out, 0, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(headerJson.size.toLong())
        headerJson.copyInto(out, destinationOffset = 8)
        for (i in 0 until bodyBytes) {
            out[8 + headerJson.size + i] = ((i * 7 + 13) and 0x7F).toByte()
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun neuralPresets_haveVerifiedApache2MetadataAndSha256() {
        val presets = RimeDataManager.NEURAL_MODEL_PRESETS
        assertEquals(2, presets.size)
        val shaRegex = Regex("^[0-9a-f]{64}$")
        for (p in presets) {
            assertTrue("Preset ${p.id} must be HTTPS", p.url.startsWith("https://"))
            assertTrue("Preset ${p.id} must have valid 64-hex SHA-256", shaRegex.matches(p.expectedSha256))
            assertTrue("Preset ${p.id} must have positive expectedBytes", p.expectedBytes > 1_000_000L)
            assertTrue("Preset ${p.id} must include Apache-2.0 attribution", p.attribution.contains("Apache-2.0"))
        }
        assertEquals(NeuralRerankerPolicy.MODEL_ID_RERANK_6X256, NeuralRerankerPolicy.recommendedPreset().id)
        assertEquals(8_420_392L, NeuralRerankerPolicy.recommendedPreset().expectedBytes)
    }

    @Test
    fun neuralSentenceGating_promotesBetterFullSentenceAndPreservesExactRimeIndex() {
        // Real user pain-point cases:
        // Rime rank 0 = "他开心的小了" (sentence), rank 1 = "他开心地笑了" (sentence), rank 2 = "他开心" (partial)
        val cands = listOf(
            FlypyCandidate("他开心的小了"),
            FlypyCandidate("他开心地笑了"),
            FlypyCandidate("他开心"),
            FlypyCandidate("他")
        )
        val meta = listOf(
            RimeCandidate("他开心的小了", isSentence = true, isFullCoverage = true),
            RimeCandidate("他开心地笑了", isSentence = true, isFullCoverage = true),
            RimeCandidate("他开心", isSentence = false, isFullCoverage = false),
            RimeCandidate("他", isSentence = false, isFullCoverage = false)
        )
        val mockScorer = NeuralSentenceScorer { _, sentences ->
            FloatArray(sentences.size) { idx ->
                when (sentences[idx]) {
                    "他开心地笑了" -> -3.431f
                    "他开心的小了" -> -5.056f
                    else -> -6.0f
                }
            }
        }

        val reranker = CandidateContextReranker()
        val out = reranker.rerank(
            rimeCandidates = cands,
            rimeCandidateMeta = meta,
            neuralScorer = mockScorer
        )
        assertEquals("他开心地笑了", out[0].candidate.text)
        assertEquals(1, out[0].originalRimeIndex)
        assertEquals("他开心的小了", out[1].candidate.text)
        assertEquals(0, out[1].originalRimeIndex)
        // Partial prefix slots untouched in original positions
        assertEquals("他开心", out[2].candidate.text)
        assertEquals(2, out[2].originalRimeIndex)
    }

    @Test
    fun neuralSentenceGating_strictlyNeverOverridesTrustedDictionaryHitsOrFixedOrder() {
        val scorerInvoked = AtomicBoolean(false)
        val guardScorer = NeuralSentenceScorer { _, sentences ->
            scorerInvoked.set(true)
            FloatArray(sentences.size) { idx -> idx.toFloat() }
        }

        val reranker = CandidateContextReranker()

        // Case 1: Rank 0 is an exact dictionary hit (isSentence = false, isFullCoverage = true) -> MUST NOT invoke neural reranker!
        val dictHitOut = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("卡皮巴拉"), FlypyCandidate("卡皮把拉")),
            rimeCandidateMeta = listOf(
                RimeCandidate("卡皮巴拉", isSentence = false, isFullCoverage = true),
                RimeCandidate("卡皮把拉", isSentence = true, isFullCoverage = true)
            ),
            neuralScorer = guardScorer
        )
        assertFalse("Neural reranker must never override exact dictionary hits", scorerInvoked.get())
        assertEquals("卡皮巴拉", dictHitOut[0].candidate.text)

        // Case 2: Fixed candidate order enabled -> MUST NOT invoke neural reranker!
        val fixedOut = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("牙龈的也太贵了吧"), FlypyCandidate("他挑的也太好了吧")),
            rimeCandidateMeta = listOf(
                RimeCandidate("牙龈的也太贵了吧", isSentence = true, isFullCoverage = true),
                RimeCandidate("他挑的也太好了吧", isSentence = true, isFullCoverage = true)
            ),
            isFixedCandidateOrder = true,
            neuralScorer = guardScorer
        )
        assertFalse("Neural reranker must skip when fixed candidate order is enabled", scorerInvoked.get())
        assertEquals("牙龈的也太贵了吧", fixedOut[0].candidate.text)
    }

    @Test
    fun flypy14Engine_wiresNeuralRerankerAndSelectsExactNativeRimeIndex() {
        val snapshot = RimeContextSnapshot(
            preedit = "TA TB DE TE TD GC lE BA",
            rawInput = "TATBDETETDGClEBA",
            candidates = listOf(
                RimeCandidate("牙龈的也太贵了吧", "ya yin de ye tai gui le ba", isSentence = true, isFullCoverage = true),
                RimeCandidate("牙龈的也太好了吧", "ya yin de ye tai hao le ba", isSentence = true, isFullCoverage = true),
                RimeCandidate("他挑的也太好了吧", "ta tiao de ye tai hao le ba", isSentence = true, isFullCoverage = true),
                RimeCandidate("牙龈", "ya yin", isSentence = false, isFullCoverage = false)
            )
        )
        val fakeClient = FakeRimeClient { snapshot }
        val engine = RimeInputEngine(
            rimeBridge = fakeClient,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, sentences ->
                FloatArray(sentences.size) { i ->
                    when (sentences[i]) {
                        "他挑的也太好了吧" -> -4.154f
                        "牙龈的也太好了吧" -> -4.986f
                        "牙龈的也太贵了吧" -> -5.100f
                        else -> -6.0f
                    }
                }
            }
        )

        engine.onKey(KeyInput.CharKey('T'))
        val cands = engine.state.value.candidates
        assertTrue(cands.isNotEmpty())
        assertEquals("他挑的也太好了吧", cands[0].text)

        // Selecting promoted slot 0 must forward exact original Rime index 2
        engine.select(0)
        assertEquals(2, fakeClient.lastSelectedIndex)
    }

    @Test
    fun downloadNeuralModel_verifiesHeaderSha256ResumesVia206AndCleansUp() {
        val payload = buildValidSafetensorsPayload(4096)
        val expectedSha = sha256Hex(payload)
        val receivedRanges = mutableListOf<String?>()
        val octetStream = "application/octet-stream".toMediaType()

        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val range = req.header("Range")
                receivedRanges.add(range)
                if (range != null && range.startsWith("bytes=")) {
                    val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                    val slice = payload.copyOfRange(start, payload.size)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("ETag", "\"neural-v1\"")
                        .header("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                        .body(slice.toResponseBody(octetStream))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", "\"neural-v1\"")
                        .body(payload.toResponseBody(octetStream))
                        .build()
                }
            }
            .build()

        val tempRoot = Files.createTempDirectory("typefree_neural_dl_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, FakeRimeClient())

            // 1. HTML masquerading as safetensors -> rejected
            val html = "<html><body>404 Not Found</body></html>".repeat(40).toByteArray(Charsets.UTF_8)
            try {
                manager.installNeuralModelFromStreamSync(
                    modelId = "rerank-6x256",
                    inputStream = ByteArrayInputStream(html),
                    expectedBytes = html.size.toLong()
                )
                fail("Expected invalid safetensors header rejection")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("文件头"))
            }
            assertNull(manager.installedNeuralModelId())

            // 2. Partial download resume via HTTP 206 + exact SHA-256 verification
            val preset = NeuralModelPreset(
                id = "rerank-6x256",
                displayName = "轻量神经测试",
                sizeLabel = "4 KB",
                subtitle = "test",
                url = "https://mock.local/rerank-6x256.safetensors",
                expectedBytes = payload.size.toLong(),
                expectedSha256 = expectedSha
            )
            val half = payload.size / 2
            File(sharedDir, "rerank-6x256.safetensors.part").writeBytes(payload.copyOfRange(0, half))
            File(sharedDir, "rerank-6x256.safetensors.part.meta").writeText("${payload.size}\n\"neural-v1\"\n", Charsets.UTF_8)
            val partial = manager.neuralPartialProgress(preset)
            assertNotNull(partial)
            assertEquals(0.5f, partial!!, 0.02f)

            val ready = runBlocking { manager.downloadNeuralModel(preset, httpClient = mockHttp) }
            assertTrue(ready is RimeDeploymentState.Ready)
            assertEquals("rerank-6x256", (ready as RimeDeploymentState.Ready).activeNeuralModelId)
            assertEquals("rerank-6x256", manager.installedNeuralModelId())
            assertEquals("bytes=$half-", receivedRanges.firstOrNull())
            assertFalse(File(sharedDir, "rerank-6x256.safetensors.part").exists())

            // 3. Uninstall removes file cleanly
            val afterRemove = manager.removeNeuralModelSync()
            assertNull((afterRemove as RimeDeploymentState.Ready).activeNeuralModelId)
            assertNull(manager.installedNeuralModelId())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun oralGuardDict_existsAndMountsIntoRimeIceDictYaml() {
        val oralGuard = listOf(
            File("src/main/assets/rime/cn_dicts/oral_guard.dict.yaml"),
            File("app/src/main/assets/rime/cn_dicts/oral_guard.dict.yaml")
        ).firstOrNull { it.isFile }
        assertTrue("Built-in oral_guard.dict.yaml must exist", oralGuard != null && oralGuard.length() > 1_000L)
        val text = oralGuard!!.readText(Charsets.UTF_8)
        assertTrue(text.contains("他挑\tta tiao\t"))
        assertTrue(text.contains("开心地\tkai xin de\t"))
        assertTrue(text.contains("笑了\txiao le\t"))
        assertTrue(text.contains("太好了\ttai hao le\t"))

        val tempRoot = Files.createTempDirectory("typefree_oral_guard_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val cnDicts = File(sharedDir, "cn_dicts").apply { mkdirs() }
            File(cnDicts, "8105.dict.yaml").writeText("---\nname: 8105\n...\n", Charsets.UTF_8)
            File(cnDicts, "base.dict.yaml").writeText("---\nname: base\n...\n", Charsets.UTF_8)
            oralGuard.copyTo(File(cnDicts, "oral_guard.dict.yaml"), overwrite = true)

            val manager = RimeDataManager(sharedDir, userDir, FakeRimeClient())
            manager.syncRimeIceDictYaml()
            val yaml = File(sharedDir, "rime_ice.dict.yaml").readText(Charsets.UTF_8)
            assertTrue("rime_ice.dict.yaml must import cn_dicts/oral_guard", yaml.contains("- cn_dicts/oral_guard"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun flypy14SlotCharIndex_resolvesBundled8105ForNivudeyetdyrleAndLockedSyllables() {
        val dict8105 = listOf(
            File("src/main/assets/rime/cn_dicts/8105.dict.yaml"),
            File("app/src/main/assets/rime/cn_dicts/8105.dict.yaml")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled 8105.dict.yaml must exist", dict8105)

        val index = Flypy14SlotCharIndex()
        dict8105!!.bufferedReader(Charsets.UTF_8).use { reader ->
            index.loadFromLines(reader.lineSequence())
        }
        assertTrue(index.isLoaded)

        // 14-key "nivudeyetdyrle" -> BU CU DE TE TD TE lE (7 syllables)
        val slots = index.resolveSlotsForRawCode("BUCUDETETDTElE")
        assertNotNull(slots)
        assertEquals(7, slots!!.size)
        assertTrue(slots[0].contains('你'))
        assertTrue(slots[1].contains('住'))
        assertTrue(slots[2].contains('得') && slots[2].contains('的'))
        assertTrue(slots[3].contains('也'))
        assertTrue(slots[4].contains('太'))
        assertTrue(slots[5].contains('远'))
        assertTrue(slots[6].contains('了'))

        // Locked prefix syllable + ambiguous tail works cleanly
        val lockedSlots = index.resolveSlotsForRawCode("ni'CUDETETDTElE")
        assertNotNull(lockedSlots)
        assertEquals(7, lockedSlots!!.size)
        assertTrue(lockedSlots[0].contains('你'))
        assertFalse(lockedSlots[0].contains('不'))

        // Short (<3 syllables), odd-length mid-syllable, or semicolon commands return null
        assertNull(index.resolveSlotsForRawCode("BUCU"))
        assertNull(index.resolveSlotsForRawCode("BUCUD"))
        assertNull(index.resolveSlotsForRawCode(";sd"))
    }

    @Test
    fun flypy14BeamFusion_rescuesRimeMissedSentencePreservesRimeIndexAndCommitsDirectly() {
        // Exact user-reported failure on 14-key "nivudeyetdyrle":
        // Rime Poet pruned "你住得也太远了" completely and only returned "不住的.../不知的...".
        val snapshot = RimeContextSnapshot(
            preedit = "BU CU DE TE TD TE lE",
            rawInput = "BUCUDETETDTElE",
            candidates = listOf(
                RimeCandidate("不住的也太远了", "bu zhu de ye tai yuan le", isSentence = true, isFullCoverage = true),
                RimeCandidate("不知的也太远了", "bu zhi de ye tai yuan le", isSentence = true, isFullCoverage = true),
                RimeCandidate("不住的也太原了", "bu zhu de ye tai yuan le", isSentence = true, isFullCoverage = true),
                RimeCandidate("不知的也太原了", "bu zhi de ye tai yuan le", isSentence = true, isFullCoverage = true),
                RimeCandidate("不住", "bu zhu", isSentence = false, isFullCoverage = false)
            )
        )
        val fakeClient = FakeRimeClient { snapshot }
        val index = Flypy14SlotCharIndex()
        index.loadFromLines(
            sequenceOf(
                "---", "name: test", "...",
                "你\tni\t1422192", "不\tbu\t2985809",
                "住\tzhu\t2114870", "知\tzhi\t4397165",
                "的\tde\t76938354", "得\tde\t7186260",
                "也\tye\t9508702", "太\ttai\t1962845",
                "远\tyuan\t1319096", "原\tyuan\t1473346",
                "了\tle\t3481243"
            )
        )

        val observedSlotCounts = mutableListOf<Int>()
        val mockBeamDecoder = NeuralBeamDecoder { _, slotLists ->
            observedSlotCounts.add(slotLists.size)
            if (slotLists.size == 7) {
                listOf(
                    NeuralBeamCandidate("你住的也太远了", -3.3102f),
                    NeuralBeamCandidate("你住得也太远了", -3.5215f),
                    NeuralBeamCandidate("不住的也太远了", -4.1267f)
                )
            } else {
                emptyList()
            }
        }
        val mockScorer = NeuralSentenceScorer { _, sentences ->
            FloatArray(sentences.size) { i ->
                when (sentences[i]) {
                    "不知的也太远了" -> -4.5451f
                    "不住的也太原了" -> -4.8020f
                    "不知的也太原了" -> -5.3188f
                    else -> -6.0f
                }
            }
        }

        val engine = RimeInputEngine(
            rimeBridge = fakeClient,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = mockScorer,
            neuralBeamDecoder = mockBeamDecoder,
            flypy14SlotCharIndex = index
        )

        for (ch in "BUCUDETETDTElE") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        assertEquals(listOf(3, 4, 5, 6, 7), observedSlotCounts)
        val cands = engine.state.value.candidates
        assertTrue(cands.size >= 5)
        assertEquals("你住的也太远了", cands[0].text)
        assertEquals("你住得也太远了", cands[1].text)
        // Shorter word "不住" surfaces immediately after Top-2 full sentences instead of being buried behind 4+ sentences
        assertEquals("不住", cands[2].text)
        assertEquals("不住的也太远了", cands[3].text)

        // Selecting rescued synthetic beam candidate commits text cleanly without calling Rime index
        val res = engine.select(1)
        assertTrue(res is EngineResult.Commit)
        assertEquals("你住得也太远了", (res as EngineResult.Commit).text)
        assertEquals(-1, fakeClient.lastSelectedIndex)

        // Re-type and select Rime-overlapping overflow sentence ("不住的也太远了" at slot 3) -> preserves exact Rime index 0!
        for (ch in "BUCUDETETDTElE") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        engine.select(3)
        assertEquals(0, fakeClient.lastSelectedIndex)
    }

    @Test
    fun flypy14BeamFusion_neverOverridesExactDictHitOrFixedOrder() {
        val beamCalled = AtomicBoolean(false)
        val guardBeam = NeuralBeamDecoder { _, _ ->
            beamCalled.set(true)
            listOf(NeuralBeamCandidate("你住得也太远了", -3.0f))
        }
        val reranker = CandidateContextReranker()

        // Exact dictionary hit at rank 0 -> beam MUST NOT run
        val dictOut = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("卡皮巴拉"), FlypyCandidate("卡皮把拉")),
            rimeCandidateMeta = listOf(
                RimeCandidate("卡皮巴拉", isSentence = false, isFullCoverage = true),
                RimeCandidate("卡皮把拉", isSentence = true, isFullCoverage = true)
            ),
            beamSlotCharLists = listOf("卡", "皮", "巴", "拉"),
            neuralBeamDecoder = guardBeam
        )
        assertFalse("Beam decoder must never override exact dictionary hits", beamCalled.get())
        assertEquals("卡皮巴拉", dictOut[0].candidate.text)

        // Fixed candidate order -> beam MUST NOT run
        val fixedOut = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("不住的也太远了")),
            rimeCandidateMeta = listOf(RimeCandidate("不住的也太远了", isSentence = true, isFullCoverage = true)),
            isFixedCandidateOrder = true,
            beamSlotCharLists = listOf("你", "住", "得", "也", "太", "远", "了"),
            neuralBeamDecoder = guardBeam
        )
        assertFalse("Beam decoder must skip when fixed candidate order is enabled", beamCalled.get())
        assertEquals("不住的也太远了", fixedOut[0].candidate.text)
    }

    @Test
    fun fuseBeamAndRimeSentences_capsMissingRimeScoringToTop2() {
        val scoredMissingCounts = mutableListOf<Int>()
        val reranker = CandidateContextReranker()
        val rimeCands = listOf("句甲", "句乙", "句丙", "句丁", "句戊", "句己").map { FlypyCandidate(it) }
        val rimeMeta = rimeCands.map { RimeCandidate(it.text, isSentence = true, isFullCoverage = true) }

        val out = reranker.rerank(
            rimeCandidates = rimeCands,
            rimeCandidateMeta = rimeMeta,
            beamSlotCharLists = listOf("大", "头", "儿", "子", "小", "头", "爸", "爸"),
            neuralBeamDecoder = NeuralBeamDecoder { _, _ ->
                listOf(NeuralBeamCandidate("大头儿子心头那那", -3.9f))
            },
            neuralScorer = NeuralSentenceScorer { _, missing ->
                scoredMissingCounts.add(missing.size)
                FloatArray(missing.size) { i -> if (i == 0) -3.1f else -4.5f }
            }
        )
        assertEquals(listOf(CandidateContextReranker.MAX_FUSED_MISSING_RIME_SENTENCES), scoredMissingCounts)
        // Top Rime sentence ("句甲" scored -3.1f) still beats beam (-3.9f) and preserves originalRimeIndex 0
        assertEquals("句甲", out[0].candidate.text)
        assertEquals(0, out[0].originalRimeIndex)
    }

    @Test
    fun asyncNeuralDispatch_returnsImmediatelySupersedesStaleAndSpaceCommitsNeuralTop1() {
        val snapshot = RimeContextSnapshot(
            preedit = "BU CU DE TE TD TE lE",
            rawInput = "BUCUDETETDTElE",
            candidates = listOf(
                RimeCandidate("不住的也太远了", "bu zhu de ye tai yuan le", isSentence = true, isFullCoverage = true),
                RimeCandidate("不知的也太远了", "bu zhi de ye tai yuan le", isSentence = true, isFullCoverage = true)
            )
        )
        val fakeClient = FakeRimeClient { snapshot }
        val index = Flypy14SlotCharIndex()
        index.loadFromLines(
            sequenceOf(
                "---", "name: test", "...",
                "你\tni\t1422192", "不\tbu\t2985809",
                "住\tzhu\t2114870", "知\tzhi\t4397165",
                "的\tde\t76938354", "得\tde\t7186260",
                "也\tye\t9508702", "太\ttai\t1962845",
                "远\tyuan\t1319096", "了\tle\t3481243"
            )
        )

        val pendingQueue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val asyncCallbacks = AtomicInteger(0)
        val beamCalls = AtomicInteger(0)
        val engine = RimeInputEngine(
            rimeBridge = fakeClient,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, sents -> FloatArray(sents.size) { -4.5f } },
            neuralBeamDecoder = NeuralBeamDecoder { _, slots ->
                beamCalls.incrementAndGet()
                if (slots.size == 7) {
                    listOf(NeuralBeamCandidate("你住的也太远了", -3.31f))
                } else {
                    emptyList()
                }
            },
            flypy14SlotCharIndex = index,
            neuralAsyncDispatcher = { task -> pendingQueue.add(task) }
        )
        engine.onAsyncCandidatesUpdated = { asyncCallbacks.incrementAndGet() }

        for (ch in "BUCUDETETDTElE") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        // Immediately after typing (before background worker runs), UI already shows Rime's immediate candidate with 0 neural calls!
        assertEquals(0, beamCalls.get())
        assertEquals("不住的也太远了", engine.state.value.candidates[0].text)

        // Drain all queued tasks in a worker thread while Space waits safely on the latest generation
        val worker = Thread {
            while (true) {
                val r = pendingQueue.poll() ?: break
                r.run()
            }
        }
        worker.start()

        val spaceRes = engine.onKey(KeyInput.Space)
        worker.join(2_000)

        assertTrue(spaceRes is EngineResult.Commit)
        assertEquals("你住的也太远了", (spaceRes as EngineResult.Commit).text)
        // Stale intermediate tasks (len 3..6) were skipped; only latest len=7 ran!
        assertEquals(1, beamCalls.get())
        assertTrue(asyncCallbacks.get() >= 1)
    }

    @Test
    fun slashKeyWhenIdle_commitsLiteralSlashDirectlyInFlypy14AndFullPinyin() {
        for (scheme in listOf(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14, InputScheme.RIME_PINYIN)) {
            val engine = RimeInputEngine(
                rimeBridge = FakeRimeClient(),
                initialScheme = scheme
            )
            val res = engine.onKey(KeyInput.CharKey('/'))
            assertTrue("Expected literal '/' commit for $scheme", res is EngineResult.Commit)
            assertEquals("/", (res as EngineResult.Commit).text)
            assertFalse("Idle '/' must not enter snippet composing mode", engine.isComposing)
        }
    }

    @Test
    fun updateSettings_skipsSecretVaultEncryptionWhenOnlyNonSecretUiFieldsChange() {
        val encryptCalls = AtomicInteger(0)
        val countingCipher = object : SecretCipher {
            override fun encrypt(plainText: String): String {
                encryptCalls.incrementAndGet()
                return "enc:$plainText"
            }

            override fun decrypt(cipherText: String): String = cipherText.removePrefix("enc:")
        }
        val vault = SecretVault(store = InMemoryKeyValueStore(), cipher = countingCipher)
        val repo = AppRepository(
            appContext = null,
            publicStore = InMemoryKeyValueStore(),
            secretVault = vault
        )

        // Seed an API key -> triggers secret vault encryption once
        repo.updateSettings { it.copy(llmConfig = it.llmConfig.copy(apiKey = "sk-test-12345")) }
        val afterSecretSave = encryptCalls.get()
        assertTrue("Secret update must encrypt API key", afterSecretSave >= 1)

        // Toggling CN/EN (`lastQwertyIsChinese`) -> MUST NOT trigger any Keystore cipher encryption!
        repo.updateSettings { it.copy(lastQwertyIsChinese = !it.lastQwertyIsChinese) }
        repo.updateSettings { it.copy(lastQwertyIsChinese = !it.lastQwertyIsChinese) }
        assertEquals(
            "Non-secret UI toggles must skip Keystore encryption completely",
            afterSecretSave,
            encryptCalls.get()
        )
    }

    @Test
    fun rimeInputEngine_usesLowLatencyInitialPageSizeAndExpandsOnDemand() {
        val fakeClient = FakeRimeClient()
        val engine = RimeInputEngine(
            rimeBridge = fakeClient,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
        )
        assertEquals(24, RimeInputEngine.DEFAULT_PAGE_SIZE)
        engine.clear()
        assertEquals(24, fakeClient.pageSize)

        engine.requestMoreCandidates(60)
        assertEquals(60, fakeClient.pageSize)
    }

    @Test
    fun candidateContextReranker_capsFrontSentencesAndPromotesAccessibleSingleCharsWithExactRimeIndex() {
        val reranker = CandidateContextReranker()
        val rimeMeta = listOf(
            RimeCandidate("今天天气真好", isSentence = true, isFullCoverage = true),
            RimeCandidate("今天天气真豪", isSentence = true, isFullCoverage = true),
            RimeCandidate("今天天气真号", isSentence = true, isFullCoverage = true),
            RimeCandidate("今天天气针好", isSentence = true, isFullCoverage = true),
            RimeCandidate("今天天气", isSentence = false, isFullCoverage = false),
            RimeCandidate("今天", isSentence = false, isFullCoverage = false),
            RimeCandidate("进天", isSentence = false, isFullCoverage = false),
            RimeCandidate("金田", isSentence = false, isFullCoverage = false),
            RimeCandidate("今", isSentence = false, isFullCoverage = false),
            RimeCandidate("进", isSentence = false, isFullCoverage = false)
        )
        val cands = rimeMeta.map { FlypyCandidate(it.text) }

        val out = reranker.rerank(
            rimeCandidates = cands,
            rimeCandidateMeta = rimeMeta
        )
        // Front full-coverage sentences capped at 2, followed immediately by words, then top 2 single chars at indices 4..5
        assertEquals("今天天气真好", out[0].candidate.text)
        assertEquals(0, out[0].originalRimeIndex)
        assertEquals("今天天气真豪", out[1].candidate.text)
        assertEquals(1, out[1].originalRimeIndex)
        assertEquals("今天天气", out[2].candidate.text)
        assertEquals(4, out[2].originalRimeIndex)
        assertEquals("今天", out[3].candidate.text)
        assertEquals(5, out[3].originalRimeIndex)
        assertEquals("今", out[4].candidate.text)
        assertEquals(8, out[4].originalRimeIndex)
        assertEquals("进", out[5].candidate.text)
        assertEquals(9, out[5].originalRimeIndex)

        // Fixed candidate order must remain strictly untouched
        val fixed = reranker.rerank(
            rimeCandidates = cands,
            rimeCandidateMeta = rimeMeta,
            isFixedCandidateOrder = true
        )
        assertEquals(cands.map { it.text }, fixed.map { it.candidate.text })
    }

    @Test
    fun longSentenceBeamFallback_rescues12SyllableSentenceEvenWhenRimeFlagsUserPhraseAndProtectsShortHotwords() {
        val reranker = CandidateContextReranker()
        val beamCalls = AtomicInteger(0)
        val mockBeam = NeuralBeamDecoder { _, slots ->
            beamCalls.incrementAndGet()
            if (slots.size == 12) {
                listOf(
                    NeuralBeamCandidate("完全不知道这个人在说什么", -2.21f),
                    NeuralBeamCandidate("完全不知道这个人在说甚么", -2.84f)
                )
            } else {
                listOf(NeuralBeamCandidate("文集二", -4.0f))
            }
        }
        val mockScorer = NeuralSentenceScorer { _, missing ->
            FloatArray(missing.size) { -3.06f }
        }

        // Case 1: 3-char exact hotword (`文吉儿`) flagged as non-sentence -> MUST remain 100% protected!
        val hotwordOut = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("文吉儿"), FlypyCandidate("文集二")),
            rimeCandidateMeta = listOf(
                RimeCandidate("文吉儿", isSentence = false, isFullCoverage = true),
                RimeCandidate("文集二", isSentence = true, isFullCoverage = true)
            ),
            beamSlotCharLists = listOf("文", "吉", "儿"),
            neuralBeamDecoder = mockBeam,
            neuralScorer = mockScorer
        )
        assertEquals(0, beamCalls.get())
        assertEquals("文吉儿", hotwordOut[0].candidate.text)

        // Case 2: 12-syllable sentence `完全不知到这个人在说什么` even if Rime flagged it `'F'` (user_phrase/completion)
        // instead of `'S'` -> MUST still trigger neural beam rescue and rank `完全不知道这个人在说什么` #1!
        val twelveSlots = listOf("完", "全", "不", "知", "道到", "这", "个", "人", "在", "说", "什", "么")
        val longOut = reranker.rerank(
            rimeCandidates = listOf(
                FlypyCandidate("完全不知到这个人在说什么"),
                FlypyCandidate("完全不知道")
            ),
            rimeCandidateMeta = listOf(
                RimeCandidate("完全不知到这个人在说什么", isSentence = false, isFullCoverage = true),
                RimeCandidate("完全不知道", isSentence = false, isFullCoverage = false)
            ),
            beamSlotCharLists = twelveSlots,
            neuralBeamDecoder = mockBeam,
            neuralScorer = mockScorer
        )
        assertEquals(1, beamCalls.get())
        assertEquals("完全不知道这个人在说什么", longOut[0].candidate.text)
    }

    @Test
    fun flypy14AndFlypy26Engines_supportLazySelfHealingAndBeamDecodeOn12Syllables() {
        val index = Flypy14SlotCharIndex()
        val miniDict = sequenceOf(
            "---", "name: 8105", "...",
            "完\twan\t1000", "全\tquan\t1000", "不\tbu\t2000", "知\tzhi\t2000",
            "到\tdao\t3000", "道\tdao\t2000", "这\tzhe\t2000", "个\tge\t2000",
            "人\tren\t2000", "在\tzai\t2000", "说\tshuo\t2000", "什\tshen\t2000", "么\tme\t2000"
        )
        val recoveryInvocations = AtomicInteger(0)

        for ((scheme, rawCode) in listOf(
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 to "QJQEBUCUDCCEGEEDZDUOUDmE",
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY to "wjqrbuvidcvegerfzduoufme"
        )) {
            val localIndex = Flypy14SlotCharIndex()
            val typedBuf = StringBuilder()
            val fakeClient = FakeRimeClient {
                val code = typedBuf.toString()
                if (code == rawCode) {
                    RimeContextSnapshot(
                        preedit = code,
                        rawInput = code,
                        candidates = listOf(
                            RimeCandidate("完全不知到这个人在说什么", isSentence = true, isFullCoverage = true),
                            RimeCandidate("完全不知道", isSentence = false, isFullCoverage = false)
                        )
                    )
                } else {
                    RimeContextSnapshot(
                        preedit = code,
                        rawInput = code,
                        candidates = listOf(RimeCandidate("完全", isSentence = false, isFullCoverage = true))
                    )
                }
            }
            val engine = RimeInputEngine(
                rimeBridge = fakeClient,
                initialScheme = scheme,
                neuralSentenceScorer = NeuralSentenceScorer { _, missing -> FloatArray(missing.size) { -3.06f } },
                neuralBeamDecoder = NeuralBeamDecoder { _, slots ->
                    if (slots.size == 12) {
                        listOf(NeuralBeamCandidate("完全不知道这个人在说什么", -2.21f))
                    } else {
                        emptyList()
                    }
                },
                flypy14SlotCharIndex = localIndex
            )
            engine.ensureNeuralReady = {
                recoveryInvocations.incrementAndGet()
                localIndex.loadFromLines(miniDict)
            }

            // Type all 24 keys; lazy self-healing loads localIndex on first key and rescues 12-syllable sentence!
            for (ch in rawCode) {
                typedBuf.append(ch)
                engine.onKey(KeyInput.CharKey(ch))
            }
            assertTrue("Lazy recovery should load slot index for $scheme", localIndex.isLoaded)
            assertEquals("完全不知道这个人在说什么", engine.state.value.candidates.firstOrNull()?.text)
        }
        assertTrue(recoveryInvocations.get() >= 2)
    }

    @Test
    fun flypy14SlotCharIndex_attestedPolyphonePriorsDropZeroWeightAndPreserveProductiveReadings() {
        val dict8105 = File("src/main/assets/rime/cn_dicts/8105.dict.yaml")
        val dictBase = File("src/main/assets/rime/cn_dicts/base.dict.yaml")
        val resolved8105 = if (dict8105.isFile) dict8105 else File("app/src/main/assets/rime/cn_dicts/8105.dict.yaml")
        val resolvedBase = if (dictBase.isFile) dictBase else File("app/src/main/assets/rime/cn_dicts/base.dict.yaml")
        assertTrue("Bundled 8105.dict.yaml must exist", resolved8105.isFile)
        assertTrue("Bundled base.dict.yaml must exist", resolvedBase.isFile)

        val index = Flypy14SlotCharIndex()
        resolved8105.bufferedReader(Charsets.UTF_8).use { r -> index.loadFromLines(r.lineSequence()) }
        resolvedBase.bufferedReader(Charsets.UTF_8).use { r -> index.loadBaseAttestationFromLines(r.lineSequence()) }

        // 1. Unattested wt == 0 placeholder `家:jie:0` must be dropped from `JO` (jie/kuo)
        val (joChars, _) = index.charsAndPriorsForSlot('J', 'O')
        assertFalse("Unattested zero-weight 家(jie:0) must be dropped from JO", joChars.contains('家'))
        assertTrue("Valid 接(jie) must remain in JO", joChars.contains('接'))

        // 2. Unattested rare readings `折:she` (UE) and `车:ju` (JU) must receive soft penalty in [-2.5, -1.0]
        val (ueChars, uePriors) = index.charsAndPriorsForSlot('U', 'E')
        val zheIdx = ueChars.indexOf('折')
        val chuanIdx = ueChars.indexOf('串')
        assertTrue("串 must be present in UE", chuanIdx >= 0)
        assertEquals("Primary reading 串(chuan) must have 0 prior", 0f, uePriors[chuanIdx], 1e-6f)
        assertTrue("折(she) must remain decodable in UE with soft prior", zheIdx >= 0)
        assertTrue(
            "Unattested archaic 折(she) must be softly penalized, got ${uePriors[zheIdx]}",
            uePriors[zheIdx] <= -2.0f && uePriors[zheIdx] >= Flypy14SlotCharIndex.SOFT_PRIOR_FLOOR - 1e-5f
        )

        val (juChars, juPriors) = index.charsAndPriorsForSlot('J', 'U')
        val cheIdx = juChars.indexOf('车')
        val juIdx = juChars.indexOf('句')
        val geiIdx = juChars.indexOf('给')
        assertTrue("句 must be present in JU", juIdx >= 0)
        assertEquals("Primary reading 句(ju) must have 0 prior", 0f, juPriors[juIdx], 1e-6f)
        assertTrue("车(ju) must be softly penalized", cheIdx >= 0 && juPriors[cheIdx] <= -2.0f)
        // `给:ji` IS attested in base.dict.yaml (`自给自足`, `供给`), so it must NOT be penalized!
        assertTrue("Attested 给(ji) must remain in JU with 0 prior", geiIdx >= 0 && juPriors[geiIdx] == 0f)

        // 3. Attested wt == 1 reading `埋:man` (`埋怨` in base.dict.yaml) must NOT be dropped or penalized!
        val (mjChars, mjPriors) = index.charsAndPriorsForSlot('m', 'j')
        val maiIdx = mjChars.indexOf('埋')
        assertTrue("Attested 埋(man) must NOT be dropped", maiIdx >= 0)
        assertEquals("Attested 埋(man) must have 0 prior", 0f, mjPriors[maiIdx], 1e-6f)

        // 4. Productive polyphones `觉:jiao` (`睡觉`) and `乐:yue` (`音乐`) stay at 0 prior
        val (jnChars, jnPriors) = index.charsAndPriorsForSlot('J', 'B')
        val jueIdx = jnChars.indexOf('觉')
        assertTrue("Attested 觉(jiao) must stay unpenalized", jueIdx >= 0 && jnPriors[jueIdx] == 0f)
    }

    @Test
    fun fuseBeamAndRimeSentences_appliesExactLogZAndSlotPriorToBlockArchaicPolyphoneResurrection() {
        val reranker = CandidateContextReranker()
        // 12-syllable sentence: `可以直接打一串很长的句子` vs Rime archaic polyphone `可以直接打一折很长的句子`
        val target = "可以直接打一串很长的句子"
        val archaicRime = "可以直接打一折很长的句子"
        val slots = target.indices.map { i ->
            if (i == 6) "车串折" else target[i].toString()
        }
        val priors = target.indices.map { i ->
            if (i == 6) floatArrayOf(0f, 0f, -2.5f) else floatArrayOf(0f)
        }

        val rimeCands = listOf(
            FlypyCandidate(archaicRime, ""),
            FlypyCandidate("可以直接", "")
        )
        val rimeMeta = listOf(
            RimeCandidate(archaicRime, isSentence = true, isFullCoverage = true),
            RimeCandidate("可以直接", isSentence = false, isFullCoverage = false)
        )

        var exactCalled = false
        val scorer = object : NeuralSentenceScorer {
            override fun scoreSentences(precedingContext: String, sentences: List<String>): FloatArray {
                return FloatArray(sentences.size) { -3.50f } // raw unnormalized scale
            }

            override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray {
                exactCalled = true
                // Matches real rerank-6x256 exact logZ where archaic 折(-3.9133) beats 串(-3.9562) without prior!
                return FloatArray(sentences.size) { idx ->
                    if (sentences[idx] == archaicRime) -3.9133f else -4.10f
                }
            }
        }
        val decoder = object : NeuralBeamDecoder {
            override fun decodeSlots(precedingContext: String, slotCharLists: List<String>): List<NeuralBeamCandidate> =
                emptyList()

            override fun decodeSlotsWithPriors(
                precedingContext: String,
                slotCharLists: List<String>,
                slotPriors: List<FloatArray>?
            ): List<NeuralBeamCandidate> {
                assertTrue("Beam decoder must receive slotPriors", slotPriors != null && slotPriors.size == 12)
                return listOf(NeuralBeamCandidate(target, -3.9562f))
            }
        }

        val result = reranker.rerank(
            rimeCandidates = rimeCands,
            rimeCandidateMeta = rimeMeta,
            neuralScorer = scorer,
            beamSlotCharLists = slots,
            neuralBeamDecoder = decoder,
            beamSlotPriors = priors
        )

        assertTrue("Fusion must call scoreSentencesExact for missing Rime sentences", exactCalled)
        // archaicRime penalized by -2.5/12 = -0.2083 -> -4.1216 < target (-3.9562)
        assertEquals(target, result[0].candidate.text)
        assertEquals(archaicRime, result[1].candidate.text)
    }

    @Test
    fun flypy14SlotCharIndex_bridgeWordsDeduplicateAndRespectLockedSyllableBoundaries() {
        val dict8105 = File("src/main/assets/rime/cn_dicts/8105.dict.yaml")
        val dictBase = File("src/main/assets/rime/cn_dicts/base.dict.yaml")
        val resolved8105 = if (dict8105.isFile) dict8105 else File("app/src/main/assets/rime/cn_dicts/8105.dict.yaml")
        val resolvedBase = if (dictBase.isFile) dictBase else File("app/src/main/assets/rime/cn_dicts/base.dict.yaml")
        assertTrue(resolved8105.isFile)
        assertTrue(resolvedBase.isFile)

        val index = Flypy14SlotCharIndex()
        resolved8105.bufferedReader(Charsets.UTF_8).use { r -> index.loadFromLines(r.lineSequence()) }
        resolvedBase.bufferedReader(Charsets.UTF_8).use { r -> index.loadBaseAttestationFromLines(r.lineSequence()) }

        // 1. Key high-frequency 2-char words must appear; low-weight/non-dict pairs absent
        val gdug = index.bridgeWordsForSlotPair('G', 'D', 'U', 'G')
        assertTrue("GDUG must include 很长, got $gdug", gdug.contains("很长"))
        assertFalse("GDUG must not include non-dict 盖上", gdug.contains("盖上"))
        assertFalse("GDUG must not include non-dict 还剩", gdug.contains("还剩"))

        val juzu = index.bridgeWordsForSlotPair('J', 'U', 'Z', 'U')
        assertTrue("JUZU must include 句子, got $juzu", juzu.contains("句子"))
        assertFalse("JUZU must exclude sub-100k 机子", juzu.contains("机子"))

        val shuru = index.bridgeWordsForSlotPair('U', 'U', 'E', 'U')
        assertTrue("UUEU must include 输入, got $shuru", shuru.contains("输入"))

        val bozi = index.bridgeWordsForSlotPair('B', 'O', 'Z', 'U')
        assertTrue("BOZU must include 脖子, got $bozi", bozi.contains("脖子"))

        val daima = index.bridgeWordsForSlotPair('D', 'D', 'm', 'A')
        assertTrue("DDmA must include 代码, got $daima", daima.contains("代码"))

        // 2. Deduplication check on a slot pair whose base.dict.yaml has duplicate 2-char entries (`是谁`, `穿着`)
        val shishui = index.bridgeWordsForSlotPair('U', 'U', 'U', 'C')
        val words = shishui.chunked(2)
        assertEquals("Bridge words must be deduplicated", words.size, words.toSet().size)

        // 3. resolveBeamInputsForRawCode crosses `'` locked syllable boundaries cleanly
        val resolved = index.resolveBeamInputsForRawCode("vi'JODATUUEGDUGDEJUZU")
        assertTrue(resolved != null && resolved.slotCharLists.size == 10)
        assertEquals("", resolved!!.bridgeWords[0])
        assertTrue("Bridge across locked syllable must include 直接", resolved.bridgeWords[1].contains("直接"))
        assertTrue("Slot 6 bridge must include 很长", resolved.bridgeWords[6].contains("很长"))
        assertTrue("Slot 9 bridge must include 句子", resolved.bridgeWords[9].contains("句子"))

        // 4. CandidateContextReranker forwards beamBridgeWords into decodeSlotsWithPriorsAndBridges
        var capturedBridges: List<String>? = null
        val reranker = CandidateContextReranker()
        val decoder = object : NeuralBeamDecoder {
            override fun decodeSlots(precedingContext: String, slotCharLists: List<String>): List<NeuralBeamCandidate> =
                emptyList()

            override fun decodeSlotsWithPriorsAndBridges(
                precedingContext: String,
                slotCharLists: List<String>,
                slotPriors: List<FloatArray>?,
                bridgeWords: List<String>?
            ): List<NeuralBeamCandidate> {
                capturedBridges = bridgeWords
                return listOf(NeuralBeamCandidate("直接打一串很长的句子", -4.58f))
            }
        }
        val out = reranker.rerank(
            rimeCandidates = listOf(FlypyCandidate("直接打一车盖上的裤子", "")),
            rimeCandidateMeta = listOf(RimeCandidate("直接打一车盖上的裤子", isSentence = true, isFullCoverage = true)),
            neuralScorer = NeuralSentenceScorer { _, s -> FloatArray(s.size) { -4.75f } },
            beamSlotCharLists = resolved.slotCharLists,
            neuralBeamDecoder = decoder,
            beamSlotPriors = resolved.slotPriors,
            beamBridgeWords = resolved.bridgeWords
        )
        assertEquals(resolved.bridgeWords, capturedBridges)
        assertEquals("直接打一串很长的句子", out[0].candidate.text)
    }

    @Test
    fun neuralRerankerPolicy_acceptsBothV2ChineseImeLmAndTypeneoLmV3SafetensorsHeaders() {
        fun writeFakeSafetensors(name: String, format: String): java.io.File {
            val f = java.io.File.createTempFile(name, ".safetensors")
            f.deleteOnExit()
            val hdr = "{\"__metadata__\":{\"format\":\"$format\",\"quant_type\":\"Q4_0\"}}".toByteArray(Charsets.UTF_8)
            val lenBuf = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putLong(hdr.size.toLong()).array()
            val body = ByteArray(2048)
            f.outputStream().use { out ->
                out.write(lenBuf)
                out.write(hdr)
                out.write(body)
            }
            return f
        }

        val v2File = writeFakeSafetensors("test_v2_", "chinese-ime-lm")
        val v3File = writeFakeSafetensors("test_v3_", "typeneo-lm-v3")
        val badFile = writeFakeSafetensors("test_bad_", "unknown-format")

        assertEquals("chinese-ime-lm", NeuralRerankerPolicy.detectSafetensorsFormat(v2File))
        assertTrue(NeuralRerankerPolicy.hasValidSafetensorsHeader(v2File))
        assertEquals("typeneo-lm-v3", NeuralRerankerPolicy.detectSafetensorsFormat(v3File))
        assertTrue(NeuralRerankerPolicy.hasValidSafetensorsHeader(v3File))
        assertNull(NeuralRerankerPolicy.detectSafetensorsFormat(badFile))
        assertFalse(NeuralRerankerPolicy.hasValidSafetensorsHeader(badFile))
    }
}
