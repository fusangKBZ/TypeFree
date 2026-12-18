package com.typefree.ime.ime.v2

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import java.util.Locale

data class SessionCacheSnapshot(
    val beforeContext: String = "",
    val afterContext: String = "",
    val chatContext: String = "",
    val extractedEntities: List<String> = emptyList(),
    val appDomainId: Int = SessionCacheContextExtractor.DOMAIN_GENERAL,
    val editorKey: String = ""
) {
    val isEmpty: Boolean
        get() = beforeContext.isEmpty() && afterContext.isEmpty() && chatContext.isEmpty() && extractedEntities.isEmpty()
}

fun interface SessionCacheSink {
    fun updateSessionCache(
        beforeCtx: String,
        afterCtx: String,
        chatCtx: String,
        appDomainId: Int
    )
}

/**
 * Pure-memory session context extractor & domain prior classifier (ADR-010).
 *
 * Extracts recent salient entities/nouns/repeated n-grams from:
 * - Editor before-cursor text (trailing 300 chars)
 * - Editor after-cursor text (leading 32 chars)
 * - Optional memory-only screen chat context (trailing 300 chars)
 *
 * Enforces strict privacy isolation:
 * - Redacts emails, phone numbers, URLs, and long numeric codes before pushing to native Cache-LM.
 * - Immediately wipes state on editor switch, incognito mode, or password fields.
 */
class SessionCacheContextExtractor {

    private val lock = Any()

    @Volatile
    private var lastEditorKey: String = ""

    @Volatile
    private var lastSnapshot: SessionCacheSnapshot = SessionCacheSnapshot()

    val currentSnapshot: SessionCacheSnapshot
        get() = lastSnapshot

    fun resolveAppDomainId(packageName: String?): Int {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return DOMAIN_GENERAL

        EXACT_PACKAGE_DOMAINS[pkg]?.let { return it }

        return when {
            SOCIAL_KEYWORDS.any { pkg.contains(it) } -> DOMAIN_SOCIAL_CHAT
            TECH_KEYWORDS.any { pkg.contains(it) } -> DOMAIN_TECH_CODE
            MEDIA_KEYWORDS.any { pkg.contains(it) } -> DOMAIN_MEDIA_SLANG
            MAPS_KEYWORDS.any { pkg.contains(it) } -> DOMAIN_MAPS_POI
            WORK_KEYWORDS.any { pkg.contains(it) } -> DOMAIN_WORK_FORMAL
            else -> DOMAIN_GENERAL
        }
    }

    /**
     * Extracts bounded, PII-redacted context & entities and pushes them to [sink].
     *
     * Matches pinned Wave 2 contract:
     * `extractAndPush(before, after, chat, pkg, incognito, sink)`
     */
    fun extractAndPush(
        before: String?,
        after: String?,
        chat: String?,
        pkg: String?,
        incognito: Boolean,
        sink: SessionCacheSink,
        passwordField: Boolean = false,
        editorKey: String = pkg.orEmpty(),
        clearSink: () -> Unit = {}
    ): SessionCacheSnapshot {
        synchronized(lock) {
            if (incognito || passwordField) {
                lastEditorKey = ""
                lastSnapshot = SessionCacheSnapshot()
                clearSink()
                sink.updateSessionCache("", "", "", DOMAIN_GENERAL)
                return lastSnapshot
            }

            val normalizedEditorKey = editorKey.trim()
            if (lastEditorKey.isNotEmpty() && normalizedEditorKey != lastEditorKey) {
                // Switching editors / apps wipes prior chat & screen memory immediately.
                clearSink()
            }
            lastEditorKey = normalizedEditorKey

            val safeBefore = redactPii(before.orEmpty()).takeLast(MAX_BEFORE_CHARS)
            val safeAfter = redactPii(after.orEmpty()).take(MAX_AFTER_CHARS)
            val safeChat = redactPii(chat.orEmpty()).takeLast(MAX_CHAT_CHARS)
            val domainId = resolveAppDomainId(pkg)
            val entities = extractEntities(
                before = safeBefore,
                after = safeAfter,
                chat = safeChat,
                maxEntities = MAX_EXTRACTED_ENTITIES
            )

            // Append compact salient entity hints onto chat context (capped to budget) so native
            // SessionCacheLM boosts repeated entities & mixed tech tokens immediately.
            val enrichedChat = buildEnrichedChatContext(safeChat, entities)

            val snapshot = SessionCacheSnapshot(
                beforeContext = safeBefore,
                afterContext = safeAfter,
                chatContext = enrichedChat,
                extractedEntities = entities,
                appDomainId = domainId,
                editorKey = normalizedEditorKey
            )
            lastSnapshot = snapshot
            sink.updateSessionCache(safeBefore, safeAfter, enrichedChat, domainId)
            return snapshot
        }
    }

