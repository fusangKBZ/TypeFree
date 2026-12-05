package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.NeuralModelPreset
import com.typefree.ime.ime.engine.NeuralRerankerPolicy
import com.typefree.ime.ime.engine.NeuralSentenceScorer
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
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
}
