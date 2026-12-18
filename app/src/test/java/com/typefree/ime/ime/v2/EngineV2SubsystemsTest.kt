package com.typefree.ime.ime.v2

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.data.DictionaryEntry
import com.typefree.ime.data.DictionarySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class EngineV2SubsystemsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testPinyinConverter(): LocalHanziPinyinConverter {
        val chars = mapOf(
            '你'.code to "ni",
            '好'.code to "hao",
            '赵'.code to "zhao",
            '明'.code to "ming",
            '单'.code to "dan",
            '修'.code to "xiu",
            '欧'.code to "ou",
            '阳'.code to "yang",
            '站'.code to "zhan",
            '商'.code to "shang",
            '旅'.code to "lv",
            '酒'.code to "jiu",
            '店'.code to "dian"
        )
        return LocalHanziPinyinConverter(charBestPinyin = chars)
    }

    // -------------------------------------------------------------------------
    // 1. UnifiedUserMemory
    // -------------------------------------------------------------------------

    @Test
    fun `UnifiedUserMemory learns mixed CN-EN terms, promotes auto-phrases, handles undo and Pin-Block`() {
        val now = AtomicLong(1_700_000_000_000L)
        val store = InMemoryUserMemoryStore()
        val memory = UnifiedUserMemory(
            store = store,
            pinyinConverter = testPinyinConverter(),
            clockMs = { now.get() }
        )

        // 1. Mixed CN-EN & digit terms + cross-scheme canonical pinyin
        val qwen = memory.recordCommit(canonicalPinyin = "", text = "Qwen3.5")
        val cpp = memory.recordCommit(canonicalPinyin = "", text = "C++")
        val ios18 = memory.recordCommit(canonicalPinyin = "", text = "iOS 18")
        val bStation = memory.recordCommit(canonicalPinyin = "", text = "B站")
        assertNotNull(qwen)
        assertEquals("qwen3.5", qwen!!.canonicalPinyin)
        assertTrue((qwen.flags and UnifiedUserMemory.FLAG_MIXED_EN) != 0)
        assertEquals("c++", cpp!!.canonicalPinyin)
        assertEquals("ios 18", ios18!!.canonicalPinyin)
        assertEquals("b zhan", bStation!!.canonicalPinyin)

        assertEquals("Qwen3.5", memory.lookup("qwen3.5").first().text)
        assertEquals("B站", memory.lookup("b zhan").first().text)

        // Sensitive PII patterns are never persisted
        assertNull(memory.recordCommit("test", "alice@example.com"))
        assertNull(memory.recordCommit("phone", "13800138000"))

        // 2. Auto-phrase capture: pending on 1st segmented commit, promoted on 2nd
        val firstSeg = memory.recordSegmentedCommit(listOf("zhao" to "赵", "ming" to "明"))
        assertNull("First segmented combo should stay pending", firstSeg)
        assertTrue(memory.hasPendingPhrase("zhao ming", "赵明"))
        assertTrue(memory.lookup("zhao ming").isEmpty())

        val secondSeg = memory.recordSegmentedCommit(listOf("zhao" to "赵", "ming" to "明"))
        assertNotNull("Second segmented combo must promote to UserMemory", secondSeg)
        assertEquals("赵明", secondSeg!!.text)
        assertFalse(memory.hasPendingPhrase("zhao ming", "赵明"))
        assertEquals("赵明", memory.lookup("zhao ming").first().text)

        // 3. Backspace / swipe-up undo negative feedback
        val wrongEntry = memory.recordCommit("ni hao", "拟好")
        assertNotNull(wrongEntry)
        assertTrue(memory.recordUndoDeletion(deletedText = "拟好", canonicalPinyin = "ni hao"))
        assertTrue("Newly learned 1-use entry should be removed on immediate undo", memory.lookup("ni hao").isEmpty())

        // Repeatedly used entry is demoted on undo instead of wiped completely
        memory.recordCommit("shang lv", "商旅")
        memory.recordCommit("shang lv", "商旅")
        val beforeUndoBoost = memory.lookup("shang lv").first().logBoost
        assertTrue(memory.recordUndoDeletion("商旅", "shang lv"))
        val afterUndo = memory.lookup("shang lv").first()
        assertTrue("Undo must demote logBoost", afterUndo.logBoost < beforeUndoBoost)
        assertTrue(afterUndo.undoPenalty > 0f)

        // 4. Pin / Unpin / Block persistence across reload
        memory.setPinOrBlock("ni hao", "你好", UnifiedUserMemory.PIN_STATE_PINNED)
        memory.setPinOrBlock("ni hao", "泥嚎", UnifiedUserMemory.PIN_STATE_BLOCKED)
        assertTrue(memory.isBlocked("ni hao", "泥嚎"))
        assertEquals(listOf("你好"), memory.lookup("ni hao").map { it.text })
        assertNull("Blocked candidate must not be re-learned by normal commit", memory.recordCommit("ni hao", "泥嚎"))

        // Reload fresh instance over same store -> Pin/Block and learned terms survive
        val reloaded = UnifiedUserMemory(store = store, pinyinConverter = testPinyinConverter(), clockMs = { now.get() })
        assertTrue(reloaded.isBlocked("ni hao", "泥嚎"))
        assertEquals(UnifiedUserMemory.PIN_STATE_PINNED, reloaded.lookup("ni hao").first().pinState)
        assertEquals("Qwen3.5", reloaded.lookup("qwen3.5").first().text)
        assertTrue(reloaded.exportEntriesForNative().any { it.text == "你好" && it.pinState == UnifiedUserMemory.PIN_STATE_PINNED })
        assertTrue(reloaded.exportEntriesForNative().any { it.text == "泥嚎" && it.pinState == UnifiedUserMemory.PIN_STATE_BLOCKED })
    }

    @Test
    fun `UnifiedUserMemory supports legacy TSV read-only migration, Voice sync, Contacts sync, and incognito zero-leak`() {
        val now = AtomicLong(1_700_000_000_000L)
        val memory = UnifiedUserMemory(
            store = InMemoryUserMemoryStore(),
            pinyinConverter = testPinyinConverter(),
            clockMs = { now.get() }
        )

        // 1. One-time read-only legacy SelectionHistory migration
        val legacyFile = tempFolder.newFile("candidate-picks.tsv")
        val originalContent = buildString {
            appendLine("flypy14:ni hc\t你好\t2.5\t0\t1700000000000")
            appendLine("flypy14:uh lv\t商旅\t1.8\t1\t1700000000000")
            appendLine("C\tflypy14:ni hc\tabcd1234abcd1234\t你好\t1.0\t0\t1700000000000")
            appendLine("flypy14:bad\t13800138000\t3.0\t0\t1700000000000")
        }
        legacyFile.writeText(originalContent, Charsets.UTF_8)

        val migratedCount = memory.migrateLegacySelectionHistoryIfNeeded(legacyFile)
        assertEquals(2, migratedCount)
        assertEquals("Legacy TSV must remain untouched (read-only)", originalContent, legacyFile.readText(Charsets.UTF_8))
        assertEquals("Second migration call must be a one-time no-op", 0, memory.migrateLegacySelectionHistoryIfNeeded(legacyFile))
        assertEquals("你好", memory.lookup("ni hao").first().text)
        assertEquals("商旅", memory.lookup("shang lv").first().text)

        // 2. Bidirectional Voice Dictionary sync
        memory.setPinOrBlock("zhao ming", "赵明", UnifiedUserMemory.PIN_STATE_PINNED)
        val voiceEntries = listOf(
            DictionaryEntry(term = "DeepSeek", enabled = true),
            DictionaryEntry(term = "Qwen3.5", enabled = true),
            DictionaryEntry(term = "DisabledTerm", enabled = false)
        )
        val syncRes = memory.syncVoiceDictionary(voiceEntries)
        assertEquals(2, syncRes.importedToUserMemory)
        assertEquals("DeepSeek", memory.lookup("deepseek").first().text)
        assertEquals("Qwen3.5", memory.lookup("qwen3.5").first().text)
        assertTrue(memory.lookup("disabledterm").isEmpty())
        assertTrue(
            "Pinned IME entry should be exported back to Voice dictionary",
            syncRes.exportedToVoiceDictionary.any { it.term == "赵明" && it.source == DictionarySource.AUTO_LEARNED }
        )

        // 3. Contacts sync with surname-aware polyphone annotation (单 -> shan, 欧阳 -> ou yang)
        val contactCount = memory.syncContacts(listOf("单明", "欧阳修"))
        assertEquals(2, contactCount)
        assertEquals("单明", memory.lookup("shan ming").first().text)
        assertEquals("欧阳修", memory.lookup("ou yang xiu").first().text)

        // Replace removed contacts prunes deleted contact while keeping active one
        memory.syncContacts(listOf("欧阳修"), replaceRemoved = true)
        assertTrue(memory.lookup("shan ming").isEmpty())
        assertEquals("欧阳修", memory.lookup("ou yang xiu").first().text)

        // 4. Strict Incognito Zero-Read & Zero-Write Isolation (ADR-010)
        assertNull(memory.recordCommit("jiu dian", "酒店", incognito = true))
        assertNull(memory.recordSegmentedCommit(listOf("jiu" to "酒", "dian" to "店"), incognito = true, promoteImmediately = true))
        assertNull(memory.setPinOrBlock("jiu dian", "酒店", UnifiedUserMemory.PIN_STATE_PINNED, incognito = true))
        assertFalse(memory.recordUndoDeletion("你好", "ni hao", incognito = true))
        assertEquals(0, memory.syncContacts(listOf("单明"), incognito = true))
        assertEquals(0, memory.syncVoiceDictionary(listOf(DictionaryEntry(term = "SecretTerm")), incognito = true).importedToUserMemory)

        // Reads in incognito MUST return empty even when normal entries exist
        assertTrue(memory.lookup("ni hao", incognito = true).isEmpty())
        assertTrue(memory.exportEntriesForNative(incognito = true).isEmpty())
        assertFalse(memory.isBlocked("ni hao", "你好", incognito = true))

        // Verify zero incognito data leaked into normal storage
        assertTrue(memory.lookup("jiu dian").isEmpty())
        assertTrue(memory.lookup("secretterm").isEmpty())
        assertEquals("你好", memory.lookup("ni hao").first().text)
    }

    // -------------------------------------------------------------------------
    // 2. SessionCacheContextExtractor
    // -------------------------------------------------------------------------

    @Test
    fun `SessionCacheContextExtractor resolves app domains, extracts entities, redacts PII, and wipes on switch or incognito`() {
        val extractor = SessionCacheContextExtractor()

        // Domain mapping across all 6 domain IDs
        assertEquals(SessionCacheContextExtractor.DOMAIN_GENERAL, extractor.resolveAppDomainId(null))
        assertEquals(SessionCacheContextExtractor.DOMAIN_GENERAL, extractor.resolveAppDomainId("com.unknown.app"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_SOCIAL_CHAT, extractor.resolveAppDomainId("com.tencent.mm"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_TECH_CODE, extractor.resolveAppDomainId("com.github.android"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_TECH_CODE, extractor.resolveAppDomainId("com.deepseek.chat"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_MEDIA_SLANG, extractor.resolveAppDomainId("tv.danmaku.bili"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_MAPS_POI, extractor.resolveAppDomainId("com.autonavi.minimap"))
        assertEquals(SessionCacheContextExtractor.DOMAIN_WORK_FORMAL, extractor.resolveAppDomainId("com.ss.android.lark"))

        val clearCount = AtomicInteger(0)
        val pushed = CopyOnWriteArrayList<SessionCacheSnapshot>()
        val sink = SessionCacheSink { b, a, c, d ->
            pushed.add(SessionCacheSnapshot(b, a, c, emptyList(), d))
        }

        val longBefore = "前文".repeat(200) + "我们用Qwen3.5评测TypeNeo，邮箱user@test.com电话13800138000"
        val longAfter = "后文内容超过三十二个字符应当被精确截断保留前32个字符这里会被截断掉后面的部分"
        val chat = "对方说《商旅酒店》不错，商旅酒店离地铁近，DeepSeek也能搜到"

        val snap1 = extractor.extractAndPush(
            before = longBefore,
            after = longAfter,
            chat = chat,
            pkg = "com.tencent.mm",
            incognito = false,
            sink = sink,
            editorKey = "editor-wechat",
            clearSink = { clearCount.incrementAndGet() }
        )

        assertEquals(SessionCacheContextExtractor.DOMAIN_SOCIAL_CHAT, snap1.appDomainId)
        assertTrue(snap1.beforeContext.length <= SessionCacheContextExtractor.MAX_BEFORE_CHARS)
        assertEquals(SessionCacheContextExtractor.MAX_AFTER_CHARS, snap1.afterContext.length)
        assertFalse("Email must be redacted", snap1.beforeContext.contains("user@test.com"))
        assertFalse("Phone must be redacted", snap1.beforeContext.contains("13800138000"))
        assertTrue(snap1.extractedEntities.contains("Qwen3.5"))
        assertTrue(snap1.extractedEntities.contains("DeepSeek"))
        assertTrue(snap1.extractedEntities.contains("商旅酒店"))
        assertEquals(0, clearCount.get())

        // Switching editor wipes prior session cache first
        extractor.extractAndPush(
            before = "新编辑器",
            after = "",
            chat = "",
            pkg = "com.github.android",
            incognito = false,
            sink = sink,
            editorKey = "editor-github",
            clearSink = { clearCount.incrementAndGet() }
        )
        assertEquals("Editor change must trigger immediate clear", 1, clearCount.get())

        // Incognito wipes immediately and pushes empty strings
        val incogSnap = extractor.extractAndPush(
            before = "绝密信息",
            after = "后文",
            chat = "聊天内容",
            pkg = "com.tencent.mm",
            incognito = true,
            sink = sink,
            clearSink = { clearCount.incrementAndGet() }
        )
        assertTrue(incogSnap.isEmpty)
        assertEquals(2, clearCount.get())
        assertTrue(pushed.last().beforeContext.isEmpty())
        assertTrue(pushed.last().chatContext.isEmpty())
        assertEquals(SessionCacheContextExtractor.DOMAIN_GENERAL, pushed.last().appDomainId)

        // Password field also hard-wipes
        val pwdSnap = extractor.extractAndPush(
            before = "MySecretPass!",
            after = "",
            chat = "",
            pkg = "com.tencent.mm",
            incognito = false,
            sink = sink,
            passwordField = true,
            clearSink = { clearCount.incrementAndGet() }
        )
        assertTrue(pwdSnap.isEmpty)
        assertEquals(3, clearCount.get())
    }

    // -------------------------------------------------------------------------
    // 3. TouchSpatialCalibrator
    // -------------------------------------------------------------------------

    @Test
    fun `TouchSpatialCalibrator enforces 30pct edge gate, bounded EMA clamp, Gaussian penalties, and incognito isolation`() {
        val calibrator = TouchSpatialCalibrator()

        // 1. Disabled mode emits zero alt keys even on extreme edge
        val disabledKey = calibrator.buildSpatialKey(keyId = 'G', normX = 0.02f, normY = 0.50f, enabled = false)
        assertEquals('G', disabledKey.keyChar)
        assertEquals('\u0000', disabledKey.altKey1)
        assertEquals(0f, disabledKey.altPenalty1, 1e-6f)

        // 2. Center tap (inside >= 30% margin) emits zero alt keys even when enabled
        val centerKey = calibrator.buildSpatialKey(keyId = 'G', normX = 0.48f, normY = 0.52f, enabled = true)
        assertEquals('G', centerKey.keyChar)
        assertEquals('\u0000', centerKey.altKey1)

        // 3. Left edge tap (< 30% margin) on 'G' emits left neighbor 'D' with negative Gaussian penalty
        val nearEdge = calibrator.buildSpatialKey(keyId = 'G', normX = 0.05f, normY = 0.50f, enabled = true)
        val innerEdge = calibrator.buildSpatialKey(keyId = 'G', normX = 0.25f, normY = 0.50f, enabled = true)
        assertEquals('D', nearEdge.altKey1)
        assertEquals('D', innerEdge.altKey1)
        assertTrue("Spatial penalty must be negative", nearEdge.altPenalty1 < 0f)
        assertTrue(
            "Tap closer to left edge must have milder (higher) penalty than deeper tap",
            nearEdge.altPenalty1 > innerEdge.altPenalty1
        )

        // 4. Corner tap (< 30% on both X and Y) emits 2 ordered neighbors ('D' left, 'T' top)
        val cornerKey = calibrator.buildSpatialKey(keyId = 'G', normX = 0.06f, normY = 0.18f, enabled = true)
        assertEquals('D', cornerKey.altKey1)
        assertEquals('T', cornerKey.altKey2)
        assertTrue(cornerKey.altPenalty1 >= cornerKey.altPenalty2)

        // 5. Online EMA thumb calibration shifts center smoothly and respects ±0.18 clamp
        repeat(60) {
            calibrator.recordTapSuccess('G', normX = 0.99f, normY = 0.01f)
        }
        val state = calibrator.getCalibrationState('G')
        assertTrue("muX must clamp <= 0.68", state.muX <= 0.5f + TouchSpatialCalibrator.DEFAULT_MAX_OFFSET_CLAMP + 1e-5f)
        assertTrue("muY must clamp >= 0.32", state.muY >= 0.5f - TouchSpatialCalibrator.DEFAULT_MAX_OFFSET_CLAMP - 1e-5f)

        // After calibrating right-thumb bias (~0.68), tapping at x=0.72 now lands near calibrated center -> no spurious edge!
        val calibratedRightTap = calibrator.buildSpatialKey(keyId = 'G', normX = 0.72f, normY = 0.50f, enabled = true)
        assertEquals('\u0000', calibratedRightTap.altKey1)

        // 6. Incognito tap must NEVER update calibration
        calibrator.resetCalibration()
        repeat(20) {
            calibrator.recordTapSuccess('D', normX = 0.95f, normY = 0.95f, incognito = true)
        }
        assertEquals(0, calibrator.getCalibrationState('D').sampleCount)
        assertEquals(0.5f to 0.5f, calibrator.getCalibratedCenter('D'))
    }

    // -------------------------------------------------------------------------
    // 4. LocalReplayCollector
    // -------------------------------------------------------------------------

    @Test
    fun `LocalReplayCollector sanitizes PII, blocks incognito and password fields, rotates cap, exports and clears`() {
        val replayFile = File(tempFolder.root, "typeneo_replay_v2.jsonl")
        val enabled = AtomicBoolean(true)
        val clock = AtomicLong(1_700_000_000_000L)
        val collector = LocalReplayCollector(
            storageFile = replayFile,
            enabledProvider = { enabled.get() },
            clockMs = { clock.get() },
            maxLines = 3
        )

        // Hard blocks: incognito, password, disabled -> file must not even be created
        assertFalse(collector.recordFailureEvent("daily", "DGmA", "房吗", "放马", LocalReplayCollector.REASON_PAGE_FLIP, incognito = true))
        assertFalse(collector.recordFailureEvent("daily", "DGmA", "房吗", "放马", LocalReplayCollector.REASON_PAGE_FLIP, incognito = false, passwordField = true))
        enabled.set(false)
        assertFalse(collector.recordFailureEvent("daily", "DGmA", "房吗", "放马", LocalReplayCollector.REASON_PAGE_FLIP, incognito = false))
        assertFalse("Blocked events must never create replay file", replayFile.exists())
        enabled.set(true)

        // PII payloads dropped cleanly
        assertFalse(collector.recordFailureEvent("chat", "code", "alice@example.com", "其他", "undo_5s", incognito = false))
        assertFalse(collector.recordFailureEvent("chat", "code", "13800138000", "其他", "undo_5s", incognito = false))
        assertFalse(collector.recordFailureEvent("chat", "code", "https://secret.io/token", "其他", "undo_5s", incognito = false))
        assertFalse(collector.recordFailureEvent("chat", "code", "验证码123456", "其他", "undo_5s", incognito = false))
        assertFalse(collector.recordFailureEvent("chat", "DGmA", "房吗", "房吗", "page_flip", incognito = false)) // not a miss

        // Valid events + rotation at maxLines = 3
        assertTrue(collector.recordFailureEvent("1_daily", "DGmA", "房吗", "放马", LocalReplayCollector.REASON_PAGE_FLIP, incognito = false, precedingTail = "看user@a.com买"))
        assertTrue(collector.recordFailureEvent("2_work", "UGlCJQDm", "商旅酒店", "长老酒店", LocalReplayCollector.REASON_READING_CUT, incognito = false))
        assertTrue(collector.recordFailureEvent("3_tech", "qwen", "Qwen", "劝", LocalReplayCollector.REASON_UNDO_CORRECTION_5S, incognito = false))
        assertTrue(collector.recordFailureEvent("4_poi", "gugs", "故宫", "雇工", LocalReplayCollector.REASON_PAGE_FLIP, incognito = false))

        assertEquals("Rotation must cap lines at maxLines=3", 3, collector.count())
        val lines = collector.readAllLines()
        assertFalse("Oldest line should be rotated out", lines.any { it.contains("房吗") })
        assertTrue(lines.last().contains("故宫"))
        assertFalse("PII must never appear in exported file", lines.any { it.contains("user@a.com") })

        // Export & Clear
        val exportFile = File(tempFolder.root, "exported.jsonl")
        assertEquals(3, collector.exportJsonl(exportFile))
        assertEquals(3, exportFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.size)

        collector.clearAll()
        assertEquals(0, collector.count())
        assertFalse(replayFile.exists())
    }

    // -------------------------------------------------------------------------
    // 5. CloudCandidateProvider
    // -------------------------------------------------------------------------

    @Test
    fun `CloudCandidateProvider defaults to NoOp, hard-blocks incognito and password, and sends only sanitized pinyin`() = runBlocking {
        // Default OFF provider
        assertTrue(NoOpCloudCandidateProvider.fetchCandidates("nihao", "我", 180L, incognito = false).isEmpty())

        // Payload sanitization checks (strips digits, Hanzi, and symbols; collapses whitespace)
        assertEquals("nihao test", HttpCloudCandidateProvider.sanitizePinyinPayload("Ni123@Hao!中文  test_456"))
        assertEquals("ni hao", HttpCloudCandidateProvider.sanitizePinyinPayload("  Ni   Hao123! "))
        assertEquals("我", HttpCloudCandidateProvider.sanitizeTailChar("前面很多字abc123我"))
        assertEquals("", HttpCloudCandidateProvider.sanitizeTailChar("only ascii 12345"))

        val requestCount = AtomicInteger(0)
        val capturedBody = AtomicReference<String?>(null)
        val enabled = AtomicBoolean(false)
        val passwordField = AtomicBoolean(false)

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount.incrementAndGet()
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody.set(buf.readUtf8())
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{\"candidates\":[\"商旅酒店\",\"商旅就店\"]}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val provider = HttpCloudCandidateProvider(
            endpointUrl = "https://cloud.example.invalid/v1/candidates",
            enabledProvider = { enabled.get() },
            passwordFieldProvider = { passwordField.get() },
            httpClient = mockClient
        )

        // Disabled -> zero network call
        assertTrue(provider.fetchCandidates("shanglvjiudian", "去", 180L, incognito = false).isEmpty())
        assertEquals(0, requestCount.get())

        // Enabled + incognito -> zero network call
        enabled.set(true)
        assertTrue(provider.fetchCandidates("shanglvjiudian", "去", 180L, incognito = true).isEmpty())
        assertEquals(0, requestCount.get())

        // Enabled + password field -> zero network call
        passwordField.set(true)
        assertTrue(provider.fetchCandidates("shanglvjiudian", "去", 180L, incognito = false).isEmpty())
        assertEquals(0, requestCount.get())
        passwordField.set(false)

        // Enabled + normal -> sends strictly sanitized pinyin + single tail Hanzi
        val res = provider.fetchCandidates("ShangLv123!JiuDian", "我们去", timeoutMs = 500L, incognito = false)
        assertEquals(1, requestCount.get())
        assertEquals(listOf("商旅酒店", "商旅就店"), res)
        val sentJson = capturedBody.get().orEmpty()
        assertTrue("Expected sanitized pinyin only in payload: $sentJson", sentJson.contains("\"pinyin\":\"shanglvjiudian\""))
        assertTrue("Expected single Hanzi tail only in payload: $sentJson", sentJson.contains("\"tail\":\"去\""))
        assertFalse("Must not leak full before-context", sentJson.contains("我们"))
        assertFalse("Must not leak digits", sentJson.contains("123"))
    }

    // -------------------------------------------------------------------------
    // 6. SymSpellEnglishEngine
    // -------------------------------------------------------------------------

    @Test
    fun `SymSpellEnglishEngine performs Zipf completion, edit-distance-2 typo correction, QWERTY tie-break, and bigrams`() {
        val engine = SymSpellEnglishEngine()

        // 1. Zipf completion & curated casing
        val helSuggestions = engine.suggest("hel", maxResults = 5)
        assertTrue("Expected 'hello' in top suggestions for 'hel', got $helSuggestions", helSuggestions.any { it.equals("hello", ignoreCase = true) })
        assertTrue("Expected 'help' in top suggestions for 'hel', got $helSuggestions", helSuggestions.any { it.equals("help", ignoreCase = true) })

        val ghSuggestions = engine.suggest("gith", maxResults = 3)
        assertTrue("Expected curated 'GitHub' casing, got $ghSuggestions", ghSuggestions.contains("GitHub"))

        // 2. SymSpell typo correction (transposition, omission, edit distance <= 2)
        assertEquals("the", engine.suggest("teh", maxResults = 3, maxEditDistance = 2).first().lowercase())
        assertEquals("hello", engine.suggest("helo", maxResults = 3, maxEditDistance = 2).first().lowercase())
        assertTrue(
            "Expected 'receive' for common transposition 'recieve'",
            engine.suggest("recieve", maxResults = 3, maxEditDistance = 2).any { it.equals("receive", ignoreCase = true) }
        )
        assertTrue(
            "Expected 'Android' for typo 'andorid'",
            engine.suggest("andorid", maxResults = 3, maxEditDistance = 2).any { it.equals("android", ignoreCase = true) }
        )

        // 3. QWERTY physical spatial tie-breaking: 'w' is adjacent to 'e' (distance 1.0)
        assertTrue(
            SymSpellEnglishEngine.qwertyKeyDistance('w', 'e') < SymSpellEnglishEngine.qwertyKeyDistance('p', 'e')
        )
        assertEquals("hello", engine.suggest("hwllo", maxResults = 3, maxEditDistance = 2).first().lowercase())

        // 4. Lightweight English bigram next-word predictor + incognito isolation
        assertEquals("you", engine.predictNextEnglish("thank", maxResults = 3).first())
        assertEquals("morning", engine.predictNextEnglish("good", maxResults = 3).first())
        assertEquals("request", engine.predictNextEnglish("pull", maxResults = 3).first())

        engine.recordEnglishBigram("typeneo", "engine", incognito = true)
        assertTrue("Incognito bigram must never be stored", engine.predictNextEnglish("typeneo").isEmpty())
        engine.recordEnglishBigram("typeneo", "engine", incognito = false)
        assertEquals(listOf("engine"), engine.predictNextEnglish("typeneo", maxResults = 3))
    }

    // -------------------------------------------------------------------------
    // 7. L2ArbiterCoordinator
    // -------------------------------------------------------------------------

    @Test
    fun `L2ArbiterCoordinator gates trigger strictly, cancels superseded calls, and obeys ADR-009 WYSIWYG merge`() = runBlocking {
        val entered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val cancelledIds = CopyOnWriteArrayList<Long>()
        val callCount = AtomicInteger(0)

        val fakeBackend = object : L2ScoreBackend {
            override var isReady: Boolean = true

            override suspend fun scoreCandidatesBatch(
                prefixContext: String,
                candidates: Array<String>,
                timeoutMs: Int,
                requestId: Long
            ): FloatArray {
                val n = callCount.incrementAndGet()
                if (n == 1) {
                    entered.countDown()
                    releaseFirst.await(2, TimeUnit.SECONDS)
                }
                return FloatArray(candidates.size) { idx -> -2.0f + idx * 0.5f }
            }

            override fun cancelScoreRequest(requestId: Long) {
                cancelledIds.add(requestId)
                releaseFirst.countDown()
            }
        }

        val enabled = AtomicBoolean(true)
        val coordinator = L2ArbiterCoordinator(backend = fakeBackend, enabledProvider = { enabled.get() })

        // 1. Trigger gate checks
        assertTrue(coordinator.shouldTrigger(syllableCount = 4, top1Score = -5.0f, top2Score = -5.5f, touched = false, incognito = false, thermalOk = true))
        assertFalse("Must not trigger for < 4 syllables", coordinator.shouldTrigger(3, -5.0f, -5.5f, false, false, true))
        assertFalse("Must not trigger when top1-top2 >= 0.8", coordinator.shouldTrigger(4, -5.0f, -5.9f, false, false, true))
        assertFalse("Must not trigger when strip touched", coordinator.shouldTrigger(4, -5.0f, -5.5f, true, false, true))
        assertFalse("Must not trigger in incognito", coordinator.shouldTrigger(4, -5.0f, -5.5f, false, true, true))
        assertFalse("Must not trigger under thermal throttle", coordinator.shouldTrigger(4, -5.0f, -5.5f, false, false, false))
        assertFalse("Must not trigger under low RAM", coordinator.shouldTrigger(4, -5.0f, -5.5f, false, false, true, ramOk = false))
        assertFalse("Must not trigger in password field", coordinator.shouldTrigger(4, -5.0f, -5.5f, false, false, true, passwordField = true))

        // 2. Incognito arbitrate returns empty without touching backend
        val incogScores = coordinator.arbitrate("前文", listOf("候选一", "候选二"), 80, requestId = 99L, incognito = true)
        assertEquals(0, incogScores.size)
        assertEquals(0, callCount.get())

        // 3. Newer arbitrate request cancels superseded in-flight request
        val firstJob = async(Dispatchers.IO) {
            coordinator.arbitrate("前文", listOf("长老酒店", "商旅酒店"), timeoutMs = 500, requestId = 101L)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val secondScores = coordinator.arbitrate("前文", listOf("长老酒店", "商旅酒店", "上路酒店"), timeoutMs = 500, requestId = 102L)
        val firstScores = firstJob.await()

        assertTrue("Superseded request 101 must be cancelled", cancelledIds.contains(101L))
        assertEquals("Superseded request must return empty array", 0, firstScores.size)
        assertArrayEquals(floatArrayOf(-2.0f, -1.5f, -1.0f), secondScores, 1e-5f)

        // 4. ADR-009 WYSIWYG merge guarantees
        val initial = listOf("长老酒店", "上路酒店", "商旅酒店")
        val extremeL2 = floatArrayOf(-4.0f, -3.9f, -1.2f) // index 2 beats slot0 by +2.8 (>= 1.6)

        // Touched -> strictly unchanged
        val touchedMerge = coordinator.mergeArbiterScores(initial, extremeL2, slot0Pinned = false, touched = true)
        assertEquals(initial, touchedMerge.candidates)
        assertFalse(touchedMerge.promotedToSlot0)
        assertFalse(touchedMerge.insertedAtSlot1)

        // Slot 0 ALREADY painted/pinned -> NEVER steal slot 0! Insert winner cleanly at slot 1.
        val pinnedMerge = coordinator.mergeArbiterScores(initial, extremeL2, slot0Pinned = true, touched = false)
        assertEquals(listOf("长老酒店", "商旅酒店", "上路酒店"), pinnedMerge.candidates)
        assertFalse("Pinned slot 0 must NEVER be replaced", pinnedMerge.promotedToSlot0)
        assertTrue(pinnedMerge.insertedAtSlot1)
        assertEquals(2, pinnedMerge.winnerOriginalIndex)

        // Moderate margin while unpinned -> still inserts at slot 1
        val moderateL2 = floatArrayOf(-2.5f, -2.6f, -1.8f) // +0.7 margin (< 1.6)
        val moderateMerge = coordinator.mergeArbiterScores(initial, moderateL2, slot0Pinned = false, touched = false)
        assertEquals(listOf("长老酒店", "商旅酒店", "上路酒店"), moderateMerge.candidates)
        assertFalse(moderateMerge.promotedToSlot0)
        assertTrue(moderateMerge.insertedAtSlot1)

        // Unpinned + untouched + extreme margin -> allowed to promote to slot 0
        val unpinnedExtreme = coordinator.mergeArbiterScores(initial, extremeL2, slot0Pinned = false, touched = false)
        assertEquals(listOf("商旅酒店", "长老酒店", "上路酒店"), unpinnedExtreme.candidates)
        assertTrue(unpinnedExtreme.promotedToSlot0)
    }
}
