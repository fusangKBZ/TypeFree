package com.typefree.core.ime.lexicon

import java.io.File
import java.nio.charset.StandardCharsets

enum class PinyinAnnotateMode {
    STANDARD,
    CONTACT_NAME
}

/**
 * Pure local Hanzi -> full-pinyin annotator built from Rime's bundled `8105.dict.yaml`
 * single-character table and optional `base.dict.yaml` phrase table for polyphone disambiguation.
 *
 * Zero network calls, zero external dependencies. Produces lowercase space-separated syllables
 * matching `rime-ice` conventions (e.g. `nv`, `lv`, `chong qing`) so generated `.dict.yaml`
 * tables work across Full Pinyin, 26-key Flypy, 14-key Flypy, and T9.
 */
class LocalHanziPinyinConverter(
    private val charBestPinyin: Map<Int, String>,
    private val phrasePinyin: Map<String, String> = emptyMap()
) {
    val charCount: Int get() = charBestPinyin.size
    val phraseCount: Int get() = phrasePinyin.size

    fun convert(word: String, mode: PinyinAnnotateMode = PinyinAnnotateMode.STANDARD): String? {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return null
        val codePoints = extractCodePoints(trimmed)
        if (codePoints.isEmpty() || !codePoints.all { isHanziCodePoint(it) }) return null

        val syllables = ArrayList<String>(codePoints.size)
        var idx = 0

        if (mode == PinyinAnnotateMode.CONTACT_NAME) {
            if (codePoints.size >= 2) {
                val twoCharPrefix = codePointsToString(codePoints, 0, 2)
                val compound = COMPOUND_SURNAME_POLYPHONES[twoCharPrefix]
                if (compound != null) {
                    syllables.addAll(compound.split(' '))
                    idx = 2
                }
            }
            if (idx == 0) {
                val surname = SURNAME_POLYPHONE_MAP[codePoints[0]]
                if (surname != null) {
                    syllables.add(surname)
                    idx = 1
                }
            }
        } else if (phrasePinyin.isNotEmpty()) {
            phrasePinyin[trimmed]?.let { return it }
        }

        while (idx < codePoints.size) {
            var matchedPhrase: String? = null
            var matchedLen = 0
            if (phrasePinyin.isNotEmpty()) {
                val maxWindow = minOf(4, codePoints.size - idx)
                for (len in maxWindow downTo 2) {
                    val sub = codePointsToString(codePoints, idx, len)
                    val found = phrasePinyin[sub]
                    if (found != null) {
                        matchedPhrase = found
                        matchedLen = len
                        break
                    }
                }
            }
            if (matchedPhrase != null) {
                syllables.addAll(matchedPhrase.split(' '))
                idx += matchedLen
            } else {
                val py = charBestPinyin[codePoints[idx]] ?: return null
                syllables.add(py)
                idx += 1
            }
        }

        if (syllables.size != codePoints.size) return null
        return syllables.joinToString(" ")
    }

    companion object {
        private val VALID_SYLLABLE_REGEX = Regex("^[a-z]{1,6}$")

        private val COMPOUND_SURNAME_POLYPHONES: Map<String, String> = mapOf(
            "万俟" to "mo qi",
            "尉迟" to "yu chi",
            "长孙" to "zhang sun",
            "单于" to "chan yu",
            "乐正" to "yue zheng",
            "令狐" to "ling hu",
            "皇甫" to "huang fu",
            "澹台" to "tan tai",
            "公冶" to "gong ye",
            "宗政" to "zong zheng",
            "濮阳" to "pu yang",
            "淳于" to "chun yu",
            "太叔" to "tai shu",
            "申屠" to "shen tu",
            "公孙" to "gong sun",
            "仲孙" to "zhong sun",
            "轩辕" to "xuan yuan",
            "钟离" to "zhong li",
            "宇文" to "yu wen",
            "慕容" to "mu rong",
            "司徒" to "si tu",
            "司空" to "si kong",
            "司马" to "si ma",
            "上官" to "shang guan",
            "欧阳" to "ou yang",
            "夏侯" to "xia hou",
            "诸葛" to "zhu ge",
            "闻人" to "wen ren",
            "东方" to "dong fang",
            "赫连" to "he lian"
        )

        /**
         * Common Chinese polyphone surnames whose surname reading differs from the highest-frequency
         * everyday character reading.
         */
        private val SURNAME_POLYPHONE_MAP: Map<Int, String> = mapOf(
            '单'.code to "shan",
            '解'.code to "xie",
            '查'.code to "zha",
            '区'.code to "ou",
            '仇'.code to "qiu",
            '朴'.code to "piao",
            '曾'.code to "zeng",
            '任'.code to "ren",
            '盖'.code to "ge",
            '乐'.code to "yue",
            '华'.code to "hua",
            '纪'.code to "ji",
            '繁'.code to "po",
            '柏'.code to "bai",
            '缪'.code to "miao",
            '折'.code to "she",
            '种'.code to "chong",
            '黑'.code to "he",
            '宁'.code to "ning",
            '谌'.code to "shen",
            '冼'.code to "xian",
            '乜'.code to "nie",
            '员'.code to "yun",
            '尉'.code to "yu",
            '葛'.code to "ge",
            '费'.code to "fei",
            '翟'.code to "zhai",
            '覃'.code to "qin",
            '逄'.code to "pang",
            '过'.code to "guo",
            '盛'.code to "sheng",
            '车'.code to "che",
            '句'.code to "gou",
            '都'.code to "du",
            '重'.code to "chong",
            '秘'.code to "bi",
            '薄'.code to "bo",
            '藏'.code to "zang",
            '宿'.code to "su",
            '隽'.code to "juan",
            '艾'.code to "ai",
            '那'.code to "na",
            '燕'.code to "yan",
            '祭'.code to "zhai",
            '曲'.code to "qu",
            '沈'.code to "shen",
            '肖'.code to "xiao",
            '陆'.code to "lu",
            '贾'.code to "jia",
            '石'.code to "shi",
            '冯'.code to "feng",
            '俞'.code to "yu",
            '殷'.code to "yin",
            '仇'.code to "qiu",
            '长'.code to "zhang",
            '朝'.code to "chao",
            '丁'.code to "ding",
            '齐'.code to "qi",
            '隗'.code to "kui",
            '能'.code to "nai",
            '率'.code to "shuai",
            '召'.code to "shao",
            '逢'.code to "pang",
            '万'.code to "wan"
        )

        fun isHanziCodePoint(cp: Int): Boolean {
            return (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2B73F) ||
                (cp in 0x2B740..0x2B81F) ||
                (cp in 0x2B820..0x2CEAF) ||
                (cp in 0x2CEB0..0x2EBEF) ||
                (cp in 0x30000..0x3134F) ||
                (cp in 0xF900..0xFAFF) ||
                cp == 0x3007
        }

        fun isPureHanzi(text: String): Boolean {
            if (text.isEmpty()) return false
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (!isHanziCodePoint(cp)) return false
                i += Character.charCount(cp)
            }
            return true
        }

        fun hanziLength(text: String): Int = text.codePointCount(0, text.length)

        fun normalizeSyllable(raw: String): String? {
            val cleaned = raw.trim()
                .lowercase()
                .replace("ü", "v")
                .replace("u:", "v")
                .filter { it in 'a'..'z' }
            return cleaned.takeIf { VALID_SYLLABLE_REGEX.matches(it) }
        }

        fun normalizePinyinSequence(raw: String, expectedWord: String? = null): String? {
            val tokens = raw.trim()
                .replace("'", " ")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            val normalized = ArrayList<String>(tokens.size)
            for (t in tokens) {
                val n = normalizeSyllable(t) ?: return null
                normalized.add(n)
            }
            if (expectedWord != null && isPureHanzi(expectedWord)) {
                if (normalized.size != hanziLength(expectedWord)) return null
            }
            return normalized.joinToString(" ")
        }

        fun loadFromFiles(charDictFile: File, phraseDictFile: File? = null): LocalHanziPinyinConverter {
            val charMap = HashMap<Int, Pair<String, Long>>(9000)
            if (charDictFile.isFile) {
                charDictFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    parseCharDictLines(lines, charMap)
                }
            }
            val phraseMap = HashMap<String, Pair<String, Long>>(24000)
            if (phraseDictFile != null && phraseDictFile.isFile) {
                phraseDictFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    parsePhraseDictLines(lines, phraseMap)
                }
            }
            return LocalHanziPinyinConverter(
                charBestPinyin = charMap.mapValues { it.value.first },
                phrasePinyin = phraseMap.mapValues { it.value.first }
            )
        }

        fun loadFromLines(
            charDictLines: Sequence<String>,
            phraseDictLines: Sequence<String>? = null
        ): LocalHanziPinyinConverter {
            val charMap = HashMap<Int, Pair<String, Long>>()
            parseCharDictLines(charDictLines, charMap)
            val phraseMap = HashMap<String, Pair<String, Long>>()
            if (phraseDictLines != null) {
                parsePhraseDictLines(phraseDictLines, phraseMap)
            }
            return LocalHanziPinyinConverter(
                charBestPinyin = charMap.mapValues { it.value.first },
                phrasePinyin = phraseMap.mapValues { it.value.first }
            )
        }

        private fun parseCharDictLines(
            lines: Sequence<String>,
            out: MutableMap<Int, Pair<String, Long>>
        ) {
            var inYamlHeader = false
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line == "---") {
                    inYamlHeader = true
                    continue
                }
                if (line == "...") {
                    inYamlHeader = false
                    continue
                }
                if (inYamlHeader) continue

                val parts = line.split('\t')
                if (parts.size < 2) continue
                val word = parts[0].trim()
                if (!isPureHanzi(word) || hanziLength(word) != 1) continue
                val syllable = normalizeSyllable(parts[1]) ?: continue
                val weight = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: 1L
                val cp = word.codePointAt(0)
                val existing = out[cp]
                if (existing == null || weight > existing.second) {
                    out[cp] = syllable to weight
                }
            }
        }

        private fun parsePhraseDictLines(
            lines: Sequence<String>,
            out: MutableMap<String, Pair<String, Long>>
        ) {
            var inYamlHeader = false
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line == "---") {
                    inYamlHeader = true
                    continue
                }
                if (line == "...") {
                    inYamlHeader = false
                    continue
                }
                if (inYamlHeader) continue

                val parts = line.split('\t')
                if (parts.size < 2) continue
                val word = parts[0].trim()
                val len = hanziLength(word)
                if (len !in 2..4 || !isPureHanzi(word)) continue
                val py = normalizePinyinSequence(parts[1], expectedWord = word) ?: continue
                val weight = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: 1L
                val existing = out[word]
                if (existing == null || weight > existing.second) {
                    out[word] = py to weight
                }
            }
        }

        private fun extractCodePoints(text: String): IntArray {
            val count = text.codePointCount(0, text.length)
            val result = IntArray(count)
            var idx = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                result[idx++] = cp
                i += Character.charCount(cp)
            }
            return result
        }

        private fun codePointsToString(codePoints: IntArray, start: Int, len: Int): String {
            val sb = StringBuilder(len)
            for (i in start until (start + len)) {
                sb.appendCodePoint(codePoints[i])
            }
            return sb.toString()
        }
    }
}
