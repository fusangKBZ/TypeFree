package com.typefree.core.ime.lexicon

import java.nio.charset.StandardCharsets

data class ScelParseResult(
    val title: String,
    val category: String,
    val description: String,
    val entries: List<LexiconWordEntry>,
    val skippedCount: Int
)

/**
 * Pure Kotlin parser for Sogou `.scel` cell dictionaries.
 *
 * Reads the embedded UTF-16LE pinyin table and homophone groups directly so specialized
 * domain terminology (medical, legal, engineering, idioms, etc.) retains exact Sogou pinyin
 * without polyphone guessing.
 */
object ScelParser {
    private const val PY_TABLE_OFFSET = 0x1540
    private const val WORD_TABLE_OFFSET = 0x2628
    private const val MAX_SCEL_BYTES = 32 * 1024 * 1024

    fun isScelHeader(bytes: ByteArray): Boolean {
        if (bytes.size < WORD_TABLE_OFFSET) return false
        return bytes[0] == 0x40.toByte() &&
            bytes[1] == 0x15.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x00.toByte() &&
            (bytes[4] == 0x44.toByte() || bytes[4] == 0x45.toByte()) &&
            bytes[5] == 0x43.toByte() &&
            bytes[6] == 0x53.toByte() &&
            bytes[7] == 0x01.toByte()
    }

    fun parse(bytes: ByteArray): ScelParseResult {
        require(bytes.size <= MAX_SCEL_BYTES) {
            "搜狗词库文件超过 ${MAX_SCEL_BYTES / (1024 * 1024)} MB 上限"
        }
        require(isScelHeader(bytes)) {
            "不是有效的搜狗细胞词库 (.scel) 文件"
        }

        val title = readUtf16LeString(bytes, 0x130, 0x338 - 0x130)
        val category = readUtf16LeString(bytes, 0x338, 0x540 - 0x338)
        val description = readUtf16LeString(bytes, 0x540, 0xD40 - 0x540)

        val pyTable = HashMap<Int, String>(512)
        var pos = PY_TABLE_OFFSET
        if (pos + 4 <= bytes.size &&
            bytes[pos] == 0x9D.toByte() &&
            bytes[pos + 1] == 0x01.toByte() &&
            bytes[pos + 2] == 0x00.toByte() &&
            bytes[pos + 3] == 0x00.toByte()
        ) {
            pos += 4
        }

        while (pos + 4 <= WORD_TABLE_OFFSET && pos + 4 <= bytes.size) {
            val pyIdx = readU16Le(bytes, pos)
            val pyLen = readU16Le(bytes, pos + 2)
            pos += 4
            if (pyLen <= 0 || pos + pyLen > WORD_TABLE_OFFSET || pos + pyLen > bytes.size) {
                break
            }
            val rawPy = readUtf16LeString(bytes, pos, pyLen)
            pos += pyLen
            val normalized = LocalHanziPinyinConverter.normalizeSyllable(rawPy)
            if (normalized != null) {
                pyTable[pyIdx] = normalized
            }
        }

        val dedup = LinkedHashMap<Pair<String, String>, Int>()
        var skipped = 0
        pos = WORD_TABLE_OFFSET

        while (pos + 4 <= bytes.size) {
            val sameCount = readU16Le(bytes, pos)
            val pyBytesLen = readU16Le(bytes, pos + 2)
            pos += 4
            if (sameCount <= 0 || pyBytesLen <= 0 || pyBytesLen % 2 != 0 || pos + pyBytesLen > bytes.size) {
                break
            }

            val pyCount = pyBytesLen / 2
            val syllables = ArrayList<String>(pyCount)
            var validPinyin = true
            for (i in 0 until pyCount) {
                val pyIdx = readU16Le(bytes, pos + i * 2)
                val syl = pyTable[pyIdx]
                if (syl == null) {
                    validPinyin = false
                } else {
                    syllables.add(syl)
                }
            }
            pos += pyBytesLen
            val pinyinStr = if (validPinyin && syllables.isNotEmpty()) syllables.joinToString(" ") else null

            var truncated = false
            for (i in 0 until sameCount) {
                if (pos + 2 > bytes.size) {
                    truncated = true
                    break
                }
                val wordBytesLen = readU16Le(bytes, pos)
                pos += 2
                if (wordBytesLen <= 0 || pos + wordBytesLen > bytes.size) {
                    truncated = true
                    break
                }
                val word = readUtf16LeString(bytes, pos, wordBytesLen).trim()
                pos += wordBytesLen

                if (pos + 2 > bytes.size) {
                    truncated = true
                    break
                }
                val extLen = readU16Le(bytes, pos)
                pos += 2
                if (pos + extLen > bytes.size) {
                    truncated = true
                    break
                }
                val weight = if (extLen >= 2) {
                    readU16Le(bytes, pos).coerceAtLeast(1)
                } else {
                    100
                }
                pos += extLen

                if (pinyinStr != null &&
                    LocalHanziPinyinConverter.isPureHanzi(word) &&
                    LocalHanziPinyinConverter.hanziLength(word) == syllables.size
                ) {
                    val key = word to pinyinStr
                    val prev = dedup[key]
                    if (prev == null || weight > prev) {
                        dedup[key] = weight
                    }
                } else {
                    skipped++
                }
            }
            if (truncated) break
        }

        val entries = dedup.entries.map { (key, weight) ->
            LexiconWordEntry(word = key.first, pinyin = key.second, weight = weight)
        }
        return ScelParseResult(
            title = title,
            category = category,
            description = description,
            entries = entries,
            skippedCount = skipped
        )
    }

    private fun readU16Le(bytes: ByteArray, offset: Int): Int {
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt() and 0xFF
        return lo or (hi shl 8)
    }

    private fun readUtf16LeString(bytes: ByteArray, offset: Int, maxByteLen: Int): String {
        val end = minOf(bytes.size, offset + maxByteLen)
        var actualEnd = offset
        while (actualEnd + 1 < end) {
            if (bytes[actualEnd] == 0.toByte() && bytes[actualEnd + 1] == 0.toByte()) {
                break
            }
            actualEnd += 2
        }
        if (actualEnd <= offset) return ""
        return String(bytes, offset, actualEnd - offset, StandardCharsets.UTF_16LE).trim()
    }
}
