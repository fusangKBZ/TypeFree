package com.typefree.ime.ime.engine

/** Sorted 4-bit key sequences plus a flat text buffer. No per-word objects survive loading. */
internal class Flypy14Words private constructor(count: Int) {
    private val keys = LongArray(count)
    private val offsets = IntArray(count + 1)
    private val data = StringBuilder(count * 18)
    data class Word(val text: String, val cost: Int)
    data class Span(val text: String, val exactCode: String, val cost: Int)

    fun endingAt(code: String, end: Int): List<Word> {
        if (end < 2 || 2 * end > code.length) return emptyList()
        val result = ArrayList<Word>()
        for (length in 2..minOf(end, MAX_LENGTH)) {
            val start = 2 * (end - length)
            val packedKey = keyOrInvalid(code, start, 2 * end)
            if (packedKey < 0L) continue
            val index = keys.binarySearch(packedKey)
            if (index < 0) continue
            val stride = 3 * length + 2
            entries@ for (i in offsets[index] until offsets[index + 1] step stride) {
                for (j in 0 until 2 * length) {
                    val token = code[start + j]
                    if (token in 'a'..'z' && token != data[i + j]) continue@entries
                }
                val last = i + 3 * length
                val cost = (data[last] - '0') * 10 + (data[last + 1] - '0')
                result.add(Word(data.substring(i + 2 * length, last), cost))
            }
        }
        return result
    }

    /**
     * Bounded lookup returning compact dictionary spans ending at syllable index [end] (exclusive),
     * preserving each match's exact lowercase Xiaohe reading [Span.exactCode] for DAG verification
     * and polyphone retention.
     */
    fun endingSpansAt(
        code: String,
        end: Int,
        maxPerLength: Int = DEFAULT_MAX_SPANS_PER_LENGTH
    ): List<Span> {
        if (end < 2 || 2 * end > code.length || maxPerLength <= 0) return emptyList()
        val result = ArrayList<Span>()
        for (length in 2..minOf(end, MAX_LENGTH)) {
            val start = 2 * (end - length)
            val packedKey = keyOrInvalid(code, start, 2 * end)
            if (packedKey < 0L) continue
            val index = keys.binarySearch(packedKey)
            if (index < 0) continue
            val stride = 3 * length + 2
            val perLength = ArrayList<Span>(minOf(maxPerLength, 8))
            entries@ for (i in offsets[index] until offsets[index + 1] step stride) {
                for (j in 0 until 2 * length) {
                    val token = code[start + j]
                    if (token in 'a'..'z' && token != data[i + j]) continue@entries
                }
                val wordStart = i + 2 * length
                val last = i + 3 * length
                val cost = (data[last] - '0') * 10 + (data[last + 1] - '0')
                perLength.add(
                    Span(
                        text = data.substring(wordStart, last),
                        exactCode = data.substring(i, wordStart),
                        cost = cost
                    )
                )
            }
            if (perLength.size > maxPerLength) {
                perLength.sortBy { it.cost }
                for (k in 0 until maxPerLength) {
                    result.add(perLength[k])
                }
            } else {
                result.addAll(perLength)
            }
        }
        return result
    }

    companion object {
        private const val MAX_LENGTH = 7
        internal const val MAX_WORD_LENGTH = MAX_LENGTH
        internal const val DEFAULT_MAX_SPANS_PER_LENGTH = 12
        private val tokenIds = IntArray(128).apply {
            val caps = Flypy14KeyHelper.KEY_ROWS.flatten().sortedBy { it.tapToken }
            caps.forEachIndexed { n, cap ->
                this[cap.tapToken.code] = n + 1
                this[cap.leftChar.code] = n + 1
                cap.rightChar?.let { this[it.code] = n + 1 }
            }
        }

        private fun key(code: String, start: Int, end: Int): Long {
            var packed = 0L
            for (i in start until end) packed = (packed shl 4) or tokenIds[code[i].code].toLong()
            return packed
        }

        private fun keyOrInvalid(code: String, start: Int, end: Int): Long {
            var packed = 0L
            for (i in start until end) {
                val chCode = code[i].code
                if (chCode >= tokenIds.size) return -1L
                val id = tokenIds[chCode]
                if (id == 0) return -1L
                packed = (packed shl 4) or id.toLong()
            }
            return packed
        }

        fun load(lines: Sequence<String>): Flypy14Words {
            val iter = lines.filterNot { it.startsWith('#') }.iterator()
            val count = iter.next().toInt()
            return Flypy14Words(count).apply {
                for (i in 0 until count) {
                    val line = iter.next()
                    val split = line.indexOf('\t')
                    require(split in 4..(2 * MAX_LENGTH) && split % 2 == 0)
                    require((line.length - split - 1) % (split * 3 / 2 + 2) == 0)
                    keys[i] = key(line, 0, split)
                    require(i == 0 || keys[i] > keys[i - 1])
                    data.append(line, split + 1, line.length)
                    offsets[i + 1] = data.length
                }
                require(!iter.hasNext())
            }
        }
    }
}
