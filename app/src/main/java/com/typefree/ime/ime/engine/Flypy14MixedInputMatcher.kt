package com.typefree.ime.ime.engine

import android.content.Context
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.flypy.FlypyCandidate
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight 0ms English & CN-EN mixed-input matcher for 14-key Xiaohe Shuangpin
 * (`double_pinyin_flypy_14`).
 *
 * Bridges the gap between 14-key dual-letter tap tokens (`Q E T U O A D G J Z C B`) and
 * exact lowercase swipe/solo letters (`a-z`), allowing users to input everyday mixed phrases
 * (`B站`, `U盘`, `T恤`, `QQ群`, `P图`, `C位`) and high-frequency English/tech terms (`OK`, `AI`,
 * `App`, `PDF`, `WiFi`, `iPhone`, `ChatGPT`, `DeepSeek`, `GitHub`, `TypeNeo`) without leaving
 * the 14-key Chinese keyboard or bloating `librime`'s `melt_eng` prism.
 */
class Flypy14MixedInputMatcher {

    data class MixedEntry(
        val text: String,
        val lowerCode: String,
        val signature: String,
        val weight: Int,
        val isCnEnMixed: Boolean
    )

    private class SigTrieNode {
        val children = arrayOfNulls<SigTrieNode>(14)
        var topEntries: ArrayList<MixedEntry>? = null
    }

    private class IndexSnapshot(
        val entriesBySignature: Map<String, List<MixedEntry>>,
        val prefixTrieRoot: SigTrieNode,
        val totalEntries: Int
    )

    @Volatile
    private var snapshot: IndexSnapshot = buildSnapshot(
        BUILTIN_ENTRIES + CompactEnglishLexicon.builtInHighFreqEntries().map { it.toMixedEntry() }
    )

    private val learnedBoosts = ConcurrentHashMap<String, Int>()

    val entryCount: Int
        get() = snapshot.totalEntries

    /**
     * Loads official `en_dicts/cn_en_flypy.txt` + shared 25k English lexicon from APK assets
     * into the matcher index.
     */
    fun loadFromContextAssets(
        context: Context,
        preloadedEnglish: List<CompactEnglishLexicon.EnglishWordEntry>? = null
    ): Int {
        val english = preloadedEnglish ?: CompactEnglishLexicon.loadFromContextAssets(context)
        val cnEnStream = runCatching { context.assets.open(CN_EN_FLYPY_ASSET_PATH) }.getOrNull()
        return try {
            loadFromStreams(cnEnStream = cnEnStream, englishEntries = english)
        } finally {
            runCatching { cnEnStream?.close() }
        }
    }

    /**
     * Loads `en_dicts/cn_en_flypy.txt` + shared English lexicon from a Rime shared directory if present.
     */
    fun loadFromRimeSharedDir(
        sharedDir: File,
        preloadedEnglish: List<CompactEnglishLexicon.EnglishWordEntry>? = null
    ): Int {
        val english = preloadedEnglish ?: CompactEnglishLexicon.loadFromRimeSharedDir(sharedDir)
        val file = File(sharedDir, CN_EN_FLYPY_RELATIVE_PATH).takeIf { it.isFile && it.length() > 0L }
        val cnEnStream = file?.let { runCatching { FileInputStream(it) }.getOrNull() }
        return try {
            loadFromStreams(cnEnStream = cnEnStream, englishEntries = english)
        } finally {
            runCatching { cnEnStream?.close() }
        }
    }

    /**
     * Parses a Rime `cn_en_flypy.txt` stream (`word\tflypyCode`) and atomically merges it with
     * [BUILTIN_ENTRIES] and built-in high-frequency English core words.
     */
    fun loadCnEnFlypyStream(
        inputStream: InputStream,
        englishEntries: List<CompactEnglishLexicon.EnglishWordEntry> = CompactEnglishLexicon.builtInHighFreqEntries()
    ): Int {
        return loadFromStreams(cnEnStream = inputStream, englishEntries = englishEntries)
    }

