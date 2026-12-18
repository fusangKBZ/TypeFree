package com.typefree.ime.ime.engine.v2

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.ime.engine.Flypy14PersonalLexicon
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure Kotlin Layer-1 `TDAT2` delta shard writer matching `docs/typeneo-v2-dat-and-eval-spec.md`
 * byte-for-byte.
 *
 * Emits compact `< 50 ms` hot-swappable `.tdat` shards from live hotwords, Rime `.dict.yaml`
 * files, or user lexicon imports without triggering any Rime schema rebuild:
 * - Pure Hanzi multi-char entries (`L = 2..8`) -> sparse `CN_WORDS` (`DIR2_SUF16/32/64`)
 * - Mixed CN-EN / alphanumeric hotwords (`DeepSeek`, `Qwen3.5`, `Citywalk`, `B站`) -> `EN_MIXED`
 * - Shard metadata + sorted UTF-8 tombstones -> `DELTA_META`
 * - Calibrated `log_freq_q8` (no `[40, 400]` weight clamping), IEEE CRC32s, and SHA-256 footer.
 */
object Tdat2DeltaWriter {

    data class DeltaWordInput(
        val text: String,
        val pinyin: String = "",
        val weight: Long = 0L,
        val rank: Int = 0,
        val flags: Int = ENTRY_IS_HOTWORD
    )

    data class BuildSummary(
        val wordEntryCount: Int,
        val enMixedEntryCount: Int,
        val tombstoneCount: Int,
        val byteSize: Int
    )

    const val LAYER_DELTA: Int = 1
    const val LAYER_USER: Int = 2

    const val FLAG_HAS_CN_WORDS: Int = 0x0001
    const val FLAG_HAS_EN_MIXED: Int = 0x0008
    const val FLAG_HAS_SHA256_FOOTER: Int = 0x0010
    const val FLAG_HAS_DELTA_META: Int = 0x0020

    const val SEC_CN_WORDS: Int = 1
    const val SEC_EN_MIXED: Int = 4
    const val SEC_DELTA_META: Int = 5

    const val ENTRY_IS_WORD: Int = 0x01
    const val ENTRY_IS_MIXED: Int = 0x02
    const val ENTRY_IS_EN: Int = 0x04
    const val ENTRY_IS_HOTWORD: Int = 0x10
    const val ENTRY_IS_USER: Int = 0x20
    const val ENTRY_IS_CURATED_MIXED: Int = 0x40
    const val ENTRY_UTF8_OVERFLOW: Int = 0x80

    private const val TDAT2_HEADER_SIZE = 64
    private const val SECTION_DESC_SIZE = 24
    private const val SHA256_FOOTER_SIZE = 32
    private const val TDAT2_VERSION = 2

    private const val INDEX_MODE_DIR2_SUF16 = 2
    private const val INDEX_MODE_DIR2_SUF32 = 4
    private const val INDEX_MODE_DIR2_SUF64 = 5

    // Canonical 14-key dense digit order (0..13), identical to docs/typeneo-v2-dat-and-eval-spec.md §3
    private val LETTER_TO_DIGIT = IntArray(26).apply {
        this['a' - 'a'] = 0; this['s' - 'a'] = 0
        this['b' - 'a'] = 1; this['n' - 'a'] = 1
        this['c' - 'a'] = 2; this['v' - 'a'] = 2
        this['d' - 'a'] = 3; this['f' - 'a'] = 3
        this['e' - 'a'] = 4; this['r' - 'a'] = 4
        this['g' - 'a'] = 5; this['h' - 'a'] = 5
        this['j' - 'a'] = 6; this['k' - 'a'] = 6
        this['o' - 'a'] = 7; this['p' - 'a'] = 7
        this['q' - 'a'] = 8; this['w' - 'a'] = 8
        this['t' - 'a'] = 9; this['y' - 'a'] = 9
        this['u' - 'a'] = 10; this['i' - 'a'] = 10
        this['z' - 'a'] = 11; this['x' - 'a'] = 11
        this['l' - 'a'] = 12
        this['m' - 'a'] = 13
    }

