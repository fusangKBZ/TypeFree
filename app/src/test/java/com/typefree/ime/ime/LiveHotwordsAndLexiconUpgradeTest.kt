package com.typefree.ime.ime

import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import com.typefree.ime.ime.engine.LiveLexiconSyncResult
import com.typefree.ime.ime.engine.RimeDataManager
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LiveHotwordsAndLexiconUpgradeTest {

    private class CountingRimeClient : RimeSessionClient {
        val deployCalls = AtomicInteger(0)
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = false
        override var wordCount: Int = 48_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean {
            if (schemaId.isNotBlank()) activeSchemaId = schemaId
            isDeployed = true
            deployCalls.incrementAndGet()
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
        override fun getVersion(): String = "1.17.0-counting"
    }

    private fun buildSyntheticScel(
        title: String,
        pinyinTable: List<Pair<Int, String>>,
        groups: List<Triple<List<Int>, String, Int>>
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun writeLe16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        val header = ByteArray(0x1540)
        header[0] = 0x40; header[1] = 0x15; header[2] = 0x00; header[3] = 0x00
        header[4] = 0x45; header[5] = 0x43; header[6] = 0x53; header[7] = 0x01
        val titleBytes = title.toByteArray(Charsets.UTF_16LE)
        System.arraycopy(titleBytes, 0, header, 0x130, minOf(titleBytes.size, 0x200))
        out.write(header)

        // Pinyin table at 0x1540
        out.write(byteArrayOf(0x9D.toByte(), 0x01, 0x00, 0x00))
        for ((idx, py) in pinyinTable) {
            val pyBytes = py.toByteArray(Charsets.UTF_16LE)
            writeLe16(idx)
            writeLe16(pyBytes.size)
            out.write(pyBytes)
        }
        val padLen = 0x2628 - out.size()
        if (padLen > 0) out.write(ByteArray(padLen))

        // Word groups at 0x2628
        for ((pyIndices, word, freq) in groups) {
            writeLe16(1) // sameCount
            writeLe16(pyIndices.size * 2)
            for (pi in pyIndices) writeLe16(pi)
            val wordBytes = word.toByteArray(Charsets.UTF_16LE)
            writeLe16(wordBytes.size)
            out.write(wordBytes)
            writeLe16(12) // extLen
            writeLe16(freq)
            out.write(ByteArray(10))
        }
        return out.toByteArray()
    }

    @Test
    fun liveDailyHotwords_mergesSogouScelAndDualYamlSupportsShaAndEtag304AndUpdatesIncrementally() {
        val textPlain = "text/plain; charset=utf-8".toMediaType()
        val octetStream = "application/octet-stream".toMediaType()
        val sogouScelV1 = buildSyntheticScel(
            title = "网络流行新词",
            pinyinTable = listOf(0 to "wen", 1 to "ji", 2 to "er", 3 to "li", 4 to "na"),
            groups = listOf(
                Triple(listOf(0, 1, 2), "文吉儿", 9876),
                Triple(listOf(3, 4), "厉娜", 8765)
            )
        )
        val othersV1 = """
            ---
            name: others
            version: "2026-12-04"
            ...
            美光	mei guang	0
            电压钳	dian ya qian	0
            这是一个超过八个字的百科冷门超长标题词	zhe shi yi ge chao guo ba ge zi de bai ke leng men chao chang biao ti ci	99999
        """.trimIndent()
        val othersV2 = """
            ---
            name: others
            version: "2026-12-05"
            ...
            美光	mei guang	0
            电压钳	dian ya qian	0
            厌童	yan tong	0
            首堆	shou dui	0
        """.trimIndent()
        val exthotV1 = """
            ---
            name: exthot
            version: "2026-12-04"
            ...
            霸王茶姬	ba wang cha ji	500000
            八方来财	ba fang lai cai
        """.trimIndent()

        val currentOthersEtag = AtomicReference("\"others-v1\"")
        val currentOthersBody = AtomicReference(othersV1)
        val currentExthotEtag = AtomicReference("\"exthot-v1\"")

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val ifNoneMatch = req.header("If-None-Match")
                if (path.contains("download_cell.php")) {
                    // Simulate Sogou endpoint (binary .scel without ETag header -> SHA-256 fingerprint)
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sogouScelV1.toResponseBody(octetStream))
                        .build()
                }
                val (etag, body) = when {
                    path.endsWith("/others.dict.yaml") -> currentOthersEtag.get() to currentOthersBody.get()
                    path.endsWith("/exthot.dict.yaml") -> currentExthotEtag.get() to exthotV1
                    else -> "" to ""
                }
                if (ifNoneMatch != null && ifNoneMatch == etag) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(304)
                        .message("Not Modified")
                        .header("ETag", etag)
                        .body(ByteArray(0).toResponseBody(textPlain))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", etag)
                        .body(body.toByteArray(Charsets.UTF_8).toResponseBody(textPlain))
                        .build()
                }
            }
            .build()

        val tempRoot = Files.createTempDirectory("typefree_live_hotwords_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val client = CountingRimeClient()
            val manager = RimeDataManager(sharedDir, userDir, client)

            // 1. Initial subscribe downloads Sogou .scel + both YAML files, merges cleanly, and applies sanitize guard
            val first = runBlocking { manager.refreshLiveHotwordsLexicon(force = false, httpClient = mockClient) }
            assertTrue(first is LiveLexiconSyncResult.Updated)
            val firstDesc = (first as LiveLexiconSyncResult.Updated).descriptor
            assertEquals(6, firstDesc.wordCount) // 文吉儿, 厉娜, 美光, 电压钳, 霸王茶姬, 八方来财
            assertEquals(1, client.deployCalls.get())

            val dictFile = File(sharedDir, firstDesc.relativeFilePath)
            val contentV1 = dictFile.readText(Charsets.UTF_8)
            assertTrue("Sogou .scel word 文吉儿 must be merged", contentV1.contains("文吉儿\twen ji er\t"))
            assertTrue("Sogou .scel word 厉娜 must be merged", contentV1.contains("厉娜\tli na\t"))
            assertTrue(contentV1.contains("美光\tmei guang\t40"))
            assertTrue(contentV1.contains("八方来财\tba fang lai cai\t80"))
            assertFalse("Second YAML header must not leak", contentV1.contains("name: exthot"))
            assertFalse("Over-long >8 char word must be dropped", contentV1.contains("这是一个超过八个字"))
            // 500000 raw weight must be capped <= 400
            val chajiWeight = contentV1.lineSequence()
                .first { it.startsWith("霸王茶姬\t") }
                .split('\t')[2]
                .toInt()
            assertTrue("Expected capped weight <= 400, got $chajiWeight", chajiWeight in 260..400)

            // 2. Second check with unchanged SHA-256 (Sogou) + unchanged ETags (Frost) -> AlreadyUpToDate & zero redeploy
            val second = runBlocking { manager.refreshLiveHotwordsLexicon(force = false, httpClient = mockClient) }
            assertTrue(second is LiveLexiconSyncResult.AlreadyUpToDate)
            assertEquals(1, client.deployCalls.get())

            // 3. Stale check within 24h returns null; after 24h runs check cleanly
            val nowMs = System.currentTimeMillis()
            val freshSkip = runBlocking {
                manager.refreshLiveHotwordsIfStale(nowMillis = nowMs + 60_000L, httpClient = mockClient)
            }
            assertEquals(null, freshSkip)
            val staleCheck = runBlocking {
                manager.refreshLiveHotwordsIfStale(
                    nowMillis = nowMs + RimeDataManager.LIVE_HOTWORDS_AUTO_REFRESH_INTERVAL_MS + 10_000L,
                    httpClient = mockClient
                )
            }
            assertTrue(staleCheck is LiveLexiconSyncResult.AlreadyUpToDate)

            // 4. Upstream updates only others.dict.yaml -> pulls updated others + preserved Sogou & exthot and recompiles
            currentOthersEtag.set("\"others-v2\"")
            currentOthersBody.set(othersV2)
            val third = runBlocking { manager.refreshLiveHotwordsLexicon(force = false, httpClient = mockClient) }
            assertTrue(third is LiveLexiconSyncResult.Updated)
            val thirdDesc = (third as LiveLexiconSyncResult.Updated).descriptor
            assertEquals(8, thirdDesc.wordCount)
            assertEquals(2, client.deployCalls.get())
            val contentV2 = dictFile.readText(Charsets.UTF_8)
            assertTrue(contentV2.contains("文吉儿\twen ji er\t"))
            assertTrue(contentV2.contains("厌童\tyan tong\t40"))
            assertTrue(contentV2.contains("首堆\tshou dui\t40"))
            assertTrue("exthot entries must be preserved when only others changed", contentV2.contains("霸王茶姬\t"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun liveDailyHotwords_succeedsWithSogouScelEvenWhenGithubMirrorFails() {
        val octetStream = "application/octet-stream".toMediaType()
        val textPlain = "text/plain; charset=utf-8".toMediaType()
        val sogouScel = buildSyntheticScel(
            title = "网络流行新词",
            pinyinTable = listOf(0 to "wen", 1 to "ji", 2 to "er", 3 to "hou", 4 to "hui", 5 to "you", 6 to "qi"),
            groups = listOf(
                Triple(listOf(0, 1, 2), "文吉儿", 5000),
                Triple(listOf(3, 4, 5, 6), "后会友期", 4000)
            )
        )
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.contains("download_cell.php")) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sogouScel.toResponseBody(octetStream))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Upstream Unavailable")
                        .body(ByteArray(0).toResponseBody(textPlain))
                        .build()
                }
            }
            .build()

        val tempRoot = Files.createTempDirectory("typefree_live_fault_tolerant_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, CountingRimeClient())
            val res = runBlocking { manager.refreshLiveHotwordsLexicon(force = true, httpClient = mockClient) }
            assertTrue(res is LiveLexiconSyncResult.Updated)
            val desc = (res as LiveLexiconSyncResult.Updated).descriptor
            assertEquals(2, desc.wordCount)
            val content = File(sharedDir, desc.relativeFilePath).readText(Charsets.UTF_8)
            assertTrue(content.contains("文吉儿\twen ji er\t"))
            assertTrue(content.contains("后会友期\thou hui you qi\t"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun correctionsDict_stripsFourthCommentColumnAndNormalizesZeroWeightToForty() {
        val sampleCorrections = """
            ---
            name: corrections
            version: "2024-08-29"
            columns:
              - text
              - code
              - weight
              - comment
            ...
            纨绔子弟	zhi kua zi di	0	纨(wan)绔(ku)子弟
            角色	jiao se	0	jué sè
            道行	dao hang	0	dào heng
        """.trimIndent()

        val tempRoot = Files.createTempDirectory("typefree_corrections_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, CountingRimeClient())
            val preset = RemoteLexiconCatalog.findPreset(RemoteLexiconCatalog.ID_FROST_CORRECTIONS)!!

            val desc = manager.installRemoteOpenLexiconFromStreamSync(
                preset,
                ByteArrayInputStream(sampleCorrections.toByteArray(Charsets.UTF_8))
            )
            assertEquals(3, desc.wordCount)
            val written = File(sharedDir, desc.relativeFilePath).readText(Charsets.UTF_8)
            assertTrue(written.contains("纨绔子弟\tzhi kua zi di\t40\n"))
            assertTrue(written.contains("角色\tjiao se\t40\n"))
            assertTrue(written.contains("道行\tdao hang\t40\n"))
            assertFalse("Comment column should not be written", written.contains("jué sè"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun multiPartPreset_rejectsTamperedSecondaryPartSha256() {
        val textPlain = "text/plain; charset=utf-8".toMediaType()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = "---\nname: tampered\n...\n杭州\thang zhou\t100\n"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toByteArray(Charsets.UTF_8).toResponseBody(textPlain))
                    .build()
            }
            .build()

        val tempRoot = Files.createTempDirectory("typefree_multipart_sha_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            val manager = RimeDataManager(sharedDir, userDir, CountingRimeClient())
            try {
                runBlocking {
                    manager.downloadRemoteOpenLexicon(
                        RemoteLexiconCatalog.ID_FROST_PLACES_GEO,
                        httpClient = mockClient
                    )
                }
                fail("Expected SecurityException for mismatched SHA-256")
            } catch (e: SecurityException) {
                assertTrue(e.message.orEmpty().contains("SHA-256"))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun rimeIceBaseline_isUpdatedTo20261204WithValidSha256AndSyncedEnExt() {
        assertEquals("2026.12.04", RimeDataManager.RIME_ICE_RELEASE_TAG)
        assertEquals("88bf44d41b4f33ed2578b896e9d9606b572f7592", RimeDataManager.RIME_ICE_RELEASE_COMMIT)
        val shaRegex = Regex("^[0-9a-f]{64}$")
        assertTrue(shaRegex.matches(RimeDataManager.RIME_ICE_BASE_DICT_SHA256))
        assertTrue(shaRegex.matches(RimeDataManager.RIME_ICE_EXT_DICT_SHA256))
        assertTrue(shaRegex.matches(RimeDataManager.RIME_ICE_OTHERS_DICT_SHA256))
        assertTrue(shaRegex.matches(RimeDataManager.RIME_ICE_TENCENT_DICT_SHA256))

        val enExt = listOf(
            File("src/main/assets/rime/en_dicts/en_ext.dict.yaml"),
            File("app/src/main/assets/rime/en_dicts/en_ext.dict.yaml")
        ).firstOrNull { it.isFile }
        assertTrue("Bundled en_ext.dict.yaml should exist", enExt != null && enExt.length() > 40_000L)
        assertTrue(
            "Updated rime-ice en_ext should include latest iOS mapping",
            enExt!!.readText(Charsets.UTF_8).contains("iOS\tios")
        )
    }
}