    fun extractAndPush(
        before: String?,
        after: String?,
        chat: String?,
        pkg: String?,
        incognito: Boolean,
        sink: (beforeCtx: String, afterCtx: String, chatCtx: String, appDomainId: Int) -> Unit
    ): SessionCacheSnapshot {
        return extractAndPush(
            before = before,
            after = after,
            chat = chat,
            pkg = pkg,
            incognito = incognito,
            sink = SessionCacheSink { b, a, c, d -> sink(b, a, c, d) }
        )
    }

    /**
     * Immediately wipes all in-memory context (call on editor focus change, incognito toggle,
     * or password input focus).
     */
    fun clear(
        sink: SessionCacheSink? = null,
        clearSink: () -> Unit = {}
    ) {
        synchronized(lock) {
            lastEditorKey = ""
            lastSnapshot = SessionCacheSnapshot()
            clearSink()
            sink?.updateSessionCache("", "", "", DOMAIN_GENERAL)
        }
    }

    /**
     * Extracts salient entities, repeated 2–4 char Hanzi terms, and tech/mixed tokens from
     * bounded before/after/chat text.
     */
    fun extractEntities(
        before: String,
        after: String = "",
        chat: String = "",
        maxEntities: Int = MAX_EXTRACTED_ENTITIES
    ): List<String> {
        if (maxEntities <= 0) return emptyList()
        val combined = buildString(before.length + after.length + chat.length + 4) {
            append(redactPii(chat.takeLast(MAX_CHAT_CHARS)))
            append('\n')
            append(redactPii(before.takeLast(MAX_BEFORE_CHARS)))
            append('\n')
            append(redactPii(after.take(MAX_AFTER_CHARS)))
        }
        if (combined.isBlank()) return emptyList()

        val scoreMap = LinkedHashMap<String, Double>()

        // 1. Mixed CN-EN / tech / capitalized English entities (e.g. Qwen3.5, DeepSeek, TypeNeo, API)
        for (m in MIXED_ENTITY_REGEX.findAll(combined)) {
            val tok = m.value.trim()
            if (tok.length !in 2..20) continue
            val lower = tok.lowercase(Locale.ROOT)
            if (lower in EN_STOPWORDS) continue
            val isProperOrMixed = tok.any { it in 'A'..'Z' } ||
                tok.any { it in '0'..'9' } ||
                tok.any { LocalHanziPinyinConverter.isHanziCodePoint(it.code) }
            val weight = if (isProperOrMixed) 2.2 else 1.0
            scoreMap[tok] = (scoreMap[tok] ?: 0.0) + weight
        }

        // 2. Quoted/bracketed entities in Chinese text (e.g. 《...》, 「...」, “...”)
        for (m in QUOTED_ENTITY_REGEX.findAll(combined)) {
            val inner = m.groupValues[1].trim()
            if (inner.length in 2..10 && !isAllStopHanzi(inner)) {
                scoreMap[inner] = (scoreMap[inner] ?: 0.0) + 3.0
            }
        }

        // 3. Repeated Hanzi 2-4 gram phrases across contiguous Hanzi runs
        val hanziCounts = LinkedHashMap<String, Int>()
        for (run in HANZI_RUN_REGEX.findAll(combined)) {
            val seg = run.value
            if (seg.length < 2) continue
            // Short isolated Hanzi spans (2..4 chars, e.g. names/terms between punctuation) get a direct mention
            if (seg.length in 2..4 && !isAllStopHanzi(seg)) {
                scoreMap[seg] = (scoreMap[seg] ?: 0.0) + 1.4
            }
            val maxN = minOf(4, seg.length)
            for (n in 2..maxN) {
                for (i in 0..(seg.length - n)) {
                    val sub = seg.substring(i, i + n)
                    if (isAllStopHanzi(sub) || startsOrEndsWithStopChar(sub)) continue
                    hanziCounts[sub] = (hanziCounts[sub] ?: 0) + 1
                }
            }
        }
        for ((term, count) in hanziCounts) {
            if (count >= 2) {
                // Boost repeated terms; favor 3-4 char entities slightly over 2-char fragments.
                val lenBonus = 1.0 + (term.length - 2) * 0.25
                scoreMap[term] = (scoreMap[term] ?: 0.0) + count * lenBonus
            }
        }

        return scoreMap.entries
            .asSequence()
            .filter { it.value >= 1.4 }
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenByDescending { it.key.length })
            .map { it.key }
            .distinct()
            .take(maxEntities)
            .toList()
    }

    private fun buildEnrichedChatContext(safeChat: String, entities: List<String>): String {
        if (entities.isEmpty()) return safeChat
        val missingEntities = entities.filter { !safeChat.contains(it) }
        if (missingEntities.isEmpty()) return safeChat
        val entitySuffix = missingEntities.joinToString(" ")
        val combined = if (safeChat.isEmpty()) entitySuffix else "$safeChat\n$entitySuffix"
        return combined.takeLast(MAX_CHAT_CHARS)
    }

    companion object {
        const val DOMAIN_GENERAL: Int = 0
        const val DOMAIN_SOCIAL_CHAT: Int = 1
        const val DOMAIN_TECH_CODE: Int = 2
        const val DOMAIN_MEDIA_SLANG: Int = 3
        const val DOMAIN_MAPS_POI: Int = 4
        const val DOMAIN_WORK_FORMAL: Int = 5

        const val MAX_BEFORE_CHARS: Int = 300
        const val MAX_AFTER_CHARS: Int = 32
        const val MAX_CHAT_CHARS: Int = 300
        const val MAX_EXTRACTED_ENTITIES: Int = 24

        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val URL_REGEX = Regex("(?i)(https?://|www\\.)\\S+")
        private val PHONE_OR_LONG_NUM_REGEX = Regex("(?<!\\d)(?:\\+?\\d[\\d\\s-]{5,}\\d|\\d{6,})(?!\\d)")

        private val MIXED_ENTITY_REGEX = Regex("[A-Za-z][A-Za-z0-9_.+#-]{1,19}|[A-Za-z0-9]{1,8}[\\u4E00-\\u9FFF]{1,4}")
        private val QUOTED_ENTITY_REGEX = Regex("[《「『“\"]([^《》「」『』“”\"\\n]{2,10})[》」』”\"]")
        private val HANZI_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]{2,}")

        private val STOP_HANZI_CHARS = setOf(
            '的', '了', '在', '是', '我', '你', '他', '她', '它', '们', '这', '那', '就', '都',
            '也', '很', '有', '没', '不', '要', '会', '能', '去', '来', '说', '看', '和', '与',
            '把', '被', '让', '给', '到', '从', '对', '吧', '呢', '啊', '呀', '吗', '嘛', '哦',
            '嗯', '哈', '个', '一', '下', '上', '着', '过', '还', '只', '但', '而', '或', '之'
        )

        private val EN_STOPWORDS = setOf(
            "the", "and", "for", "that", "this", "with", "from", "have", "are", "was", "were",
            "you", "your", "http", "https", "www", "com"
        )

        private val EXACT_PACKAGE_DOMAINS: Map<String, Int> = mapOf(
            // 1: Social / Chat
            "com.tencent.mm" to DOMAIN_SOCIAL_CHAT,
            "com.tencent.mobileqq" to DOMAIN_SOCIAL_CHAT,
            "com.tencent.tim" to DOMAIN_SOCIAL_CHAT,
            "org.telegram.messenger" to DOMAIN_SOCIAL_CHAT,
            "org.telegram.messenger.web" to DOMAIN_SOCIAL_CHAT,
            "com.whatsapp" to DOMAIN_SOCIAL_CHAT,
            "com.discord" to DOMAIN_SOCIAL_CHAT,
            "jp.naver.line.android" to DOMAIN_SOCIAL_CHAT,
            // 2: Tech / Code / AI
            "com.termux" to DOMAIN_TECH_CODE,
            "com.github.android" to DOMAIN_TECH_CODE,
            "com.openai.chatgpt" to DOMAIN_TECH_CODE,
            "com.anthropic.claude" to DOMAIN_TECH_CODE,
            "com.deepseek.chat" to DOMAIN_TECH_CODE,
            "com.moonshot.kimichat" to DOMAIN_TECH_CODE,
            "com.larus.nova" to DOMAIN_TECH_CODE,
            "com.google.android.apps.bard" to DOMAIN_TECH_CODE,
            // 3: Media / Slang / Community
            "tv.danmaku.bili" to DOMAIN_MEDIA_SLANG,
            "com.ss.android.ugc.aweme" to DOMAIN_MEDIA_SLANG,
            "com.zhiliaoapp.musically" to DOMAIN_MEDIA_SLANG,
            "com.xingin.xhs" to DOMAIN_MEDIA_SLANG,
            "com.sina.weibo" to DOMAIN_MEDIA_SLANG,
            "com.zhihu.android" to DOMAIN_MEDIA_SLANG,
            "com.baidu.tieba" to DOMAIN_MEDIA_SLANG,
            "com.smile.gifmaker" to DOMAIN_MEDIA_SLANG,
            "com.google.android.youtube" to DOMAIN_MEDIA_SLANG,
            "com.twitter.android" to DOMAIN_MEDIA_SLANG,
            "com.reddit.frontpage" to DOMAIN_MEDIA_SLANG,
            // 4: Maps / POI / Travel
            "com.autonavi.minimap" to DOMAIN_MAPS_POI,
            "com.baidu.baidumap" to DOMAIN_MAPS_POI,
            "com.tencent.map" to DOMAIN_MAPS_POI,
            "com.google.android.apps.maps" to DOMAIN_MAPS_POI,
            "com.dianping.v1" to DOMAIN_MAPS_POI,
            "com.sankuai.meituan" to DOMAIN_MAPS_POI,
            "com.sdu.didi.psnger" to DOMAIN_MAPS_POI,
            "ctrip.android.view" to DOMAIN_MAPS_POI,
            "com.mobileticket" to DOMAIN_MAPS_POI,
            // 5: Work / Formal / Docs / Mail
            "com.ss.android.lark" to DOMAIN_WORK_FORMAL,
            "com.alibaba.android.rimet" to DOMAIN_WORK_FORMAL,
            "com.tencent.wework" to DOMAIN_WORK_FORMAL,
            "cn.wps.moffice_eng" to DOMAIN_WORK_FORMAL,
            "notion.id" to DOMAIN_WORK_FORMAL,
            "md.obsidian" to DOMAIN_WORK_FORMAL,
            "com.slack" to DOMAIN_WORK_FORMAL,
            "com.microsoft.teams" to DOMAIN_WORK_FORMAL,
            "com.microsoft.office.outlook" to DOMAIN_WORK_FORMAL,
            "com.google.android.gm" to DOMAIN_WORK_FORMAL,
            "com.google.android.apps.docs" to DOMAIN_WORK_FORMAL
        )

        private val SOCIAL_KEYWORDS = listOf("messaging", ".mms", "chat", "messenger", "wechat", "telegram")
        private val TECH_KEYWORDS = listOf("termux", "github", "gitlab", "terminal", "ssh", "codeeditor", "acode", "ide")
        private val MEDIA_KEYWORDS = listOf("bili", "douyin", "weibo", "zhihu", "tieba", "reddit", "tiktok")
        private val MAPS_KEYWORDS = listOf("map", "navi", "dianping", "meituan", "didi", "ctrip", "trip")
        private val WORK_KEYWORDS = listOf("mail", "outlook", "wps", "office", "lark", "dingtalk", "wework", "notion", "docs")

        internal fun redactPii(raw: String): String {
            if (raw.isEmpty()) return ""
            var cleaned = EMAIL_REGEX.replace(raw, " ")
            cleaned = URL_REGEX.replace(cleaned, " ")
            cleaned = PHONE_OR_LONG_NUM_REGEX.replace(cleaned, " ")
            return cleaned
        }

        private fun isAllStopHanzi(text: String): Boolean {
            return text.all { it in STOP_HANZI_CHARS }
        }

        private fun startsOrEndsWithStopChar(text: String): Boolean {
            if (text.isEmpty()) return true
            return text.first() in STOP_HANZI_CHARS || text.last() in STOP_HANZI_CHARS
        }
    }
}
