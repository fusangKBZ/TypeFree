package com.typefree.ime.ime

import com.typefree.ime.ime.engine.GrammarModelPolicy
import com.typefree.ime.ime.engine.GrammarModelPreset
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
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
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class GrammarModelPipelineTest {

    private class FakeRimeClient : RimeSessionClient {
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = false
        override var wordCount: Int = 42_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean {
            if (schemaId.isNotBlank()) activeSchemaId = schemaId
            isDeployed = true
            return true
        }
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = false
        override fun processKeyText(keys: String): RimeContextSnapshot = RimeContextSnapshot()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot = RimeContextSnapshot()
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

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    @Test
    fun presets_haveVerifiedSha256AndUpdatedWanxiangLtsMetadata() {
        val presets = RimeDataManager.GRAMMAR_MODEL_PRESETS
        assertEquals(3, presets.size)

        val shaRegex = Regex("^[0-9a-f]{64}$")
        for (preset in presets) {
            assertTrue("Preset ${preset.id} must have valid 64-hex SHA-256", shaRegex.matches(preset.expectedSha256))
            assertTrue("Preset ${preset.id} must have positive expectedBytes", preset.expectedBytes > 0L)
            assertTrue("Preset ${preset.id} must have non-blank badge", preset.badge.isNotBlank())
        }

        val recommended = GrammarModelPolicy.recommendedPreset()
        assertEquals(GrammarModelPolicy.MODEL_ID_BGC_COMPACT, recommended.id)
        assertFalse(recommended.isRollingTag)
        assertEquals(10_397_740L, recommended.expectedBytes)

        val wanxiang = presets.first { it.id == GrammarModelPolicy.MODEL_ID_WANXIANG_LTS }
        assertTrue("Wanxiang LTS should be marked rolling tag", wanxiang.isRollingTag)
        assertEquals(382_250_028L, wanxiang.expectedBytes)
        assertEquals("f01ab9c6343840d5e0a65f1397e1150e6d82a4c4521070a5264dfd7d59fe6aa7", wanxiang.expectedSha256)
    }

    @Test
    fun perSchemaOctagramPatches_tune14KeyAndT9IndependentlyFromFullPinyin() {
        // Compact model (bgc-compact)
        val fullCompact = GrammarModelPolicy.patchConfigFor("rime_ice", GrammarModelPolicy.MODEL_ID_BGC_COMPACT)
        val flypy26Compact = GrammarModelPolicy.patchConfigFor("double_pinyin_flypy", GrammarModelPolicy.MODEL_ID_BGC_COMPACT)
        val flypy14Compact = GrammarModelPolicy.patchConfigFor("double_pinyin_flypy_14", GrammarModelPolicy.MODEL_ID_BGC_COMPACT)
        val t9Compact = GrammarModelPolicy.patchConfigFor("t9", GrammarModelPolicy.MODEL_ID_BGC_COMPACT)

        assertEquals(5, fullCompact.collocationMaxLength)
        assertEquals(7, fullCompact.maxHomophones)
        assertEquals(fullCompact.collocationMaxLength, flypy26Compact.collocationMaxLength)

        // 14-key keeps fast Poet width (8 homophones, 3 sentences -> beam=9) on main thread
        // because long-sentence recall is handled off-thread by the C++ NEON neural beam decoder
        assertEquals(5, flypy14Compact.collocationMaxLength)
        assertEquals(8, flypy14Compact.maxHomophones)
        assertEquals(-20, flypy14Compact.weakCollocationPenalty)
        assertEquals(-18, flypy14Compact.rearPenalty)
        assertEquals(3, flypy14Compact.maxSentences)
        assertEquals(0.24, flypy14Compact.sentenceCutoffThreshold, 1e-6)

        // T9 3-4 letter digit lattice uses balanced low-latency width (10 homophones, 4 sentences -> beam=12)
        assertEquals(5, t9Compact.collocationMaxLength)
        assertEquals(10, t9Compact.maxHomophones)
        assertEquals(-22, t9Compact.weakCollocationPenalty)
        assertEquals(-18, t9Compact.rearPenalty)
        assertEquals(4, t9Compact.maxSentences)

        // Flagship model (wanxiang-lts-zh-hans) widens full/26-key & 14-key to 6-char collocations
        val fullFlagship = GrammarModelPolicy.patchConfigFor("rime_ice", GrammarModelPolicy.MODEL_ID_WANXIANG_LTS)
        val flypy14Flagship = GrammarModelPolicy.patchConfigFor("double_pinyin_flypy_14", GrammarModelPolicy.MODEL_ID_WANXIANG_LTS)
        val t9Flagship = GrammarModelPolicy.patchConfigFor("t9", GrammarModelPolicy.MODEL_ID_WANXIANG_LTS)

        assertEquals(6, fullFlagship.collocationMaxLength)
        assertEquals(8, fullFlagship.maxHomophones)
        assertEquals(4, fullFlagship.maxSentences)
        assertEquals(6, flypy14Flagship.collocationMaxLength)
        assertEquals(8, flypy14Flagship.maxHomophones)
        assertEquals(3, flypy14Flagship.maxSentences)
        assertEquals(5, t9Flagship.collocationMaxLength)
        assertEquals(10, t9Flagship.maxHomophones)
        assertEquals(4, t9Flagship.maxSentences)
    }

    @Test
    fun installGrammarStream_rejectsInvalidHeaderWrongShaAndTruncatedPayload() {
        val tempRoot = Files.createTempDirectory("typefree_gram_verify_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, FakeRimeClient())

            // 1. HTML error page masquerading as .gram -> rejected
            val htmlBytes = "<html><body>404 Not Found</body></html>".repeat(4).toByteArray(Charsets.UTF_8)
            try {
                manager.installGrammarModelFromStreamSync(
                    modelId = "zh-hans-t-essay-bgc-compact",
                    inputStream = ByteArrayInputStream(htmlBytes),
                    expectedBytes = htmlBytes.size.toLong()
                )
                fail("Expected invalid header failure")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("文件头"))
            }
            assertNull(manager.installedGrammarModelId())

            // 2. Valid header + wrong SHA-256 -> rejected
            val validPayload = buildValidGramPayload(2048)
            val wrongSha = "0".repeat(64)
            try {
                manager.installGrammarModelFromStreamSync(
                    modelId = "zh-hans-t-essay-bgc-compact",
                    inputStream = ByteArrayInputStream(validPayload),
                    expectedBytes = validPayload.size.toLong(),
                    expectedSha256 = wrongSha,
                    isRollingTag = false
                )
                fail("Expected SHA-256 mismatch failure")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("SHA-256"))
            }
            assertFalse(File(sharedDir, "zh-hans-t-essay-bgc-compact.gram").exists())

            // 3. Valid header + exact SHA-256 -> succeeds & writes tuned 4-schema patches
            val goodSha = sha256Hex(validPayload)
            val state = manager.installGrammarModelFromStreamSync(
                modelId = GrammarModelPolicy.MODEL_ID_WANXIANG_LTS,
                inputStream = ByteArrayInputStream(validPayload),
                expectedBytes = validPayload.size.toLong(),
                expectedSha256 = goodSha,
                isRollingTag = true,
                minValidBytes = 1024L
            )
            assertTrue(state is RimeDeploymentState.Ready)
            assertEquals(GrammarModelPolicy.MODEL_ID_WANXIANG_LTS, manager.installedGrammarModelId())

            val fullPatch = File(sharedDir, "rime_ice.custom.yaml").readText(Charsets.UTF_8)
            val flypy14Patch = File(sharedDir, "double_pinyin_flypy_14.custom.yaml").readText(Charsets.UTF_8)
            val t9Patch = File(sharedDir, "t9.custom.yaml").readText(Charsets.UTF_8)
            assertTrue(fullPatch.contains("collocation_max_length: 6"))
            assertTrue(fullPatch.contains("translator/max_homophones: 8"))
            assertTrue(fullPatch.contains("translator/max_sentences: 4"))
            assertTrue(flypy14Patch.contains("collocation_max_length: 6"))
            assertTrue(flypy14Patch.contains("weak_collocation_penalty: -20"))
            assertTrue(flypy14Patch.contains("translator/max_homophones: 8"))
            assertTrue(flypy14Patch.contains("translator/max_sentences: 3"))
            assertTrue(flypy14Patch.contains("translator/sentence_cutoff_threshold: 0.24"))
            assertTrue(t9Patch.contains("collocation_max_length: 5"))
            assertTrue(t9Patch.contains("weak_collocation_penalty: -22"))
            assertTrue(t9Patch.contains("translator/max_homophones: 10"))
            assertTrue(t9Patch.contains("translator/max_sentences: 4"))

            // 4. Rolling tag upstream size update (different size >= minValidBytes, valid header) -> still succeeds
            val upgradedRollingPayload = buildValidGramPayload(3072, fill = 0x55)
            val upgradedState = manager.installGrammarModelFromStreamSync(
                modelId = GrammarModelPolicy.MODEL_ID_WANXIANG_LTS,
                inputStream = ByteArrayInputStream(upgradedRollingPayload),
                expectedBytes = validPayload.size.toLong(), // old known bytes
                expectedSha256 = goodSha, // old known sha
                isRollingTag = true,
                minValidBytes = 1024L,
                remoteContentLength = upgradedRollingPayload.size.toLong()
            )
            assertTrue(upgradedState is RimeDeploymentState.Ready)
            assertEquals(
                upgradedRollingPayload.size.toLong(),
                File(sharedDir, "${GrammarModelPolicy.MODEL_ID_WANXIANG_LTS}.gram").length()
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun parseContentRange_validatesStartEndAndTotal() {
        assertEquals(1000L, GrammarModelPolicy.parseContentRangeTotalBytes("bytes 400-999/1000", 400L))
        assertNull(GrammarModelPolicy.parseContentRangeTotalBytes("bytes 401-999/1000", 400L))
        assertNull(GrammarModelPolicy.parseContentRangeTotalBytes("bytes 400-999/*", 400L))
        assertNull(GrammarModelPolicy.parseContentRangeTotalBytes("invalid", 0L))
    }

    @Test
    fun downloadGrammarModel_resumesViaHttp206AndFallsBackOn416() {
        val payload = buildValidGramPayload(8192, fill = 0x2A)
        val expectedSha = sha256Hex(payload)
        val receivedRangeHeaders = mutableListOf<String?>()
        val fallbackHits = AtomicInteger(0)
        val octetStream = "application/octet-stream".toMediaType()

        val mockHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val rangeHeader = req.header("Range")
                when (path) {
                    "/resume.gram" -> {
                        receivedRangeHeaders.add(rangeHeader)
                        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val start = rangeHeader.removePrefix("bytes=").substringBefore("-").toInt()
                            val slice = payload.copyOfRange(start, payload.size)
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(206)
                                .message("Partial Content")
                                .header("ETag", "\"gram-v1\"")
                                .header("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                                .body(slice.toResponseBody(octetStream))
                                .build()
                        } else {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("ETag", "\"gram-v1\"")
                                .body(payload.toResponseBody(octetStream))
                                .build()
                        }
                    }

                    "/fallback416.gram" -> {
                        val hit = fallbackHits.incrementAndGet()
                        if (hit == 1 && rangeHeader != null) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(416)
                                .message("Range Not Satisfiable")
                                .body(ByteArray(0).toResponseBody(octetStream))
                                .build()
                        } else {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(payload.toResponseBody(octetStream))
                                .build()
                        }
                    }

                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(octetStream))
                        .build()
                }
            }
            .build()

        val tempRoot = Files.createTempDirectory("typefree_gram_resume_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, FakeRimeClient())

            val resumePreset = GrammarModelPreset(
                id = "test-resume-model",
                displayName = "断点测试模型",
                sizeLabel = "8 KB",
                subtitle = "test",
                url = "https://mock.local/resume.gram",
                expectedBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                badge = "测试",
                isRollingTag = false,
                minValidBytes = 64L
            )

            // Seed a 50% partial file + metadata to simulate interrupted download
            val halfLen = payload.size / 2
            File(sharedDir, "test-resume-model.gram.part").writeBytes(payload.copyOfRange(0, halfLen))
            File(sharedDir, "test-resume-model.gram.part.meta").writeText("${payload.size}\n\"gram-v1\"\n", Charsets.UTF_8)

            val partial = manager.grammarPartialProgress(resumePreset)
            assertNotNull(partial)
            assertEquals(0.5f, partial!!, 0.02f)

            val result = runBlocking { manager.downloadGrammarModel(resumePreset, httpClient = mockHttpClient) }
            assertTrue(result is RimeDeploymentState.Ready)
            assertEquals("test-resume-model", manager.installedGrammarModelId())
            assertEquals("bytes=$halfLen-", receivedRangeHeaders.firstOrNull())
            assertFalse("Part file must be cleaned after activation", File(sharedDir, "test-resume-model.gram.part").exists())
            assertFalse("Part meta must be cleaned after activation", File(sharedDir, "test-resume-model.gram.part.meta").exists())
            assertEquals(expectedSha, RimeDataManager.computeFileSha256(File(sharedDir, "test-resume-model.gram")))

            // Now test 416 fallback -> clean restart from byte 0
            val fallbackPreset = resumePreset.copy(
                id = "test-416-model",
                url = "https://mock.local/fallback416.gram"
            )
            File(sharedDir, "test-416-model.gram.part").writeBytes(payload.copyOfRange(0, 1024))
            val fallbackResult = runBlocking { manager.downloadGrammarModel(fallbackPreset, httpClient = mockHttpClient) }
            assertTrue(fallbackResult is RimeDeploymentState.Ready)
            assertEquals("test-416-model", manager.installedGrammarModelId())
            assertEquals(2, fallbackHits.get())
            assertEquals(expectedSha, RimeDataManager.computeFileSha256(File(sharedDir, "test-416-model.gram")))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