    /**
     * Atomically rebuilds the 14-key index from built-in curated entries, optional `cn_en_flypy.txt`,
     * and the shared English lexicon (`en.dict.yaml` + `en_ext.dict.yaml`).
     */
    fun loadFromStreams(
        cnEnStream: InputStream? = null,
        englishEntries: List<CompactEnglishLexicon.EnglishWordEntry> = CompactEnglishLexicon.builtInHighFreqEntries()
    ): Int {
        val parsed = ArrayList<MixedEntry>(englishEntries.size + 1024)
        val seen = HashSet<Pair<String, String>>(englishEntries.size + 1024)
        val curatedEnglishCodes = HashSet<String>(BUILTIN_ENTRIES.size * 2)

        for (b in BUILTIN_ENTRIES) {
            if (seen.add(b.text to b.lowerCode)) {
                parsed.add(b)
                if (!b.isCnEnMixed) {
                    curatedEnglishCodes.add(b.lowerCode)
                }
            }
        }
        var addedFromStream = 0
        if (cnEnStream != null) {
            BufferedReader(InputStreamReader(cnEnStream, StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                        val tabIdx = trimmed.indexOf('\t')
                        if (tabIdx > 0 && tabIdx < trimmed.lastIndex) {
                            val word = trimmed.substring(0, tabIdx).trim()
                            val rawCode = trimmed.substring(tabIdx + 1).substringBefore('\t').trim().lowercase(Locale.ROOT)
                            if (word.isNotEmpty() && rawCode.length in 2..20 && rawCode.all { it in 'a'..'z' }) {
                                val key = word to rawCode
                                if (seen.add(key)) {
                                    parsed.add(
                                        MixedEntry(
                                            text = word,
                                            lowerCode = rawCode,
                                            signature = toFlypy14Signature(rawCode),
                                            weight = if (containsCjk(word)) 835 else 660,
                                            isCnEnMixed = containsCjk(word)
                                        )
                                    )
                                    addedFromStream++
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }
        }
        for (en in englishEntries) {
            if (en.lowerCode in curatedEnglishCodes) continue
            if (seen.add(en.text to en.lowerCode)) {
                parsed.add(en.toMixedEntry())
                addedFromStream++
            }
        }
        snapshot = buildSnapshot(parsed)
        return addedFromStream
    }

    /**
     * Records a user-selected English/mixed candidate for lightweight in-session boost (disabled in incognito).
     */
    fun recordWordSelected(text: String, isIncognito: Boolean = false) {
        if (isIncognito) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (learnedBoosts.size >= MAX_LEARNED_BOOSTS && !learnedBoosts.containsKey(clean)) {
            return
        }
        learnedBoosts.compute(clean) { _, prev -> ((prev ?: 0) + 1).coerceAtMost(4) }
    }

    /**
     * Returns matched mixed CN-EN & English candidates for a 14-key input code (supports pure
     * ambiguous taps, exact lowercase swipes, and hybrid tap+swipe sequences).
     */
    fun match(
        rawCode: String,
        hasRimeChineseCandidates: Boolean,
        existingTexts: Set<String> = emptySet(),
        maxResults: Int = 4
    ): List<FlypyCandidate> {
        if (maxResults <= 0) return emptyList()
        val clean = rawCode.replace("'", "").trim()
        if (clean.length < 2 || !clean.all { Flypy14KeyHelper.isFlypy14InputChar(it) }) {
            return emptyList()
        }

        val snap = snapshot
        val isAllExactLower = clean.all { it in 'a'..'z' }
        val minWeightWhenChinesePresent = when {
            !hasRimeChineseCandidates || isAllExactLower -> 0
            clean.length == 2 -> 920
            clean.length == 3 -> 740
            else -> 0
        }

        val sig = toFlypy14Signature(clean)
        val exactHits = snap.entriesBySignature[sig].orEmpty()
            .filter { entry ->
                entry.text !in existingTexts &&
                    matchesFlypy14Code(clean, entry.lowerCode) &&
                    effectiveWeight(entry) >= minWeightWhenChinesePresent
            }
            .sortedWith(
                compareByDescending<MixedEntry> { effectiveWeight(it) }
                    .thenByDescending { it.isCnEnMixed }
                    .thenBy { it.text.length }
            )

        val results = ArrayList<FlypyCandidate>(maxResults)
        val seenText = HashSet<String>(existingTexts)

        for (hit in exactHits) {
            if (seenText.add(hit.text)) {
                results.add(FlypyCandidate(text = hit.text, codeHint = ""))
                if (results.size >= maxResults) return results
            }
        }

        // Prefix completion for 4+ char inputs via compact 14-way signature Trie
        if (clean.length >= 4 && results.size < maxResults) {
            val prefixNode = findTrieNode(snap.prefixTrieRoot, sig)
            if (prefixNode != null) {
                val prefixHits = prefixNode.topEntries.orEmpty()
                    .asSequence()
                    .filter { entry ->
                        entry.lowerCode.length > clean.length &&
                            entry.text !in seenText &&
                            matchesFlypy14Prefix(clean, entry.lowerCode)
                    }
                    .sortedWith(
                        compareByDescending<MixedEntry> { effectiveWeight(it) }
                            .thenBy { it.lowerCode.length }
                    )
                for (entry in prefixHits) {
                    if (seenText.add(entry.text)) {
                        results.add(FlypyCandidate(text = entry.text, codeHint = ""))
                        if (results.size >= maxResults) return results
                    }
                }
            }
        }

        // Exact lowercase swipe fallback: always let users commit an exact English token directly
        if (isAllExactLower && clean.length >= 2 && results.size < maxResults && seenText.add(clean)) {
            results.add(FlypyCandidate(text = clean, codeHint = ""))
        }

        return results
    }

    private fun effectiveWeight(entry: MixedEntry): Int {
        val hits = learnedBoosts[entry.text] ?: 0
        return entry.weight + hits * 45
    }

    private fun CompactEnglishLexicon.EnglishWordEntry.toMixedEntry(): MixedEntry {
        return MixedEntry(
            text = text,
            lowerCode = lowerCode,
            signature = toFlypy14Signature(lowerCode),
            weight = weight,
            isCnEnMixed = false
        )
    }

    /**
     * Checks whether [rawCode] (exact or 14-key ambiguous) matches dynamic commands
     * (`orq` date, `ouj` time, `oxq` weekday).
     */
    fun matchDynamicCommands(
        rawCode: String,
        nowMillis: Long = System.currentTimeMillis()
    ): List<FlypyCandidate> {
        val clean = rawCode.replace("'", "").trim()
        if (clean.length != 3) return emptyList()
        val matchedCmd = DYNAMIC_COMMAND_CODES.firstOrNull { cmd ->
            matchesFlypy14Code(clean, cmd)
        } ?: return emptyList()
        return CandidateMerger.dynamicCommandCandidates(matchedCmd, nowMillis)
    }

    /**
     * Matches `;xx` or `/xx` custom snippets & built-in quick symbols under 14-key input
     * (supporting both exact lowercase swipe codes and 14-key ambiguous dual-key taps).
     */
    fun matchPrefixedSnippets(
        prefixedCode: String,
        normalizedSnippets: List<SnippetEntry>,
        lastCommittedText: String,
        nowMillis: Long = System.currentTimeMillis()
    ): List<FlypyCandidate> {
        if (prefixedCode.isEmpty()) return emptyList()
        val prefix = prefixedCode[0]
        if (prefix != ';' && prefix != '/') return emptyList()
        val body = prefixedCode.substring(1)
        if (body.isEmpty() || body.all { it in 'a'..'z' }) {
            return CandidateMerger.mergeCandidates(
                rawCode = prefixedCode,
                engineCandidates = emptyList(),
                normalizedSnippets = normalizedSnippets,
                lastCommittedText = lastCommittedText,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = prefix == ';'
            )
        }

        val exactMatches = ArrayList<FlypyCandidate>()
        val prefixMatches = ArrayList<FlypyCandidate>()
        val seen = HashSet<String>()

        for (entry in normalizedSnippets) {
            if (!entry.enabled || entry.content.isBlank()) continue
            val code = entry.flypyCode.trim()
            if (code.length < 2) continue
            val entryPrefix = code[0]
            val prefixCompatible = (prefix == entryPrefix) || (prefix == ';' && entryPrefix == '/')
            if (!prefixCompatible) continue
            val entryBody = code.substring(1).lowercase()
            if (!entryBody.all { it in 'a'..'z' }) continue

            when {
                entryBody.length == body.length && matchesFlypy14Code(body, entryBody) -> {
                    if (seen.add(entry.content)) {
                        exactMatches.add(FlypyCandidate(text = entry.content, codeHint = entry.flypyCode))
                    }
                }
                entryBody.length > body.length && matchesFlypy14Prefix(body, entryBody) -> {
                    if (seen.add(entry.content)) {
                        prefixMatches.add(FlypyCandidate(text = entry.content, codeHint = entry.flypyCode))
                    }
                }
            }
        }
        return exactMatches + prefixMatches
    }

    companion object {
        const val CN_EN_FLYPY_RELATIVE_PATH = "en_dicts/cn_en_flypy.txt"
        const val CN_EN_FLYPY_ASSET_PATH = "rime/$CN_EN_FLYPY_RELATIVE_PATH"

        private val DYNAMIC_COMMAND_CODES = listOf("orq", "ouj", "oxq")
        private const val MAX_TRIE_PREFIX_DEPTH = 10
        private const val MAX_TOP_PER_PREFIX_NODE = 16
        private const val MAX_LEARNED_BOOSTS = 256

        private fun sigCharToIndex(ch: Char): Int {
            return when (ch) {
                'Q' -> 0
                'E' -> 1
                'T' -> 2
                'U' -> 3
                'O' -> 4
                'A' -> 5
                'D' -> 6
                'G' -> 7
                'J' -> 8
                'l' -> 9
                'Z' -> 10
                'C' -> 11
                'B' -> 12
                'm' -> 13
                else -> -1
            }
        }

        private fun findTrieNode(root: SigTrieNode, sig: String): SigTrieNode? {
            var cur = root
            val maxDepth = minOf(sig.length, MAX_TRIE_PREFIX_DEPTH)
            for (i in 0 until maxDepth) {
                val idx = sigCharToIndex(sig[i])
                if (idx !in 0..13) return null
                cur = cur.children[idx] ?: return null
            }
            return cur
        }

        fun letterToTapToken(ch: Char): Char {
            return when (ch.lowercaseChar()) {
                'q', 'w' -> 'Q'
                'e', 'r' -> 'E'
                't', 'y' -> 'T'
                'u', 'i' -> 'U'
                'o', 'p' -> 'O'
                'a', 's' -> 'A'
                'd', 'f' -> 'D'
                'g', 'h' -> 'G'
                'j', 'k' -> 'J'
                'l' -> 'l'
                'z', 'x' -> 'Z'
                'c', 'v' -> 'C'
                'b', 'n' -> 'B'
                'm' -> 'm'
                else -> ch
            }
        }

        fun toFlypy14Signature(code: String): String {
            val sb = StringBuilder(code.length)
            for (ch in code) {
                when {
                    ch in Flypy14KeyHelper.AMBIGUOUS_TOKENS -> sb.append(ch)
                    ch in 'a'..'z' || ch in 'A'..'Z' -> sb.append(letterToTapToken(ch))
                }
            }
            return sb.toString()
        }

        fun matchesFlypy14Code(inputCode: String, targetLowerCode: String): Boolean {
            if (inputCode.length != targetLowerCode.length) return false
            return matchesFlypy14Prefix(inputCode, targetLowerCode)
        }

        fun matchesFlypy14Prefix(inputPrefix: String, targetLowerCode: String): Boolean {
            if (inputPrefix.length > targetLowerCode.length) return false
            for (i in inputPrefix.indices) {
                val inp = inputPrefix[i]
                val tgt = targetLowerCode[i]
                if (inp in 'a'..'z') {
                    if (inp != tgt) return false
                } else if (inp in Flypy14KeyHelper.AMBIGUOUS_TOKENS) {
                    if (letterToTapToken(tgt) != inp) return false
                } else {
                    return false
                }
            }
            return true
        }

        private fun containsCjk(text: String): Boolean {
            return text.any { ch -> ch.code in 0x4E00..0x9FFF }
        }

        private fun buildSnapshot(entries: List<MixedEntry>): IndexSnapshot {
            val grouped = HashMap<String, MutableList<MixedEntry>>(entries.size)
            val sortedForTrie = ArrayList<MixedEntry>(entries.size)
            for (e in entries) {
                if (e.signature.length < 2) continue
                grouped.getOrPut(e.signature) { ArrayList(2) }.add(e)
                if (e.signature.length >= 5) {
                    sortedForTrie.add(e)
                }
            }
            val bucketComparator = compareByDescending<MixedEntry> { it.weight }
                .thenByDescending { it.isCnEnMixed }
                .thenBy { it.text.length }
            for ((_, list) in grouped) {
                list.sortWith(bucketComparator)
            }

            sortedForTrie.sortWith(
                compareByDescending<MixedEntry> { it.weight }
                    .thenBy { it.lowerCode.length }
            )
            val trieRoot = SigTrieNode()
            for (entry in sortedForTrie) {
                val sig = entry.signature
                var cur = trieRoot
                val maxInsertDepth = minOf(sig.length - 1, MAX_TRIE_PREFIX_DEPTH)
                for (i in 0 until maxInsertDepth) {
                    val idx = sigCharToIndex(sig[i])
                    if (idx !in 0..13) break
                    var next = cur.children[idx]
                    if (next == null) {
                        next = SigTrieNode()
                        cur.children[idx] = next
                    }
                    cur = next
                    if (i >= 3) {
                        val bucket = cur.topEntries ?: ArrayList<MixedEntry>(4).also { cur.topEntries = it }
                        if (bucket.size < MAX_TOP_PER_PREFIX_NODE) {
                            bucket.add(entry)
                        }
                    }
                }
            }

            return IndexSnapshot(
                entriesBySignature = grouped,
                prefixTrieRoot = trieRoot,
                totalEntries = entries.size
            )
        }

        private fun entry(text: String, code: String, weight: Int = 800): MixedEntry {
            val lower = code.lowercase()
            return MixedEntry(
                text = text,
                lowerCode = lower,
                signature = toFlypy14Signature(lower),
                weight = weight,
                isCnEnMixed = containsCjk(text)
            )
        }

        private val BUILTIN_ENTRIES: List<MixedEntry> = listOf(
            // 高频中英混输（小鹤双拼编码）
            entry("B站", "bvj", 980),
            entry("U盘", "upj", 970),
            entry("T恤", "txu", 960),
            entry("P图", "ptu", 960),
            entry("C位", "cww", 950),
            entry("A股", "agu", 950),
            entry("X光", "xgl", 940),
            entry("大V", "dav", 940),
            entry("QQ群", "qqqy", 940),
            entry("QQ号", "qqhc", 930),
            entry("Q币", "qbi", 920),
            entry("K歌", "kge", 930),
            entry("AA制", "aavi", 930),
            entry("AD钙奶", "adgdnd", 910),
            entry("AI助手", "aivuuz", 950),
            entry("AI工具", "aigsju", 940),
            entry("AI写作", "aixpzo", 930),
            entry("IP地址", "ipdivi", 930),
            entry("VIP会员", "viphvyr", 920),
            entry("WiFi密码", "wifimima", 940),
            entry("App商店", "appuhdm", 910),
            entry("PDF文件", "pdfwfjm", 930),
            entry("PPT模板", "pptmobj", 930),
            entry("Excel表格", "excelbnge", 910),
            entry("Word文档", "wordwfdh", 910),
            entry("iPhone手机", "iphoneszji", 900),
            entry("Mac电脑", "macdmnc", 910),
            // 高频 2 字母日常缩写（weight >= 920，不抢中文 0 号位，放在候选前排可一键点选）
            entry("AI", "ai", 960),
            entry("OK", "ok", 960),
            entry("UI", "ui", 930),
            entry("PR", "pr", 925),
            entry("HR", "hr", 925),
            entry("PS", "ps", 925),
            entry("IP", "ip", 925),
            entry("IT", "it", 920),
            entry("VR", "vr", 920),
            entry("AR", "ar", 920),
            entry("PC", "pc", 920),
            entry("OS", "os", 920),
            entry("PM", "pm", 920),
            entry("QA", "qa", 920),
            entry("ID", "id", 920),
            entry("QQ", "qq", 930),
            entry("VS", "vs", 910),
            // 高频 3~4 字母缩写与科技/日常词
            entry("App", "app", 960),
            entry("API", "api", 960),
            entry("APK", "apk", 950),
            entry("PDF", "pdf", 960),
            entry("PPT", "ppt", 960),
            entry("VIP", "vip", 950),
            entry("WiFi", "wifi", 970),
            entry("iOS", "ios", 950),
            entry("Mac", "mac", 940),
            entry("iPad", "ipad", 940),
            entry("SDK", "sdk", 940),
            entry("LLM", "llm", 950),
            entry("MCP", "mcp", 940),
            entry("CLI", "cli", 930),
            entry("IDE", "ide", 930),
            entry("CPU", "cpu", 940),
            entry("GPU", "gpu", 940),
            entry("RAM", "ram", 920),
            entry("SSD", "ssd", 920),
            entry("USB", "usb", 930),
            entry("NFC", "nfc", 930),
            entry("GPS", "gps", 930),
            entry("VPN", "vpn", 930),
            entry("URL", "url", 930),
            entry("HTTP", "http", 920),
            entry("HTTPS", "https", 920),
            entry("JSON", "json", 940),
            entry("YAML", "yaml", 930),
            entry("HTML", "html", 920),
            entry("CSS", "css", 910),
            entry("SQL", "sql", 920),
            entry("SSH", "ssh", 920),
            entry("ADB", "adb", 930),
            entry("NDK", "ndk", 920),
            entry("JNI", "jni", 920),
            entry("ANR", "anr", 920),
            entry("OOM", "oom", 920),
            entry("KTV", "ktv", 930),
            entry("ATM", "atm", 920),
            entry("CBD", "cbd", 920),
            entry("CEO", "ceo", 930),
            entry("CTO", "cto", 920),
            entry("KPI", "kpi", 930),
            entry("OKR", "okr", 930),
            entry("DNA", "dna", 920),
            entry("BMI", "bmi", 910),
            entry("DIY", "diy", 920),
            entry("BGM", "bgm", 930),
            entry("FPS", "fps", 920),
            entry("RPG", "rpg", 910),
            entry("LOL", "lol", 920),
            entry("MVP", "mvp", 920),
            entry("Buff", "buff", 920),
            entry("Bug", "bug", 940),
            entry("Git", "git", 940),
            entry("Log", "log", 910),
            entry("Pro", "pro", 920),
            entry("Max", "max", 920),
            entry("Mini", "mini", 910),
            entry("Plus", "plus", 910),
            entry("Ultra", "ultra", 920),
            entry("Demo", "demo", 930),
            entry("Test", "test", 920),
            entry("Todo", "todo", 920),
            entry("Code", "code", 920),
            entry("Word", "word", 920),
            entry("Chat", "chat", 920),
            entry("Rime", "rime", 930),
            // 高频品牌、AI 模型与开发工具
            entry("ChatGPT", "chatgpt", 970),
            entry("DeepSeek", "deepseek", 970),
            entry("Gemini", "gemini", 960),
            entry("Claude", "claude", 960),
            entry("OpenAI", "openai", 950),
            entry("TypeNeo", "typeneo", 960),
            entry("TypeFree", "typefree", 940),
            entry("iPhone", "iphone", 960),
            entry("Android", "android", 960),
            entry("Windows", "windows", 950),
            entry("Linux", "linux", 940),
            entry("macOS", "macos", 940),
            entry("Xiaomi", "xiaomi", 950),
            entry("HyperOS", "hyperos", 950),
            entry("WeChat", "wechat", 950),
            entry("Alipay", "alipay", 940),
            entry("GitHub", "github", 960),
            entry("Google", "google", 960),
            entry("Apple", "apple", 940),
            entry("Python", "python", 950),
            entry("Kotlin", "kotlin", 950),
            entry("Java", "java", 940),
            entry("Swift", "swift", 930),
            entry("Rust", "rust", 930),
            entry("Docker", "docker", 940),
            entry("Gradle", "gradle", 930),
            entry("CMake", "cmake", 920),
            entry("VSCode", "vscode", 950),
            entry("Cursor", "cursor", 940),
            entry("Notion", "notion", 940),
            entry("Figma", "figma", 940),
            entry("Excel", "excel", 940),
            entry("Chrome", "chrome", 940),
            entry("Safari", "safari", 930),
            entry("Bilibili", "bilibili", 950),
            entry("YouTube", "youtube", 950),
            entry("Spotify", "spotify", 930),
            entry("Netflix", "netflix", 930),
            entry("Discord", "discord", 930),
            entry("Telegram", "telegram", 940),
            entry("WhatsApp", "whatsapp", 930),
            entry("Slack", "slack", 920),
            entry("Steam", "steam", 930),
            entry("Switch", "switch", 930),
            entry("Bluetooth", "bluetooth", 920),
            entry("TypeScript", "typescript", 940),
            entry("JavaScript", "javascript", 940),
            // 高频日常英文短词
            entry("hello", "hello", 930),
            entry("thanks", "thanks", 930),
            entry("sorry", "sorry", 930),
            entry("please", "please", 930),
            entry("good", "good", 920),
            entry("nice", "nice", 920),
            entry("cool", "cool", 910),
            entry("done", "done", 920),
            entry("wait", "wait", 910),
            entry("soon", "soon", 900),
            entry("push", "push", 920),
            entry("pull", "pull", 910),
            entry("merge", "merge", 920),
            entry("commit", "commit", 920),
            entry("build", "build", 920),
            entry("check", "check", 920),
            entry("debug", "debug", 930),
            entry("release", "release", 920),
            entry("deploy", "deploy", 920),
            entry("update", "update", 920),
            entry("review", "review", 920),
            entry("issue", "issue", 910),
            entry("token", "token", 930),
            entry("model", "model", 930),
            entry("prompt", "prompt", 940),
            entry("agent", "agent", 940),
            entry("email", "email", 930),
            entry("login", "login", 920),
            entry("share", "share", 910),
            entry("cloud", "cloud", 920),
            entry("local", "local", 920),
            entry("server", "server", 920),
            entry("client", "client", 920),
            entry("coffee", "coffee", 910),
            entry("happy", "happy", 910),
            entry("today", "today", 900),
            entry("office", "office", 900),
            entry("online", "online", 910),
            entry("offline", "offline", 910)
        )
    }
}
