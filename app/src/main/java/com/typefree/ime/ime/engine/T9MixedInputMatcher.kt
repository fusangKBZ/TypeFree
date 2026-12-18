package com.typefree.ime.ime.engine

import android.content.Context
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
 * Lightweight 0ms English & CN-EN mixed-input matcher for T9 9-key Pinyin (`t9`).
 *
 * Maps everyday English words (`en.dict.yaml` + `en_ext.dict.yaml` + high-frequency core) and
 * full-pinyin CN-EN phrases (`en_dicts/cn_en.txt`, e.g. `8726` -> `U盘`, `29426` -> `B站`) onto
 * T9 digit signatures (`2-9`), backed by an exact hash index and an 8-way compact digit Trie for
 * fast 4+ digit prefix completion without bloating `librime`'s `t9` prism.
 */
class T9MixedInputMatcher {

    data class MixedEntry(
        val text: String,
        val lowerCode: String,
        val signature: String,
        val weight: Int,
        val isCnEnMixed: Boolean,
        val isCuratedHighFreq: Boolean = false
    )

    private class DigitTrieNode {
        val children = arrayOfNulls<DigitTrieNode>(8)
        var topEntries: ArrayList<MixedEntry>? = null
    }

    private class IndexSnapshot(
        val entriesBySignature: Map<String, List<MixedEntry>>,
        val prefixTrieRoot: DigitTrieNode,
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
     * Loads `en_dicts/cn_en.txt` + shared English lexicon (`en.dict.yaml` & `en_ext.dict.yaml`)
     * from APK assets and atomically swaps the in-memory index.
     */
    fun loadFromContextAssets(
        context: Context,
        preloadedEnglish: List<CompactEnglishLexicon.EnglishWordEntry>? = null
    ): Int {
        val english = preloadedEnglish ?: CompactEnglishLexicon.loadFromContextAssets(context)
        val cnEnStream = runCatching { context.assets.open(CN_EN_ASSET_PATH) }.getOrNull()
        return try {
            loadFromStreams(cnEnStream = cnEnStream, englishEntries = english)
        } finally {
            runCatching { cnEnStream?.close() }
        }
    }

    /**
     * Loads `en_dicts/cn_en.txt` + shared English lexicon from a Rime shared directory if present.
     */
    fun loadFromRimeSharedDir(
        sharedDir: File,
        preloadedEnglish: List<CompactEnglishLexicon.EnglishWordEntry>? = null
    ): Int {
        val english = preloadedEnglish ?: CompactEnglishLexicon.loadFromRimeSharedDir(sharedDir)
        val cnEnFile = File(sharedDir, CN_EN_RELATIVE_PATH).takeIf { it.isFile && it.length() > 0L }
        val cnEnStream = cnEnFile?.let { runCatching { FileInputStream(it) }.getOrNull() }
        return try {
            loadFromStreams(cnEnStream = cnEnStream, englishEntries = english)
        } finally {
            runCatching { cnEnStream?.close() }
        }
    }

    /**
     * Merges built-in curated entries, optional `cn_en.txt` stream, and shared English lexicon
     * entries into a new atomic [IndexSnapshot].
     */
    fun loadFromStreams(
        cnEnStream: InputStream? = null,
        englishEntries: List<CompactEnglishLexicon.EnglishWordEntry> = CompactEnglishLexicon.builtInHighFreqEntries()
    ): Int {
        val parsed = ArrayList<MixedEntry>(englishEntries.size + 1024)
        val seenTextCode = HashSet<Pair<String, String>>(englishEntries.size + 1024)
        val curatedLowerCodes = HashSet<String>(BUILTIN_ENTRIES.size * 2)

        for (b in BUILTIN_ENTRIES) {
            if (seenTextCode.add(b.text to b.lowerCode)) {
                parsed.add(b)
                if (!b.isCnEnMixed) {
                    curatedLowerCodes.add(b.lowerCode)
                }
            }
        }

        var loadedExternal = 0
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
                                val sig = toT9Signature(rawCode)
                                if (sig.length == rawCode.length && seenTextCode.add(word to rawCode)) {
                                    parsed.add(
                                        MixedEntry(
                                            text = word,
                                            lowerCode = rawCode,
                                            signature = sig,
                                            weight = if (containsCjk(word)) 835 else 660,
                                            isCnEnMixed = containsCjk(word),
                                            isCuratedHighFreq = containsCjk(word) || CompactEnglishLexicon.isCuratedMixedEnglish(word)
                                        )
                                    )
                                    loadedExternal++
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }
        }

        for (en in englishEntries) {
            // Avoid duplicating a lowercase copy when Tier 1 curated casing already owns that code (e.g. "iphone" -> "iPhone")
            if (en.lowerCode in curatedLowerCodes) continue
            if (seenTextCode.add(en.text to en.lowerCode)) {
                val entry = en.toMixedEntry()
                if (entry.signature.length == entry.lowerCode.length) {
                    parsed.add(entry)
                    loadedExternal++
                }
            }
        }

        snapshot = buildSnapshot(parsed)
        return loadedExternal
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
     * Returns matched T9 English & CN-EN candidates for a `2-9` digit sequence.
     */
    fun match(
        digits: String,
        hasRimeChineseCandidates: Boolean,
        existingTexts: Set<String> = emptySet(),
        maxResults: Int = 4
    ): List<FlypyCandidate> {
        if (maxResults <= 0) return emptyList()
        val clean = digits.replace("'", "").trim()
        if (clean.length < 2 || !clean.all { it in '2'..'9' }) {
            return emptyList()
        }

        val snap = snapshot
        val effectiveMax = if (hasRimeChineseCandidates) minOf(maxResults, MAX_RESULTS_WITH_CHINESE) else maxResults
        val minWeightWhenChinesePresent = when (clean.length) {
            2 -> 930
            3 -> 850
            else -> 820
        }

        val exactRaw = snap.entriesBySignature[clean].orEmpty()
            .filter { entry ->
                entry.text !in existingTexts &&
                    (!hasRimeChineseCandidates ||
                        ((entry.isCuratedHighFreq || entry.isCnEnMixed) && effectiveWeight(entry) >= minWeightWhenChinesePresent))
            }
            .sortedWith(
                compareByDescending<MixedEntry> { it.isCnEnMixed }
                    .thenByDescending { effectiveWeight(it) }
                    .thenBy { it.text.length }
            )

        val results = ArrayList<FlypyCandidate>(effectiveMax)
        val seenText = HashSet<String>(existingTexts)

        for (hit in exactRaw) {
            if (seenText.add(hit.text)) {
                results.add(FlypyCandidate(text = hit.text, codeHint = ""))
                if (results.size >= effectiveMax) return results
            }
        }

        // Prefix completion for 4+ digits via compact 8-way Trie (only when no Chinese candidates exist
        // so general English prefix words never crowd out Chinese candidates).
        if (!hasRimeChineseCandidates && clean.length >= 4 && results.size < effectiveMax) {
            val prefixNode = findTrieNode(snap.prefixTrieRoot, clean)
            if (prefixNode != null) {
                val prefixCandidates = prefixNode.topEntries.orEmpty()
                    .asSequence()
                    .filter { it.lowerCode.length > clean.length && it.text !in seenText }
                    .sortedWith(
                        compareByDescending<MixedEntry> { effectiveWeight(it) }
                            .thenBy { it.lowerCode.length }
                    )
                for (cand in prefixCandidates) {
                    if (seenText.add(cand.text)) {
                        results.add(FlypyCandidate(text = cand.text, codeHint = ""))
                        if (results.size >= effectiveMax) return results
                    }
                }
            }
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
            signature = toT9Signature(lowerCode),
            weight = weight,
            isCnEnMixed = false,
            isCuratedHighFreq = false
        )
    }

    companion object {
        const val CN_EN_RELATIVE_PATH = "en_dicts/cn_en.txt"
        const val CN_EN_ASSET_PATH = "rime/$CN_EN_RELATIVE_PATH"
        private const val MAX_TRIE_PREFIX_DEPTH = 10
        private const val MAX_TOP_PER_PREFIX_NODE = 10
        private const val MAX_LEARNED_BOOSTS = 256
        private const val MAX_RESULTS_WITH_CHINESE = 2

        fun letterToT9Digit(ch: Char): Char {
            return when (ch.lowercaseChar()) {
                'a', 'b', 'c' -> '2'
                'd', 'e', 'f' -> '3'
                'g', 'h', 'i' -> '4'
                'j', 'k', 'l' -> '5'
                'm', 'n', 'o' -> '6'
                'p', 'q', 'r', 's' -> '7'
                't', 'u', 'v' -> '8'
                'w', 'x', 'y', 'z' -> '9'
                else -> ch
            }
        }

        fun toT9Signature(code: String): String {
            val sb = StringBuilder(code.length)
            for (ch in code) {
                when {
                    ch in '2'..'9' -> sb.append(ch)
                    ch in 'a'..'z' || ch in 'A'..'Z' -> sb.append(letterToT9Digit(ch))
                }
            }
            return sb.toString()
        }

        private fun containsCjk(text: String): Boolean {
            return text.any { ch -> ch.code in 0x4E00..0x9FFF }
        }

        private fun findTrieNode(root: DigitTrieNode, digits: String): DigitTrieNode? {
            var cur = root
            val maxDepth = minOf(digits.length, MAX_TRIE_PREFIX_DEPTH)
            for (i in 0 until maxDepth) {
                val idx = digits[i] - '2'
                if (idx !in 0..7) return null
                cur = cur.children[idx] ?: return null
            }
            return cur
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
            val comparator = compareByDescending<MixedEntry> { it.weight }
                .thenByDescending { it.isCnEnMixed }
                .thenBy { it.text.length }
            for ((_, list) in grouped) {
                list.sortWith(comparator)
            }

            // Insert highest-weight entries first so each Trie node stores the best Top-K prefix completions.
            sortedForTrie.sortWith(
                compareByDescending<MixedEntry> { it.weight }
                    .thenBy { it.lowerCode.length }
            )
            val trieRoot = DigitTrieNode()
            for (entry in sortedForTrie) {
                val sig = entry.signature
                var cur = trieRoot
                val maxInsertDepth = minOf(sig.length - 1, MAX_TRIE_PREFIX_DEPTH)
                for (i in 0 until maxInsertDepth) {
                    val idx = sig[i] - '2'
                    if (idx !in 0..7) break
                    var next = cur.children[idx]
                    if (next == null) {
                        next = DigitTrieNode()
                        cur.children[idx] = next
                    }
                    cur = next
                    if (i >= 3) { // Prefix length >= 4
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

        private fun entry(text: String, code: String, weight: Int = 920): MixedEntry {
            val lower = code.lowercase(Locale.ROOT)
            return MixedEntry(
                text = text,
                lowerCode = lower,
                signature = toT9Signature(lower),
                weight = weight,
                isCnEnMixed = containsCjk(text),
                isCuratedHighFreq = true
            )
        }

        private val BUILTIN_ENTRIES: List<MixedEntry> = listOf(
            // 高频中英混输（全拼编码）
            entry("卡拉OK", "kalaok", 980),
            entry("OK了", "okle", 955),
            entry("很OK", "henok", 950),
            entry("不OK", "buok", 950),
            entry("B站", "bzhan", 980),
            entry("U盘", "upan", 970),
            entry("T恤", "txu", 960),
            entry("P图", "ptu", 960),
            entry("C位", "cwei", 950),
            entry("A股", "agu", 950),
            entry("X光", "xguang", 940),
            entry("大V", "dav", 940),
            entry("QQ群", "qqqun", 940),
            entry("QQ号", "qqhao", 930),
            entry("Q币", "qbi", 920),
            entry("K歌", "kge", 930),
            entry("AA制", "aazhi", 930),
            entry("AD钙奶", "adgainai", 910),
            entry("AI助手", "aizhushou", 950),
            entry("AI工具", "aigongju", 940),
            entry("AI模型", "aimoxing", 940),
            entry("IP地址", "ipdizhi", 930),
            entry("VIP会员", "viphuiyuan", 920),
            entry("WiFi密码", "wifimima", 940),
            entry("PDF文件", "pdfwenjian", 930),
            entry("PPT模板", "pptmoban", 930),
            // 高频 2 字母日常缩写
            entry("AI", "ai", 970),
            entry("OK", "ok", 970),
            entry("UI", "ui", 935),
            entry("PR", "pr", 930),
            entry("HR", "hr", 930),
            entry("PS", "ps", 930),
            entry("IP", "ip", 930),
            entry("IT", "it", 930),
            entry("VR", "vr", 930),
            entry("AR", "ar", 930),
            entry("PC", "pc", 930),
            entry("OS", "os", 930),
            entry("PM", "pm", 930),
            entry("QA", "qa", 930),
            entry("ID", "id", 930),
            entry("QQ", "qq", 935),
            // 高频 3~4 字母缩写与 AI/科技核心词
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
            entry("SDK", "sdk", 945),
            entry("GPT", "gpt", 965),
            entry("LLM", "llm", 960),
            entry("VLM", "vlm", 940),
            entry("MoE", "moe", 935),
            entry("RAG", "rag", 945),
            entry("MCP", "mcp", 955),
            entry("xAI", "xai", 945),
            entry("GLM", "glm", 945),
            entry("CLI", "cli", 935),
            entry("IDE", "ide", 935),
            entry("CPU", "cpu", 940),
            entry("GPU", "gpu", 950),
            entry("TPU", "tpu", 940),
            entry("NPU", "npu", 935),
            entry("RAM", "ram", 920),
            entry("SSD", "ssd", 920),
            entry("USB", "usb", 930),
            entry("NFC", "nfc", 930),
            entry("GPS", "gps", 930),
            entry("VPN", "vpn", 935),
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
            entry("KTV", "ktv", 940),
            entry("ATM", "atm", 920),
            entry("CBD", "cbd", 920),
            entry("CEO", "ceo", 935),
            entry("CTO", "cto", 925),
            entry("KPI", "kpi", 935),
            entry("OKR", "okr", 935),
            entry("DIY", "diy", 925),
            entry("BGM", "bgm", 935),
            entry("Bug", "bug", 940),
            entry("Git", "git", 940),
            entry("CUDA", "cuda", 940),
            entry("LoRA", "lora", 940),
            entry("vLLM", "vllm", 945),
            entry("Dify", "dify", 940),
            entry("Coze", "coze", 940),
            entry("Qwen", "qwen", 960),
            entry("Kimi", "kimi", 960),
            entry("Grok", "grok", 955),
            entry("Sora", "sora", 950),
            entry("Meta", "meta", 940),
            entry("Rime", "rime", 930),
            // AI 大模型产品、企业与开发生态（规范大小写）
            entry("ChatGPT", "chatgpt", 975),
            entry("DeepSeek", "deepseek", 975),
            entry("Gemini", "gemini", 970),
            entry("Claude", "claude", 970),
            entry("OpenAI", "openai", 965),
            entry("Anthropic", "anthropic", 965),
            entry("Doubao", "doubao", 950),
            entry("MiniMax", "minimax", 950),
            entry("Llama", "llama", 950),
            entry("Mistral", "mistral", 945),
            entry("Cursor", "cursor", 960),
            entry("Copilot", "copilot", 955),
            entry("Windsurf", "windsurf", 950),
            entry("Antigravity", "antigravity", 955),
            entry("Codex", "codex", 950),
            entry("Devin", "devin", 940),
            entry("Perplexity", "perplexity", 950),
            entry("Midjourney", "midjourney", 950),
            entry("Runway", "runway", 940),
            entry("Manus", "manus", 950),
            entry("OpenClaw", "openclaw", 945),
            entry("HuggingFace", "huggingface", 950),
            entry("NVIDIA", "nvidia", 960),
            entry("Ollama", "ollama", 950),
            entry("LMStudio", "lmstudio", 940),
            entry("ComfyUI", "comfyui", 945),
            entry("LangChain", "langchain", 945),
            entry("Agent", "agent", 955),
            entry("Token", "token", 945),
            entry("Prompt", "prompt", 950),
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
            entry("Apple", "apple", 945),
            entry("Microsoft", "microsoft", 945),
            entry("Python", "python", 950),
            entry("Kotlin", "kotlin", 950),
            entry("Java", "java", 940),
            entry("Swift", "swift", 930),
            entry("Rust", "rust", 930),
            entry("Docker", "docker", 940),
            entry("Gradle", "gradle", 930),
            entry("CMake", "cmake", 920),
            entry("VSCode", "vscode", 950),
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
            entry("TypeScript", "typescript", 940),
            entry("JavaScript", "javascript", 940)
        )
    }
}