    private val LETTER_IS_RIGHT = BooleanArray(26).apply {
        for (ch in charArrayOf('s', 'n', 'v', 'f', 'r', 'h', 'k', 'p', 'w', 'y', 'i', 'x')) {
            this[ch - 'a'] = true
        }
    }

    fun buildDeltaFromRimeDictFile(
        dictFile: File,
        outFile: File,
        shardName: String,
        sourceFormat: String = "rime_yaml",
        layerId: Int = LAYER_DELTA,
        priorityBiasQ8: Int = 0,
        tombstones: List<String> = emptyList(),
        defaultFlags: Int = ENTRY_IS_HOTWORD
    ): BuildSummary? {
        if (!dictFile.isFile || dictFile.length() <= 0L) return null
        val parsed = ArrayList<DeltaWordInput>(512)
        var inHeader = false
        var sawHeaderMarker = false
        var rank = 0
        dictFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line == "---") {
                    inHeader = true
                    sawHeaderMarker = true
                    continue
                }
                if (line == "...") {
                    inHeader = false
                    continue
                }
                if (inHeader && sawHeaderMarker) continue
                val parts = line.split('\t')
                val word = parts.getOrNull(0)?.trim().orEmpty()
                if (word.isEmpty()) continue
                val pinyin = parts.getOrNull(1)?.trim().orEmpty()
                val weight = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L
                rank++
                parsed.add(
                    DeltaWordInput(
                        text = word,
                        pinyin = pinyin,
                        weight = weight,
                        rank = rank,
                        flags = defaultFlags
                    )
                )
            }
        }
        return writeDeltaShard(
            entries = parsed,
            outFile = outFile,
            shardName = shardName,
            sourceFormat = sourceFormat,
            layerId = layerId,
            priorityBiasQ8 = priorityBiasQ8,
            tombstones = tombstones
        )
    }

    fun writeDeltaShard(
        entries: List<DeltaWordInput>,
        outFile: File,
        shardName: String,
        sourceFormat: String = "hotword_tsv",
        layerId: Int = LAYER_DELTA,
        priorityBiasQ8: Int = 0,
        tombstones: List<String> = emptyList(),
        buildTimestampSec: Long = System.currentTimeMillis() / 1000L
    ): BuildSummary {
        val (bytes, summary) = serializeDeltaShard(
            entries = entries,
            shardName = shardName,
            sourceFormat = sourceFormat,
            layerId = layerId,
            priorityBiasQ8 = priorityBiasQ8,
            tombstones = tombstones,
            buildTimestampSec = buildTimestampSec
        )
        writeAtomic(outFile, bytes)
        return summary
    }

    /**
     * Checks whether an installed `base_v2.tdat` matches the packaged asset's 64-byte `TDAT2`
     * header (which encodes magic, version, flags, file size, build timestamp, and SHA-256 hash),
     * preventing stale cached dictionaries on app upgrades even if byte length is unchanged.
     */
    fun needsBaseAssetRefresh(installedFile: File, expectedHeader64: ByteArray?): Boolean {
        if (!installedFile.isFile || installedFile.length() < 64L) return true
        if (expectedHeader64 == null || expectedHeader64.size < 64) return false
        val actual = ByteArray(64)
        val read = runCatching {
            installedFile.inputStream().use { input ->
                var off = 0
                while (off < 64) {
                    val n = input.read(actual, off, 64 - off)
                    if (n <= 0) break
                    off += n
                }
                off
            }
        }.getOrDefault(0)
        if (read < 64) return true
        for (i in 0 until 64) {
            if (actual[i] != expectedHeader64[i]) return true
        }
        return false
    }

    fun serializeDeltaShard(
        entries: List<DeltaWordInput>,
        shardName: String,
        sourceFormat: String = "hotword_tsv",
        layerId: Int = LAYER_DELTA,
        priorityBiasQ8: Int = 0,
        tombstones: List<String> = emptyList(),
        buildTimestampSec: Long = System.currentTimeMillis() / 1000L
    ): Pair<ByteArray, BuildSummary> {
        // Partition entries into pure-Hanzi CN_WORDS (L=2..8) and EN_MIXED (ASCII / mixed CN-EN / digits)
        val cnBuckets = HashMap<Int, LinkedHashMap<DigitTuple, ArrayList<CnItem>>>()
        val cnDedup = HashSet<String>()
        val enRecords = ArrayList<EnRec>()
        val enDedup = HashSet<Pair<String, String>>()

        for ((idx, entry) in entries.withIndex()) {
            val word = entry.text.trim()
            if (word.isEmpty()) continue
            val logFreqQ8 = calibrateLogFreqQ8(entry.weight, if (entry.rank > 0) entry.rank else idx + 1)

            if (LocalHanziPinyinConverter.isPureHanzi(word)) {
                val cpCount = word.codePointCount(0, word.length)
                if (cpCount !in 2..8) continue
                val normPy = normalizePinyin(entry.pinyin)
                if (normPy.isEmpty()) continue
                val xiaoheCodes = Flypy14PersonalLexicon.encodePinyinToXiaoheCodes(normPy)
                if (xiaoheCodes.isEmpty()) continue
                val isNonBmp = word.length != cpCount
                val itemFlags = (entry.flags or ENTRY_IS_WORD or (if (isNonBmp) ENTRY_UTF8_OVERFLOW else 0)) and 0xFF
                for (xh in xiaoheCodes) {
                    if (xh.length != cpCount * 2) continue
                    val (digits, exactBits) = xiaoheToDigitsAndBits(xh) ?: continue
                    val dedupKey = "$xh\u0000$word"
                    if (!cnDedup.add(dedupKey)) continue
                    val lenMap = cnBuckets.getOrPut(cpCount) { LinkedHashMap() }
                    val bucket = lenMap.getOrPut(DigitTuple(digits)) { ArrayList() }
                    bucket.add(CnItem(logFreqQ8, exactBits, itemFlags, word))
                }
            } else {
                // Mixed CN-EN / pure English / alphanumeric hotwords (DeepSeek, Qwen3.5, Citywalk, B站, ...)
                val hasAsciiAlpha = word.any { it in 'a'..'z' || it in 'A'..'Z' }
                val hasHanzi = word.any { LocalHanziPinyinConverter.isHanziCodePoint(it.code) }
                val lowerCode = resolveMixedLookupCode(word, entry.pinyin, hasHanzi)
                if (lowerCode.isEmpty()) continue
                if (!enDedup.add(lowerCode to word)) continue
                val typeFlag = when {
                    hasHanzi -> ENTRY_IS_MIXED or ENTRY_IS_CURATED_MIXED
                    hasAsciiAlpha -> ENTRY_IS_EN or ENTRY_IS_CURATED_MIXED
                    else -> ENTRY_IS_MIXED
                }
                val itemFlags = (entry.flags or typeFlag) and 0xFF
                enRecords.add(EnRec(lowerCode, word, logFreqQ8, itemFlags))
            }
        }

        val sections = ArrayList<SectionBlob>(3)
        var totalWordEntries = 0
        var totalEnMixedEntries = 0

        if (cnBuckets.isNotEmpty()) {
            val (blob, count) = serializeCnWordsSection(cnBuckets)
            if (count > 0) {
                totalWordEntries = count
                sections.add(SectionBlob(SEC_CN_WORDS, 0, count, blob))
            }
        }

        if (enRecords.isNotEmpty()) {
            val (blob, count) = serializeEnMixedSection(enRecords)
            if (count > 0) {
                totalEnMixedEntries = count
                sections.add(SectionBlob(SEC_EN_MIXED, 0, count, blob))
            }
        }

        val cleanTombstones = tombstones.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val deltaMetaBlob = serializeDeltaMetaSection(
            shardName = shardName.ifBlank { "delta" },
            sourceFormat = sourceFormat.ifBlank { "hotword_tsv" },
            priorityBiasQ8 = priorityBiasQ8,
            tombstones = cleanTombstones
        )
        sections.add(SectionBlob(SEC_DELTA_META, 0, cleanTombstones.size, deltaMetaBlob))

        val assembled = assembleContainer(
            layerId = layerId,
            sections = sections,
            wordEntryCount = totalWordEntries,
            enMixedEntryCount = totalEnMixedEntries,
            buildTimestampSec = buildTimestampSec
        )
        return assembled to BuildSummary(
            wordEntryCount = totalWordEntries,
            enMixedEntryCount = totalEnMixedEntries,
            tombstoneCount = cleanTombstones.size,
            byteSize = assembled.size
        )
    }

    private data class CnItem(
        val logFreqQ8: Short,
        val exactBits: Int,
        val flags: Int,
        val word: String
    )

    private data class EnRec(
        val lowerCode: String,
        val displayText: String,
        val logFreqQ8: Short,
        val flags: Int
    )

    private data class SectionBlob(
        val sectionId: Int,
        val sectionFlags: Int,
        val itemCount: Int,
        val payload: ByteArray
    )

    private class DigitTuple(val digits: IntArray) : Comparable<DigitTuple> {
        override fun compareTo(other: DigitTuple): Int {
            val minLen = minOf(digits.size, other.digits.size)
            for (i in 0 until minLen) {
                val cmp = digits[i].compareTo(other.digits[i])
                if (cmp != 0) return cmp
            }
            return digits.size.compareTo(other.digits.size)
        }

        override fun equals(other: Any?): Boolean =
            other is DigitTuple && digits.contentEquals(other.digits)

        override fun hashCode(): Int = digits.contentHashCode()
    }

    private fun calibrateLogFreqQ8(weight: Long, rank: Int): Short {
        val lf = if (weight > 0L) {
            ln(weight.coerceAtLeast(1L).toDouble() / 1_000_000_000.0)
        } else {
            -6.8 - 0.95 * ln((rank.coerceAtLeast(1) + 4).toDouble())
        }
        return (lf * 256.0).roundToInt().coerceIn(-32768, 32767).toShort()
    }

    private fun normalizePinyin(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.trim()
            .lowercase(Locale.ROOT)
            .replace("'", " ")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() && it.all { ch -> ch in 'a'..'z' } }
            .joinToString(" ")
    }

    private fun resolveMixedLookupCode(word: String, pinyin: String, hasHanzi: Boolean): String {
        val cleanPy = pinyin.trim().lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
        if (hasHanzi && cleanPy.isNotEmpty()) {
            return cleanPy
        }
        val asciiLower = buildString(word.length) {
            for (ch in word) {
                when {
                    ch in 'A'..'Z' -> append(ch.lowercaseChar())
                    ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '+' || ch == '-' -> append(ch)
                }
            }
        }
        return if (asciiLower.any { it in 'a'..'z' || it in '0'..'9' }) asciiLower else cleanPy
    }

    private fun xiaoheToDigitsAndBits(exactXiaohe: String): Pair<IntArray, Int>? {
        val digits = IntArray(exactXiaohe.length)
        var bits = 0
        for (i in exactXiaohe.indices) {
            val ch = exactXiaohe[i]
            if (ch !in 'a'..'z') return null
            val idx = ch - 'a'
            digits[i] = LETTER_TO_DIGIT[idx]
            if (LETTER_IS_RIGHT[idx]) {
                bits = bits or (1 shl i)
            }
        }
        return digits to bits
    }

    private fun packNibbleKey(digits: IntArray, fromIndex: Int): Long {
        var v = 0L
        for (i in fromIndex until digits.size) {
            v = (v shl 4) or (digits[i].toLong() and 0xFL)
        }
        return v
    }

    private fun packEnKey14Unsigned(alphaLower: String): Long {
        val n = minOf(16, alphaLower.length)
        var v = 0L
        for (i in 0 until n) {
            val ch = alphaLower[i]
            if (ch !in 'a'..'z') return 0L
            val d = LETTER_TO_DIGIT[ch - 'a']
            v = v or ((d + 1).toLong() shl (60 - 4 * i))
        }
        return v
    }

    private fun serializeCnWordsSection(
        byLen: Map<Int, LinkedHashMap<DigitTuple, ArrayList<CnItem>>>
    ): Pair<ByteArray, Int> {
        val tableBlobs = HashMap<Int, ByteArray>()
        var totalBuckets = 0
        var totalEntries = 0
        var maxBucketSize = 0

        for (len in 2..8) {
            val bmap = byLen[len] ?: continue
            if (bmap.isEmpty()) continue
            val cap = if (len == 2) 128 else 64
            val sortedBuckets = bmap.entries
                .sortedBy { it.key }
                .map { (tuple, list) ->
                    val sorted = list.sortedWith(
                        compareByDescending<CnItem> { it.logFreqQ8 }
                            .thenBy { it.exactBits }
                            .thenBy { it.word }
                    ).take(cap)
                    if (sorted.size > maxBucketSize) maxBucketSize = sorted.size
                    tuple to sorted
                }

            val numBuckets = sortedBuckets.size
            val numEntries = sortedBuckets.sumOf { it.second.size }
            totalBuckets += numBuckets
            totalEntries += numEntries

            val indexMode = when (len) {
                2, 3 -> INDEX_MODE_DIR2_SUF16
                4, 5 -> INDEX_MODE_DIR2_SUF32
                else -> INDEX_MODE_DIR2_SUF64
            }
            val metaStride = if (len <= 4) 4 else 6

            val prefixCounts = IntArray(196)
            val suffixKeys = LongArray(numBuckets)
            val bucketCounts = ByteArray(numBuckets)
            val blockBases = ArrayList<Int>((numBuckets + 15) / 16)
            val orderedItems = ArrayList<CnItem>(numEntries)
            var cursor = 0

            for (bIdx in sortedBuckets.indices) {
                val (tuple, items) = sortedBuckets[bIdx]
                if ((bIdx and 15) == 0) {
                    blockBases.add(cursor)
                }
                val p = tuple.digits[0] * 14 + tuple.digits[1]
                prefixCounts[p]++
                suffixKeys[bIdx] = packNibbleKey(tuple.digits, 2)
                bucketCounts[bIdx] = items.size.coerceAtMost(255).toByte()
                orderedItems.addAll(items)
                cursor += items.size
            }

            val prefixDir = IntArray(197)
            var acc = 0
            for (i in 0 until 196) {
                prefixDir[i] = acc
                acc += prefixCounts[i]
            }
            prefixDir[196] = acc

            val indexOut = LeBuffer()
            for (v in prefixDir) indexOut.writeU32(v)
            when (indexMode) {
                INDEX_MODE_DIR2_SUF16 -> for (k in suffixKeys) indexOut.writeU16(k.toInt())
                INDEX_MODE_DIR2_SUF32 -> for (k in suffixKeys) indexOut.writeU32(k.toInt())
                else -> {
                    indexOut.align(8)
                    for (k in suffixKeys) indexOut.writeU64(k)
                }
            }

            val countOut = LeBuffer()
            for (b in blockBases) countOut.writeU32(b)
            countOut.writeBytes(bucketCounts)

            val metaOut = LeBuffer()
            val textOut = LeBuffer()
            val utf8Pool = LeBuffer()
            for (item in orderedItems) {
                if (metaStride == 4) {
                    metaOut.writeU8(item.exactBits)
                    metaOut.writeU8(item.flags)
                    metaOut.writeI16(item.logFreqQ8)
                } else {
                    metaOut.writeU16(item.exactBits)
                    metaOut.writeI16(item.logFreqQ8)
                    metaOut.writeU8(item.flags)
                    metaOut.writeU8(0)
                }
                if ((item.flags and ENTRY_UTF8_OVERFLOW) != 0) {
                    val off = utf8Pool.size()
                    utf8Pool.writeBytes(item.word.toByteArray(StandardCharsets.UTF_8))
                    utf8Pool.writeU8(0)
                    textOut.writeU32(off)
                    if (len > 2) {
                        textOut.writeZeros(2 * (len - 2))
                    }
                } else {
                    textOut.writeBytes(item.word.toByteArray(StandardCharsets.UTF_16LE))
                }
            }

            val tbl = LeBuffer()
            tbl.writeZeros(40)
            tbl.align(8)
            val indexOffset = tbl.size()
            tbl.writeBytes(indexOut.toByteArray())
            tbl.align(4)
            val countOffset = tbl.size()
            tbl.writeBytes(countOut.toByteArray())
            tbl.align(4)
            val metaOffset = tbl.size()
            tbl.writeBytes(metaOut.toByteArray())
            tbl.align(2)
            val textOffset = tbl.size()
            tbl.writeBytes(textOut.toByteArray())
            val utf8PoolOffset = if (utf8Pool.size() > 0) tbl.size() else 0
            tbl.writeBytes(utf8Pool.toByteArray())
            tbl.align(8)

            val tblBytes = tbl.toByteArray()
            val bb = ByteBuffer.wrap(tblBytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(0, len.toByte())
            bb.put(1, indexMode.toByte())
            bb.put(2, metaStride.toByte())
            bb.put(3, 4.toByte())
            bb.putInt(4, numBuckets)
            bb.putInt(8, numEntries)
            bb.putInt(12, indexOffset)
            bb.putInt(16, countOffset)
            bb.putInt(20, metaOffset)
            bb.putInt(24, textOffset)
            bb.putInt(28, utf8PoolOffset)
            bb.putInt(32, 0)
            bb.putInt(36, 0)
            tableBlobs[len] = tblBytes
        }

        val sec = LeBuffer()
        sec.writeZeros(48)
        val offsets = IntArray(7)
        for (len in 2..8) {
            val blob = tableBlobs[len] ?: continue
            sec.align(8)
            offsets[len - 2] = sec.size()
            sec.writeBytes(blob)
        }
        val secBytes = sec.toByteArray()
        val bb = ByteBuffer.wrap(secBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 7) {
            bb.putInt(i * 4, offsets[i])
        }
        bb.putInt(28, 0) // overflow_table_offset
        bb.putInt(32, totalBuckets)
        bb.putInt(36, totalEntries)
        bb.putShort(40, maxBucketSize.coerceAtMost(65535).toShort())
        bb.putShort(42, 0)
        bb.putInt(44, 0)
        return secBytes to totalEntries
    }

    private fun serializeEnMixedSection(records: List<EnRec>): Pair<ByteArray, Int> {
        val sorted = records.sortedWith(
            compareBy<EnRec> { it.lowerCode }
                .thenByDescending { it.logFreqQ8 }
                .thenBy { it.displayText }
        )
        val pool = LeBuffer()
        val cache = HashMap<String, Int>(sorted.size * 2)
        fun intern(s: String): Int = cache.getOrPut(s) {
            val off = pool.size()
            pool.writeBytes(s.toByteArray(StandardCharsets.UTF_8))
            pool.writeU8(0)
            off
        }

        val entriesOut = LeBuffer()
        val firstCharCounts = IntArray(27)
        val code14Refs = ArrayList<Triple<Long, Int, Int>>(sorted.size)

        for ((idx, rec) in sorted.withIndex()) {
            val codeOff = intern(rec.lowerCode)
            val textOff = if (rec.displayText == rec.lowerCode) codeOff else intern(rec.displayText)
            val codeByteLen = rec.lowerCode.toByteArray(StandardCharsets.UTF_8).size.coerceAtMost(255)
            entriesOut.writeU32(codeOff)
            entriesOut.writeU32(textOff)
            entriesOut.writeI16(rec.logFreqQ8)
            entriesOut.writeU8(codeByteLen)
            entriesOut.writeU8(rec.flags)

            val c0 = rec.lowerCode[0]
            val slot = if (c0 in 'a'..'z') c0 - 'a' else 26
            firstCharCounts[slot]++

            val alphaProj = rec.lowerCode.filter { it in 'a'..'z' }
            if (alphaProj.isNotEmpty()) {
                val k14 = packEnKey14Unsigned(alphaProj)
                if (k14 != 0L) {
                    code14Refs.add(Triple(k14, -rec.logFreqQ8.toInt(), idx))
                }
            }
        }

        val firstCharDir = IntArray(27)
        var acc = 0
        for (i in 0 until 27) {
            firstCharDir[i] = acc
            acc += firstCharCounts[i]
        }

        code14Refs.sortWith { a, b ->
            val cmp0 = java.lang.Long.compareUnsigned(a.first, b.first)
            if (cmp0 != 0) cmp0
            else if (a.second != b.second) a.second.compareTo(b.second)
            else a.third.compareTo(b.third)
        }
        val code14Out = LeBuffer()
        for ((k14, _, eIdx) in code14Refs) {
            code14Out.writeU64(k14)
            code14Out.writeU32(eIdx)
        }

        val sec = LeBuffer()
        sec.writeZeros(136)
        sec.align(8)
        val entriesOffset = sec.size()
        sec.writeBytes(entriesOut.toByteArray())
        sec.align(8)
        val code14Offset = sec.size()
        sec.writeBytes(code14Out.toByteArray())
        val stringPoolOffset = sec.size()
        sec.writeBytes(pool.toByteArray())
        sec.align(8)

        val secBytes = sec.toByteArray()
        val bb = ByteBuffer.wrap(secBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, sorted.size)
        bb.putInt(4, entriesOffset)
        bb.putInt(8, code14Offset)
        bb.putInt(12, code14Refs.size)
        bb.putInt(16, stringPoolOffset)
        bb.putInt(20, pool.size())
        for (i in 0 until 27) {
            bb.putInt(24 + i * 4, firstCharDir[i])
        }
        bb.putInt(132, 0)
        return secBytes to sorted.size
    }

    private fun serializeDeltaMetaSection(
        shardName: String,
        sourceFormat: String,
        priorityBiasQ8: Int,
        tombstones: List<String>
    ): ByteArray {
        val pool = LeBuffer()
        fun addStr(s: String): Int {
            val off = pool.size()
            pool.writeBytes(s.toByteArray(StandardCharsets.UTF_8))
            pool.writeU8(0)
            return off
        }
        val nameOff = addStr(shardName)
        val fmtOff = addStr(sourceFormat)
        val tsOffs = IntArray(tombstones.size) { addStr(tombstones[it]) }

        val sec = LeBuffer()
        sec.writeZeros(32)
        val tsOffsOffset = sec.size()
        for (off in tsOffs) sec.writeU32(off)
        val poolOffset = sec.size()
        sec.writeBytes(pool.toByteArray())
        sec.align(8)

        val secBytes = sec.toByteArray()
        val bb = ByteBuffer.wrap(secBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, nameOff)
        bb.putInt(4, fmtOff)
        bb.putShort(8, priorityBiasQ8.coerceIn(-32768, 32767).toShort())
        bb.putShort(10, 0)
        bb.putInt(12, tombstones.size)
        bb.putInt(16, tsOffsOffset)
        bb.putInt(20, poolOffset)
        bb.putInt(24, pool.size())
        bb.putInt(28, 0)
        return secBytes
    }

    private fun assembleContainer(
        layerId: Int,
        sections: List<SectionBlob>,
        wordEntryCount: Int,
        enMixedEntryCount: Int,
        buildTimestampSec: Long
    ): ByteArray {
        val sectionCount = sections.size
        val dirSize = sectionCount * SECTION_DESC_SIZE
        val dirEnd = TDAT2_HEADER_SIZE + dirSize
        val firstSecOffset = (dirEnd + 7) and 7.inv()

        val payloadBody = LeBuffer()
        payloadBody.writeZeros(firstSecOffset - TDAT2_HEADER_SIZE)

        var headerFlags = FLAG_HAS_SHA256_FOOTER
        val descs = ArrayList<IntArray>(sectionCount)
        for (sec in sections) {
            when (sec.sectionId) {
                SEC_CN_WORDS -> headerFlags = headerFlags or FLAG_HAS_CN_WORDS
                SEC_EN_MIXED -> headerFlags = headerFlags or FLAG_HAS_EN_MIXED
                SEC_DELTA_META -> headerFlags = headerFlags or FLAG_HAS_DELTA_META
            }
            payloadBody.align(8)
            val secOffset = TDAT2_HEADER_SIZE + payloadBody.size()
            val secCrc = ieeeCrc32(sec.payload)
            payloadBody.writeBytes(sec.payload)
            descs.add(intArrayOf(sec.sectionId, sec.sectionFlags, secOffset, sec.payload.size, sec.itemCount, secCrc))
        }
        payloadBody.align(8)

        val bodyBytes = payloadBody.toByteArray()
        val bodyBb = ByteBuffer.wrap(bodyBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in descs.indices) {
            val d = descs[i]
            val base = i * SECTION_DESC_SIZE
            for (k in 0 until 6) {
                bodyBb.putInt(base + k * 4, d[k])
            }
        }

        val contentCrc32 = ieeeCrc32(bodyBytes)
        val payloadSha256 = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
        val sha256Prefix = ByteBuffer.wrap(payloadSha256, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
        val fileSize = TDAT2_HEADER_SIZE + bodyBytes.size + SHA256_FOOTER_SIZE

        val header = ByteArray(TDAT2_HEADER_SIZE)
        val magic = "TDAT2\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(magic, 0, header, 0, 8)
        val hdrBb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        hdrBb.putShort(0x08, TDAT2_VERSION.toShort())
        hdrBb.putShort(0x0A, headerFlags.toShort())
        hdrBb.put(0x0C, layerId.toByte())
        hdrBb.put(0x0D, sectionCount.toByte())
        hdrBb.putShort(0x0E, TDAT2_HEADER_SIZE.toShort())
        hdrBb.putInt(0x10, fileSize)
        hdrBb.putInt(0x14, TDAT2_HEADER_SIZE)
        hdrBb.putInt(0x18, wordEntryCount)
        hdrBb.putInt(0x1C, 0) // char_entry_count
        hdrBb.putInt(0x20, 0) // lm_transition_count
        hdrBb.putInt(0x24, enMixedEntryCount)
        hdrBb.putInt(0x28, buildTimestampSec.toInt())
        hdrBb.putInt(0x2C, contentCrc32)
        hdrBb.putLong(0x30, sha256Prefix)
        val headerCrc32 = ieeeCrc32(header, 0, 0x38)
        hdrBb.putInt(0x38, headerCrc32)
        hdrBb.putInt(0x3C, 0)

        val full = ByteArray(fileSize)
        System.arraycopy(header, 0, full, 0, TDAT2_HEADER_SIZE)
        System.arraycopy(bodyBytes, 0, full, TDAT2_HEADER_SIZE, bodyBytes.size)
        System.arraycopy(payloadSha256, 0, full, TDAT2_HEADER_SIZE + bodyBytes.size, SHA256_FOOTER_SIZE)
        return full
    }

    private fun ieeeCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value.toInt()
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(data)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (target.exists() && !tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { it.write(data) }
                tmp.delete()
            }
        } else if (!target.exists() && !tmp.renameTo(target)) {
            FileOutputStream(target).use { it.write(data) }
            tmp.delete()
        }
    }

    private class LeBuffer {
        private val out = ByteArrayOutputStream(256)
        fun size(): Int = out.size()
        fun writeU8(v: Int) = out.write(v and 0xFF)
        fun writeU16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun writeI16(v: Short) = writeU16(v.toInt())
        fun writeU32(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeU64(v: Long) {
            for (shift in 0..56 step 8) {
                out.write(((v ushr shift) and 0xFFL).toInt())
            }
        }
        fun writeBytes(b: ByteArray) {
            if (b.isNotEmpty()) out.write(b)
        }
        fun writeZeros(count: Int) {
            repeat(count) { out.write(0) }
        }
        fun align(boundary: Int) {
            val rem = out.size() % boundary
            if (rem != 0) writeZeros(boundary - rem)
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
