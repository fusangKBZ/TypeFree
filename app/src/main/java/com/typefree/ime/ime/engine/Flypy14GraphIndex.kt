package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.CuratedLexiconCatalog
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.RemoteLexiconCatalog
import com.typefree.core.ime.lexicon.UserLexiconSource
import com.typefree.core.ime.lexicon.UserRimeLexiconManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.io.Reader
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Incremental, bounded, low-memory, atomic-snapshot word/character lattice index for 14-key Xiaohe
 * Shuangpin (`double_pinyin_flypy_14`).
 *
 * Indexes valid Hanzi single-character and multi-character entries with explicit pinyin from:
 * - Built-in and full `iDvel/rime-ice` dictionaries (`8105`, `oral_guard`, `base`, `ext`, `others`,
 *   and `tencent` only when explicit pinyin is present)
 * - Currently enabled non-personal extension / curated / hotword dictionaries under
 *   `<sharedDir>/cn_dicts/user_*.dict.yaml`
 *
 * Strictly excludes personal sources (`UserLexiconSource.CONTACTS`, `UserLexiconSource.GBOARD`),
 * which remain isolated in [Flypy14PersonalLexicon].
 *
 * Key guarantees:
 * - Zero disk I/O, zero locking, and minimal allocation on the [endingAt] hot path.
 * - Compact packed primitive-array shards (~35 bytes/entry, zero per-entry heap objects) with
 *   per-file incremental reuse so toggling/updating one dictionary does not re-parse unchanged
 *   `base`/`ext`/`others` files.
 * - Strict exact lowercase glide/swipe matching via [Flypy14PersonalLexicon.encodePinyinToXiaoheCodes]
 *   and [Flypy14PersonalLexicon.exactCodeToMergedKey].
 * - Monotonic generation guards and immediate source invalidation so disabled/uninstalled
 *   dictionaries take effect immediately and stale background refreshes can never overwrite newer
 *   snapshots.
 */
internal class Flypy14GraphIndex internal constructor(
    private val backgroundExecutor: Executor = defaultBackgroundExecutor(),
    private val maxTotalEntries: Int = DEFAULT_MAX_TOTAL_ENTRIES,
    private val maxEntriesPerBucket: Int = DEFAULT_MAX_ENTRIES_PER_BUCKET,
    private val onBeforeBuildForTest: ((Long) -> Unit)? = null,
    private val onBeforeCommitForTest: ((Long) -> Unit)? = null,
    private val defaultCacheDir: File? = null
) {

    constructor() : this(
        backgroundExecutor = defaultBackgroundExecutor(),
        maxTotalEntries = DEFAULT_MAX_TOTAL_ENTRIES,
        maxEntriesPerBucket = DEFAULT_MAX_ENTRIES_PER_BUCKET,
        onBeforeBuildForTest = null,
        onBeforeCommitForTest = null,
        defaultCacheDir = null
    )

    data class Entry(
        val text: String,
        val exactCode: String,
        val weight: Int,
        val source: String
    )

    private data class FileFingerprint(
        val canonicalPath: String,
        val length: Long,
        val lastModified: Long,
        val contentDigest: Long
    )

    private data class DictSourceSpec(
        val sourceId: String,
        val sourceLabel: String,
        val file: File,
        val priority: Int,
        val defaultWeight: Int,
        val maxEntries: Int
    )

    private class MutableEntry(
        val text: String,
        val exactCode: String,
        var weight: Int
    )

    private class CandidateWithPriority(
        val entry: Entry,
        val sourcePriority: Int
    )

    private class DictShard(
        val sourceId: String,
        val sourceLabel: String,
        val sourcePriority: Int,
        val fingerprint: FileFingerprint,
        val entryCount: Int,
        val lengthMask: Int,
        val maxWordLength: Int,
        val budgetLimit: Int,
        val wasTruncated: Boolean,
        private val keyBytes: ByteArray,
        private val tableKeyStart: IntArray,
        private val tableKeyLen: ByteArray,
        private val tableBucketStart: IntArray,
        private val tableBucketCount: IntArray,
        private val textBytes: ByteArray,
        private val textOffsets: IntArray,
        private val exactCodeBytes: ByteArray,
        private val exactCodeOffsets: IntArray,
        private val weights: IntArray
    ) {
        fun findBucketSlot(mergedBuf: CharArray, start: Int, len: Int): Int {
            val mask = tableKeyStart.size - 1
            if (mask < 0) return -1
            var slot = hashAsciiSlice(mergedBuf, start, len) and mask
            while (true) {
                val kStart = tableKeyStart[slot]
                if (kStart < 0) return -1
                if ((tableKeyLen[slot].toInt() and 0xFF) == len &&
                    bytesEqualChars(keyBytes, kStart, mergedBuf, start, len)
                ) {
                    return slot
                }
                slot = (slot + 1) and mask
            }
        }

        fun collectSlotMatches(
            slot: Int,
            compactRaw: CharArray,
            rawStart: Int,
            rawLen: Int,
            hasExactSwipe: Boolean,
            outByText: HashMap<String, CandidateWithPriority>
        ) {
            val bStart = tableBucketStart[slot]
            val bEnd = bStart + tableBucketCount[slot]
            for (idx in bStart until bEnd) {
                val codeStart = exactCodeOffsets[idx]
                val codeLen = exactCodeOffsets[idx + 1] - codeStart
                if (codeLen != rawLen) continue
                if (hasExactSwipe &&
                    !matchesExactSwipesBytes(compactRaw, rawStart, rawLen, exactCodeBytes, codeStart)
                ) {
                    continue
                }
                val weight = weights[idx]
                val textStart = textOffsets[idx]
                val textLen = textOffsets[idx + 1] - textStart
                val text = String(textBytes, textStart, textLen, StandardCharsets.UTF_8)
                val existing = outByText[text]
                if (existing != null) {
                    val existingWeight = existing.entry.weight
                    if (weight < existingWeight) continue
                    if (weight == existingWeight && sourcePriority < existing.sourcePriority) continue
                    val exactCode = String(exactCodeBytes, codeStart, codeLen, StandardCharsets.ISO_8859_1)
                    if (weight == existingWeight &&
                        sourcePriority == existing.sourcePriority &&
                        exactCode >= existing.entry.exactCode
                    ) {
                        continue
                    }
                    outByText[text] = CandidateWithPriority(
                        entry = Entry(
                            text = text,
                            exactCode = exactCode,
                            weight = weight,
                            source = sourceLabel
                        ),
                        sourcePriority = sourcePriority
                    )
                } else {
                    val exactCode = String(exactCodeBytes, codeStart, codeLen, StandardCharsets.ISO_8859_1)
                    outByText[text] = CandidateWithPriority(
                        entry = Entry(
                            text = text,
                            exactCode = exactCode,
                            weight = weight,
                            source = sourceLabel
                        ),
                        sourcePriority = sourcePriority
                    )
                }
            }
        }

        fun writePayloadTo(out: DataOutputStream) {
            out.writeInt(entryCount)
            out.writeInt(lengthMask)
            out.writeInt(maxWordLength)

            out.writeInt(keyBytes.size)
            if (keyBytes.isNotEmpty()) out.write(keyBytes)

            val tableSize = tableKeyStart.size
            out.writeInt(tableSize)
            for (i in 0 until tableSize) out.writeInt(tableKeyStart[i])
            if (tableSize > 0) out.write(tableKeyLen)
            for (i in 0 until tableSize) out.writeInt(tableBucketStart[i])
            for (i in 0 until tableSize) out.writeInt(tableBucketCount[i])

            out.writeInt(textBytes.size)
            if (textBytes.isNotEmpty()) out.write(textBytes)
            for (i in 0..entryCount) out.writeInt(textOffsets[i])

            out.writeInt(exactCodeBytes.size)
            if (exactCodeBytes.isNotEmpty()) out.write(exactCodeBytes)
            for (i in 0..entryCount) out.writeInt(exactCodeOffsets[i])

            for (i in 0 until entryCount) out.writeInt(weights[i])
        }
    }

    private data class Snapshot(
        val shards: List<DictShard>,
        val entryCount: Int,
        val lengthMask: Int,
        val maxWordLength: Int,
        val version: Long,
        val ready: Boolean
    ) {
        companion object {
            val EMPTY = Snapshot(
                shards = emptyList(),
                entryCount = 0,
                lengthMask = 0,
                maxWordLength = 0,
                version = 0L,
                ready = false
            )
        }
    }

    private val effectiveMaxTotalEntries: Int = maxTotalEntries.coerceAtLeast(1)
    private val effectiveMultiCharBucketCap: Int = maxEntriesPerBucket.coerceAtLeast(1)
    private val effectiveSingleCharBucketCap: Int =
        if (maxEntriesPerBucket < DEFAULT_MAX_ENTRIES_PER_BUCKET) {
            maxEntriesPerBucket.coerceAtLeast(1)
        } else {
            maxOf(maxEntriesPerBucket, DEFAULT_MAX_ENTRIES_PER_SINGLE_CHAR_BUCKET)
        }

    private val generation = AtomicLong(0L)
    private val commitLock = Any()
    private val shardCache = HashMap<String, DictShard>()
    private val snapshotRef = AtomicReference(Snapshot.EMPTY)
    private val diskCacheHits = AtomicLong(0L)
    private val diskCacheMisses = AtomicLong(0L)
    private val diskCacheWrites = AtomicLong(0L)
    private val diskCacheCorruptions = AtomicLong(0L)

    val isReady: Boolean
        get() = snapshotRef.get().ready

    val entryCount: Int
        get() = snapshotRef.get().entryCount

    val snapshotVersion: Long
        get() = snapshotRef.get().version

    internal val diskCacheHitsForTest: Long
        get() = diskCacheHits.get()

    internal val diskCacheMissesForTest: Long
        get() = diskCacheMisses.get()

    internal val diskCacheWritesForTest: Long
        get() = diskCacheWrites.get()

    internal val diskCacheCorruptionsForTest: Long
        get() = diskCacheCorruptions.get()

    val activeSources: Set<String>
        get() {
            val shards = snapshotRef.get().shards
            if (shards.isEmpty()) return emptySet()
            val out = LinkedHashSet<String>(shards.size)
            for (shard in shards) {
                out.add(shard.sourceLabel)
            }
            return out
        }

    /**
     * Returns all lattice edges ending at syllable index [end] (exclusive, `[start, end)` in
     * syllable coordinates) for 14-key Xiaohe input [code].
     *
     * - `end` is 1-based in syllables: for a 2-syllable code `"nihc"`, `end = 1` queries `[0, 1)`
     *   (`"ni"`) and `end = 2` queries `[0, 2)` (`"nihc"`) and `[1, 2)` (`"hc"`).
     * - Respects apostrophe (`'`) syllable boundaries and strictly enforces exact lowercase
     *   glide/swipe tokens (`a-z`) against each entry's [Entry.exactCode].
     * - Lock-free, zero disk I/O, bounded output per span length.
     */
    fun endingAt(code: String, end: Int): List<Entry> {
        if (end <= 0 || code.isEmpty()) return emptyList()
        val snap = snapshotRef.get()
        if (snap.shards.isEmpty() || snap.maxWordLength <= 0) return emptyList()

        val first = code[0]
        if (first == ';' || first == '/' || first == '\'' || code[code.lastIndex] == '\'') {
            return emptyList()
        }

        val compactRaw = CharArray(code.length)
        val mergedBuf = CharArray(code.length)
        var compactLen = 0
        var segLen = 0
        for (i in code.indices) {
            val ch = code[i]
            if (ch == '\'') {
                if (segLen == 0 || (segLen and 1) != 0) return emptyList()
                segLen = 0
                continue
            }
            val charCode = ch.code
            if (charCode >= CHAR_TO_MERGED_TOKEN.size) return emptyList()
            val merged = CHAR_TO_MERGED_TOKEN[charCode]
            if (merged == '\u0000') return emptyList()
            compactRaw[compactLen] = ch
            mergedBuf[compactLen] = merged
            compactLen++
            segLen++
        }
        if (segLen == 0 || (segLen and 1) != 0) return emptyList()

        val totalSyllables = compactLen / 2
        if (end > totalSyllables) return emptyList()

        val maxLen = minOf(end, snap.maxWordLength)
        val results = ArrayList<Entry>(32)
        for (len in maxLen downTo 1) {
            val lengthBit = 1 shl len
            if ((snap.lengthMask and lengthBit) == 0) continue
            val rawLen = len * 2
            val rawStart = (end - len) * 2

            var hasExactSwipe = false
            for (i in rawStart until rawStart + rawLen) {
                if (compactRaw[i] in 'a'..'z') {
                    hasExactSwipe = true
                    break
                }
            }

            var bestByText: HashMap<String, CandidateWithPriority>? = null
            for (shard in snap.shards) {
                if ((shard.lengthMask and lengthBit) == 0) continue
                val slot = shard.findBucketSlot(mergedBuf, rawStart, rawLen)
                if (slot < 0) continue
                val sink = bestByText ?: HashMap<String, CandidateWithPriority>(16).also { bestByText = it }
                shard.collectSlotMatches(
                    slot = slot,
                    compactRaw = compactRaw,
                    rawStart = rawStart,
                    rawLen = rawLen,
                    hasExactSwipe = hasExactSwipe,
                    outByText = sink
                )
            }

            val mergedMatches = bestByText
            if (mergedMatches == null || mergedMatches.isEmpty()) continue
            val perLenCap = if (len == 1) {
                minOf(effectiveSingleCharBucketCap, MAX_RESULTS_PER_SINGLE_CHAR_QUERY)
            } else {
                minOf(effectiveMultiCharBucketCap, MAX_RESULTS_PER_MULTI_CHAR_QUERY)
            }
            val sorted = mergedMatches.values.sortedWith(CANDIDATE_COMPARATOR)
            val limit = minOf(sorted.size, perLenCap)
            for (i in 0 until limit) {
                results.add(sorted[i].entry)
            }
        }
        return results
    }

    /**
     * Schedules a non-blocking incremental background refresh from [sharedDir].
     * Unchanged dictionary files reuse their cached compact shards without re-parsing.
     * When [cacheDir] is non-null, built-in public dictionaries (`8105`, `base`, `ext`, `others`)
     * also reuse validated cross-process shard caches stored under [cacheDir].
     */
    fun scheduleRefresh(sharedDir: File, cacheDir: File? = defaultCacheDir): Long {
        val targetGen = generation.incrementAndGet()
        backgroundExecutor.execute {
            runCatching {
                runBuildAndCommit(sharedDir, cacheDir, targetGen, skipIfSupersededBeforeRead = true)
            }
        }
        return targetGen
    }

    /**
     * Synchronously performs an incremental refresh from [sharedDir] and commits atomically if
     * not superseded by a newer refresh, invalidation, or [clear].
     */
    fun refreshFromSharedDirSync(sharedDir: File, cacheDir: File? = defaultCacheDir): Int {
        val targetGen = generation.incrementAndGet()
        runBuildAndCommit(sharedDir, cacheDir, targetGen, skipIfSupersededBeforeRead = false)
        return snapshotRef.get().entryCount
    }

    /**
     * Immediately drops a disabled/uninstalled user lexicon from the active snapshot and bumps the
     * generation counter so any in-flight older background refresh cannot resurrect it.
     */
    fun invalidateUserLexicon(id: String) {
        val cleanId = sanitizeId(id)
        val keys = if (cleanId.isNotEmpty() && cleanId != id) {
            setOf("$USER_SOURCE_ID_PREFIX$cleanId", "$USER_SOURCE_ID_PREFIX$id")
        } else {
            setOf("$USER_SOURCE_ID_PREFIX${cleanId.ifEmpty { id }}")
        }
        invalidateSourceIds(keys)
    }

    /**
     * Immediately drops a dictionary source (e.g. `"tencent"`, `"ext"`, `"user:<id>"`) from the
     * active snapshot and invalidates older in-flight refreshes.
     */
    fun invalidateSource(sourceId: String) {
        if (sourceId.isEmpty()) return
        invalidateSourceIds(setOf(sourceId))
    }

    /**
     * Immediately clears the entire in-memory snapshot and shard cache, invalidating any in-flight
     * older rebuilds.
     */
    fun clear() {
        synchronized(commitLock) {
            val nextGen = generation.incrementAndGet()
            shardCache.clear()
            snapshotRef.set(
                Snapshot(
                    shards = emptyList(),
                    entryCount = 0,
                    lengthMask = 0,
                    maxWordLength = 0,
                    version = nextGen,
                    ready = false
                )
            )
        }
    }

    /**
     * Independent test entry point: replaces the active snapshot from in-memory Rime `.dict.yaml`
     * text contents (`sourceName -> dictYamlContent`) without requiring filesystem state.
     */
    internal fun replaceFromInMemoryDictsForTest(
        dicts: Map<String, String>,
        defaultWeight: Int = DEFAULT_BASE_WEIGHT
    ): Int {
        val targetGen = generation.incrementAndGet()
        val shards = ArrayList<DictShard>(dicts.size)
        var accumulated = 0
        var idx = 0
        for ((sourceName, content) in dicts) {
            val remaining = (effectiveMaxTotalEntries - accumulated).coerceAtLeast(0)
            if (remaining <= 0) break
            val priority = defaultPriorityForSourceName(sourceName, fallbackOrder = idx)
            val fingerprint = FileFingerprint(
                canonicalPath = "memory://$sourceName",
                length = content.length.toLong(),
                lastModified = 0L,
                contentDigest = hashString64(content)
            )
            val shard = buildShardFromReader(
                reader = StringReader(content),
                sourceId = sourceName,
                sourceLabel = sourceName,
                sourcePriority = priority,
                defaultWeight = defaultWeight,
                fingerprint = fingerprint,
                shardEntryBudget = remaining,
                isSuperseded = { targetGen < generation.get() }
            ) ?: return snapshotRef.get().entryCount
            if (shard.entryCount > 0) {
                shards.add(shard)
                accumulated += shard.entryCount
            }
            idx++
        }
        val built = buildSnapshotHeader(shards, targetGen, ready = true)
        synchronized(commitLock) {
            if (targetGen != generation.get()) return snapshotRef.get().entryCount
            shardCache.clear()
            for (shard in shards) {
                shardCache[shard.sourceId] = shard
            }
            snapshotRef.set(built)
        }
        return built.entryCount
    }

    private fun invalidateSourceIds(sourceIds: Set<String>) {
        synchronized(commitLock) {
            val nextGen = generation.incrementAndGet()
            for (id in sourceIds) {
                shardCache.remove(id)
            }
            val current = snapshotRef.get()
            val remaining = current.shards.filter { it.sourceId !in sourceIds }
            snapshotRef.set(buildSnapshotHeader(remaining, nextGen, ready = current.ready))
        }
    }

    private fun runBuildAndCommit(
        sharedDir: File,
        cacheDir: File?,
        targetGen: Long,
        skipIfSupersededBeforeRead: Boolean
    ): Boolean {
        onBeforeBuildForTest?.invoke(targetGen)
        if (skipIfSupersededBeforeRead && targetGen < generation.get()) {
            return false
        }

        val cachedSnapshot: Map<String, DictShard> = synchronized(commitLock) {
            if (shardCache.isEmpty()) emptyMap() else HashMap(shardCache)
        }

        val safeCacheDir = cacheDir?.takeUnless { isPathInside(it, sharedDir) }

        val built = buildSnapshotIncremental(
            sharedDir = sharedDir,
            cacheDir = safeCacheDir,
            targetGen = targetGen,
            previousShards = cachedSnapshot
        ) ?: return false

        onBeforeCommitForTest?.invoke(targetGen)
        synchronized(commitLock) {
            if (targetGen != generation.get()) {
                return false
            }
            shardCache.clear()
            for (shard in built.shards) {
                shardCache[shard.sourceId] = shard
            }
            snapshotRef.set(built)
            return true
        }
    }

    private fun buildSnapshotIncremental(
        sharedDir: File,
        cacheDir: File?,
        targetGen: Long,
        previousShards: Map<String, DictShard>
    ): Snapshot? {
        val sources = discoverActiveDictSources(sharedDir)
        if (targetGen < generation.get()) return null
        if (sources.isEmpty()) {
            return Snapshot(
                shards = emptyList(),
                entryCount = 0,
                lengthMask = 0,
                maxWordLength = 0,
                version = targetGen,
                ready = true
            )
        }

        val activeShards = ArrayList<DictShard>(sources.size)
        var accumulatedEntries = 0

        for (spec in sources) {
            if (targetGen < generation.get()) return null
            val remainingBudget = (effectiveMaxTotalEntries - accumulatedEntries).coerceAtLeast(0)
            if (remainingBudget <= 0) break

            val shardBudget = minOf(spec.maxEntries, remainingBudget)
            val file = spec.file
            if (!file.isFile || file.length() !in 1L..MAX_FILE_BYTES) continue

            val fingerprint = computeFileFingerprint(file) ?: continue
            val cached = previousShards[spec.sourceId]
            val shard = if (cached != null &&
                cached.fingerprint == fingerprint &&
                cached.sourceLabel == spec.sourceLabel &&
                cached.sourcePriority == spec.priority &&
                cached.entryCount <= shardBudget &&
                (!cached.wasTruncated || cached.budgetLimit == shardBudget)
            ) {
                cached
            } else {
                loadOrBuildShard(
                    spec = spec,
                    fingerprint = fingerprint,
                    shardEntryBudget = shardBudget,
                    cacheDir = cacheDir,
                    isSuperseded = { targetGen < generation.get() }
                ) ?: return null
            }

            if (shard.entryCount > 0) {
                activeShards.add(shard)
                accumulatedEntries += shard.entryCount
            }
        }

        if (targetGen < generation.get()) return null
        return buildSnapshotHeader(activeShards, targetGen, ready = true)
    }

    private fun loadOrBuildShard(
        spec: DictSourceSpec,
        fingerprint: FileFingerprint,
        shardEntryBudget: Int,
        cacheDir: File?,
        isSuperseded: () -> Boolean
    ): DictShard? {
        val useDiskCache = cacheDir != null && spec.sourceId in CACHEABLE_BUILTIN_SOURCE_IDS
        if (!useDiskCache) {
            return buildShardFromFile(
                spec = spec,
                fingerprint = fingerprint,
                shardEntryBudget = shardEntryBudget,
                isSuperseded = isSuperseded
            )
        }

        val sourceSha256 = computeFullFileSha256(spec.file)
        if (isSuperseded()) return null

        val targetCacheDir = cacheDir!!
        if (sourceSha256 != null) {
            val fromDisk = readValidatedDiskCache(
                cacheDir = targetCacheDir,
                spec = spec,
                fingerprint = fingerprint,
                sourceSha256 = sourceSha256,
                shardEntryBudget = shardEntryBudget
            )
            if (fromDisk != null) {
                diskCacheHits.incrementAndGet()
                return fromDisk
            }
            diskCacheMisses.incrementAndGet()
        }

        val built = buildShardFromFile(
            spec = spec,
            fingerprint = fingerprint,
            shardEntryBudget = shardEntryBudget,
            isSuperseded = isSuperseded
        ) ?: return null

        if (sourceSha256 != null && !isSuperseded()) {
            if (writeDiskCacheAtomically(targetCacheDir, spec, sourceSha256, built, isSuperseded)) {
                diskCacheWrites.incrementAndGet()
            }
        }
        return built
    }

    private fun readValidatedDiskCache(
        cacheDir: File,
        spec: DictSourceSpec,
        fingerprint: FileFingerprint,
        sourceSha256: ByteArray,
        shardEntryBudget: Int
    ): DictShard? {
        val cacheFile = shardCacheFile(cacheDir, spec.sourceId)
        if (!cacheFile.isFile) return null
        val cacheLen = cacheFile.length()
        if (cacheLen !in MIN_CACHE_FILE_BYTES..MAX_CACHE_FILE_BYTES) {
            markDiskCacheCorrupted(cacheFile)
            return null
        }

        var corrupted = false
        val loaded = try {
            val payloadDigest = MessageDigest.getInstance("SHA-256")
            FileInputStream(cacheFile).use { fis ->
                val bis = BufferedInputStream(fis, CACHE_IO_BUFFER_BYTES)
                val dis = DigestInputStream(bis, payloadDigest)
                val input = DataInputStream(dis)

                val magic = input.readInt()
                if (magic != CACHE_MAGIC) {
                    corrupted = true
                    return@use null
                }
                val formatVersion = input.readInt()
                val encodingVersion = input.readInt()
                val minWordLen = input.readInt()
                val maxWordLen = input.readInt()
                val singleCap = input.readInt()
                val multiCap = input.readInt()

                if (formatVersion != CACHE_FORMAT_VERSION ||
                    encodingVersion != CACHE_ENCODING_VERSION ||
                    minWordLen != MIN_WORD_LENGTH ||
                    maxWordLen != MAX_WORD_LENGTH ||
                    singleCap != effectiveSingleCharBucketCap ||
                    multiCap != effectiveMultiCharBucketCap
                ) {
                    return@use null
                }

                val cachedSourceId = input.readUTF()
                val cachedSourceLabel = input.readUTF()
                val cachedPriority = input.readInt()
                val cachedDefaultWeight = input.readInt()
                val cachedBudgetLimit = input.readInt()
                val cachedWasTruncated = input.readBoolean()
                val cachedSourceLength = input.readLong()
                val cachedSourceSha = ByteArray(SHA256_BYTES)
                input.readFully(cachedSourceSha)

                if (cachedSourceId != spec.sourceId ||
                    cachedSourceLabel != spec.sourceLabel ||
                    cachedPriority != spec.priority ||
                    cachedDefaultWeight != spec.defaultWeight ||
                    cachedSourceLength != fingerprint.length ||
                    !cachedSourceSha.contentEquals(sourceSha256)
                ) {
                    return@use null
                }

                val entryCount = input.readInt()
                val lengthMask = input.readInt()
                val shardMaxWordLength = input.readInt()

                if (entryCount < 0 || entryCount > MAX_CACHED_ENTRIES_PER_SHARD) {
                    corrupted = true
                    return@use null
                }
                if (entryCount > shardEntryBudget || (cachedWasTruncated && cachedBudgetLimit != shardEntryBudget)) {
                    return@use null
                }
                if (shardMaxWordLength < 0 || shardMaxWordLength > MAX_WORD_LENGTH) {
                    corrupted = true
                    return@use null
                }

                val keyBytesLen = input.readInt()
                if (keyBytesLen < 0 || keyBytesLen > MAX_CACHE_BYTES_ARRAY) {
                    corrupted = true
                    return@use null
                }
                val keyBytes = ByteArray(keyBytesLen)
                if (keyBytesLen > 0) input.readFully(keyBytes)

                val tableSize = input.readInt()
                val validTableSize = if (entryCount == 0) {
                    tableSize == 0
                } else {
                    tableSize in 8..MAX_CACHE_TABLE_SIZE && (tableSize and (tableSize - 1)) == 0
                }
                if (!validTableSize) {
                    corrupted = true
                    return@use null
                }
                val tableKeyStart = IntArray(tableSize)
                for (i in 0 until tableSize) tableKeyStart[i] = input.readInt()
                val tableKeyLen = ByteArray(tableSize)
                if (tableSize > 0) input.readFully(tableKeyLen)
                val tableBucketStart = IntArray(tableSize)
                for (i in 0 until tableSize) tableBucketStart[i] = input.readInt()
                val tableBucketCount = IntArray(tableSize)
                for (i in 0 until tableSize) tableBucketCount[i] = input.readInt()

                val textBytesLen = input.readInt()
                if (textBytesLen < 0 || textBytesLen > MAX_CACHE_BYTES_ARRAY) {
                    corrupted = true
                    return@use null
                }
                val textBytes = ByteArray(textBytesLen)
                if (textBytesLen > 0) input.readFully(textBytes)
                val textOffsets = IntArray(entryCount + 1)
                for (i in 0..entryCount) textOffsets[i] = input.readInt()

                val exactCodeBytesLen = input.readInt()
                if (exactCodeBytesLen < 0 || exactCodeBytesLen > MAX_CACHE_BYTES_ARRAY) {
                    corrupted = true
                    return@use null
                }
                val exactCodeBytes = ByteArray(exactCodeBytesLen)
                if (exactCodeBytesLen > 0) input.readFully(exactCodeBytes)
                val exactCodeOffsets = IntArray(entryCount + 1)
                for (i in 0..entryCount) exactCodeOffsets[i] = input.readInt()

                val weights = IntArray(entryCount)
                for (i in 0 until entryCount) weights[i] = input.readInt()

                dis.on(false)
                val actualPayloadSha = payloadDigest.digest()
                val storedPayloadSha = ByteArray(SHA256_BYTES)
                input.readFully(storedPayloadSha)
                if (input.read() != -1 || !actualPayloadSha.contentEquals(storedPayloadSha)) {
                    corrupted = true
                    return@use null
                }

                if (!validateShardStructure(
                        entryCount = entryCount,
                        keyBytes = keyBytes,
                        tableKeyStart = tableKeyStart,
                        tableKeyLen = tableKeyLen,
                        tableBucketStart = tableBucketStart,
                        tableBucketCount = tableBucketCount,
                        textBytes = textBytes,
                        textOffsets = textOffsets,
                        exactCodeBytes = exactCodeBytes,
                        exactCodeOffsets = exactCodeOffsets
                    )
                ) {
                    corrupted = true
                    return@use null
                }

                DictShard(
                    sourceId = spec.sourceId,
                    sourceLabel = spec.sourceLabel,
                    sourcePriority = spec.priority,
                    fingerprint = fingerprint,
                    entryCount = entryCount,
                    lengthMask = lengthMask,
                    maxWordLength = shardMaxWordLength,
                    budgetLimit = cachedBudgetLimit,
                    wasTruncated = cachedWasTruncated,
                    keyBytes = keyBytes,
                    tableKeyStart = tableKeyStart,
                    tableKeyLen = tableKeyLen,
                    tableBucketStart = tableBucketStart,
                    tableBucketCount = tableBucketCount,
                    textBytes = textBytes,
                    textOffsets = textOffsets,
                    exactCodeBytes = exactCodeBytes,
                    exactCodeOffsets = exactCodeOffsets,
                    weights = weights
                )
            }
        } catch (_: Exception) {
            corrupted = true
            null
        }

        if (corrupted) {
            markDiskCacheCorrupted(cacheFile)
        }
        return loaded
    }

    private fun writeDiskCacheAtomically(
        cacheDir: File,
        spec: DictSourceSpec,
        sourceSha256: ByteArray,
        shard: DictShard,
        isSuperseded: () -> Boolean
    ): Boolean {
        if (!cacheDir.exists() && !cacheDir.mkdirs() && !cacheDir.isDirectory) return false
        val targetFile = shardCacheFile(cacheDir, spec.sourceId)
        val tmpFile = File(
            cacheDir,
            "${spec.sourceId}$CACHE_FILE_SUFFIX.${System.nanoTime()}.${Thread.currentThread().id}.tmp"
        )
        return try {
            val payloadDigest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(tmpFile).use { fos ->
                val bos = BufferedOutputStream(fos, CACHE_IO_BUFFER_BYTES)
                val dos = DigestOutputStream(bos, payloadDigest)
                val out = DataOutputStream(dos)

                out.writeInt(CACHE_MAGIC)
                out.writeInt(CACHE_FORMAT_VERSION)
                out.writeInt(CACHE_ENCODING_VERSION)
                out.writeInt(MIN_WORD_LENGTH)
                out.writeInt(MAX_WORD_LENGTH)
                out.writeInt(effectiveSingleCharBucketCap)
                out.writeInt(effectiveMultiCharBucketCap)

                out.writeUTF(spec.sourceId)
                out.writeUTF(spec.sourceLabel)
                out.writeInt(spec.priority)
                out.writeInt(spec.defaultWeight)
                out.writeInt(shard.budgetLimit)
                out.writeBoolean(shard.wasTruncated)
                out.writeLong(shard.fingerprint.length)
                out.write(sourceSha256)

                shard.writePayloadTo(out)
                out.flush()

                dos.on(false)
                val payloadSha = payloadDigest.digest()
                out.write(payloadSha)
                out.flush()
            }

            if (isSuperseded() || tmpFile.length() !in MIN_CACHE_FILE_BYTES..MAX_CACHE_FILE_BYTES) {
                runCatching { tmpFile.delete() }
                return false
            }

            if (!tmpFile.renameTo(targetFile)) {
                if (targetFile.exists()) {
                    runCatching { targetFile.delete() }
                }
                if (!tmpFile.renameTo(targetFile)) {
                    runCatching { tmpFile.delete() }
                    return false
                }
            }
            true
        } catch (_: Exception) {
            runCatching { tmpFile.delete() }
            false
        }
    }

    private fun markDiskCacheCorrupted(cacheFile: File) {
        diskCacheCorruptions.incrementAndGet()
        runCatching { cacheFile.delete() }
    }

    private fun buildShardFromFile(
        spec: DictSourceSpec,
        fingerprint: FileFingerprint,
        shardEntryBudget: Int,
        isSuperseded: () -> Boolean
    ): DictShard? {
        return runCatching {
            InputStreamReader(FileInputStream(spec.file), StandardCharsets.UTF_8).use { reader ->
                buildShardFromReader(
                    reader = reader,
                    sourceId = spec.sourceId,
                    sourceLabel = spec.sourceLabel,
                    sourcePriority = spec.priority,
                    defaultWeight = spec.defaultWeight,
                    fingerprint = fingerprint,
                    shardEntryBudget = shardEntryBudget,
                    isSuperseded = isSuperseded
                )
            }
        }.getOrElse {
            emptyShard(spec.sourceId, spec.sourceLabel, spec.priority, fingerprint, shardEntryBudget)
        }
    }

    private fun buildShardFromReader(
        reader: Reader,
        sourceId: String,
        sourceLabel: String,
        sourcePriority: Int,
        defaultWeight: Int,
        fingerprint: FileFingerprint,
        shardEntryBudget: Int,
        isSuperseded: () -> Boolean
    ): DictShard? {
        val buckets = HashMap<String, ArrayList<MutableEntry>>(256)
        var totalEntries = 0
        var wasTruncated = false

        BufferedReader(reader, STREAM_BUFFER_CHARS).use { br ->
            var inHeader = false
            var isFirstLine = true
            var linesScanned = 0
            var rawLine = br.readLine()
            while (rawLine != null) {
                if ((linesScanned and 0x3FF) == 0 && isSuperseded()) {
                    return null
                }
                if (linesScanned >= MAX_LINES_PER_FILE) {
                    wasTruncated = true
                    break
                }
                linesScanned++

                val line = if (isFirstLine) {
                    isFirstLine = false
                    rawLine.removePrefix("\uFEFF")
                } else {
                    rawLine
                }

                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    rawLine = br.readLine()
                    continue
                }
                if (!inHeader && trimmed == "---") {
                    inHeader = true
                    rawLine = br.readLine()
                    continue
                }
                if (inHeader) {
                    if (trimmed == "...") {
                        inHeader = false
                    }
                    rawLine = br.readLine()
                    continue
                }

                val delta = consumeDictLine(
                    line = line,
                    defaultWeight = defaultWeight,
                    buckets = buckets,
                    currentTotalEntries = totalEntries,
                    shardEntryBudget = shardEntryBudget
                )
                if (delta > 0) {
                    totalEntries += delta
                } else if (delta == DELTA_TRUNCATED) {
                    wasTruncated = true
                }

                rawLine = br.readLine()
            }
        }

        if (isSuperseded()) return null
        if (buckets.isEmpty() || totalEntries == 0) {
            return emptyShard(sourceId, sourceLabel, sourcePriority, fingerprint, shardEntryBudget)
        }

        return packShard(
            sourceId = sourceId,
            sourceLabel = sourceLabel,
            sourcePriority = sourcePriority,
            fingerprint = fingerprint,
            budgetLimit = shardEntryBudget,
            wasTruncated = wasTruncated,
            buckets = buckets,
            totalEntries = totalEntries
        )
    }

    private fun consumeDictLine(
        line: String,
        defaultWeight: Int,
        buckets: HashMap<String, ArrayList<MutableEntry>>,
        currentTotalEntries: Int,
        shardEntryBudget: Int
    ): Int {
        val firstTab = line.indexOf('\t')
        if (firstTab <= 0 || firstTab >= line.lastIndex) return 0

        val word = line.substring(0, firstTab).trim()
        if (!LocalHanziPinyinConverter.isPureHanzi(word)) return 0
        val wordLen = LocalHanziPinyinConverter.hanziLength(word)
        if (wordLen !in MIN_WORD_LENGTH..MAX_WORD_LENGTH) return 0

        val secondTab = line.indexOf('\t', firstTab + 1)
        val rawPinyin = if (secondTab > firstTab) {
            line.substring(firstTab + 1, secondTab).trim()
        } else {
            line.substring(firstTab + 1).trim()
        }
        if (!isExplicitPinyinField(rawPinyin)) return 0

        val normalizedPinyin = LocalHanziPinyinConverter.normalizePinyinSequence(
            raw = rawPinyin,
            expectedWord = word
        ) ?: return 0

        val exactCodes = encodePinyinToXiaoheCodes(normalizedPinyin)
        if (exactCodes.isEmpty()) return 0

        val weight = if (secondTab > firstTab) {
            val thirdTab = line.indexOf('\t', secondTab + 1)
            val rawWeight = if (thirdTab > secondTab) {
                line.substring(secondTab + 1, thirdTab).trim()
            } else {
                line.substring(secondTab + 1).trim()
            }
            parseWeight(rawWeight, defaultWeight)
        } else {
            defaultWeight
        }

        val bucketCap = if (wordLen == 1) effectiveSingleCharBucketCap else effectiveMultiCharBucketCap
        var addedCount = 0
        var truncated = false
        for (exactCode in exactCodes) {
            val mergedKey = Flypy14PersonalLexicon.exactCodeToMergedKey(exactCode) ?: continue
            val existingBucket = buckets[mergedKey]
            if (existingBucket == null) {
                if (currentTotalEntries + addedCount >= shardEntryBudget) {
                    truncated = true
                    continue
                }
                val newBucket = ArrayList<MutableEntry>(4)
                newBucket.add(MutableEntry(word, exactCode, weight))
                buckets[mergedKey] = newBucket
                addedCount++
                continue
            }

            // Deduplicate identical (word, exactCode) in place by max weight.
            var foundExisting = false
            for (i in existingBucket.indices) {
                val entry = existingBucket[i]
                if (entry.text == word && entry.exactCode == exactCode) {
                    if (weight > entry.weight) {
                        entry.weight = weight
                    }
                    foundExisting = true
                    break
                }
            }
            if (foundExisting) continue

            if (existingBucket.size < bucketCap) {
                if (currentTotalEntries + addedCount < shardEntryBudget) {
                    existingBucket.add(MutableEntry(word, exactCode, weight))
                    addedCount++
                } else {
                    truncated = true
                }
            } else {
                truncated = true
                tryReplaceInFullBucket(existingBucket, word, exactCode, weight, bucketCap)
            }
        }

        return if (addedCount > 0) addedCount else if (truncated) DELTA_TRUNCATED else 0
    }

    /**
     * ExactCode-fair bounded replacement for a full merged-key bucket: ensures high-frequency
     * entries of one Xiaohe reading cannot completely starve another valid Xiaohe reading that
     * shares the same 14-key merged tokens (e.g. `UU` covering `shi`/`chi`/`shu`/`chu`).
     */
    private fun tryReplaceInFullBucket(
        bucket: ArrayList<MutableEntry>,
        word: String,
        exactCode: String,
        weight: Int,
        bucketCap: Int
    ) {
        val protectedPerExactCode = minOf(MIN_PROTECTED_PER_EXACT_CODE, maxOf(1, bucketCap / 4))
        var sameCodeCount = 0
        var weakestSameIdx = -1
        var weakestSameWeight = Int.MAX_VALUE
        var weakestOverallIdx = -1
        var weakestOverallWeight = Int.MAX_VALUE

        for (i in bucket.indices) {
            val e = bucket[i]
            if (e.weight < weakestOverallWeight) {
                weakestOverallWeight = e.weight
                weakestOverallIdx = i
            }
            if (e.exactCode == exactCode) {
                sameCodeCount++
                if (e.weight < weakestSameWeight) {
                    weakestSameWeight = e.weight
                    weakestSameIdx = i
                }
            }
        }

        // If this exactCode already has enough representation, only upgrade within this exactCode
        // or beat the overall weakest slot if it belongs to an over-represented exactCode.
        if (sameCodeCount >= protectedPerExactCode) {
            if (weakestOverallIdx >= 0 && weight > weakestOverallWeight) {
                val targetCode = bucket[weakestOverallIdx].exactCode
                var targetCodeCount = 0
                for (i in bucket.indices) {
                    if (bucket[i].exactCode == targetCode) targetCodeCount++
                }
                if (targetCode == exactCode || targetCodeCount > protectedPerExactCode) {
                    bucket[weakestOverallIdx] = MutableEntry(word, exactCode, weight)
                    return
                }
            }
            if (weakestSameIdx >= 0 && weight > weakestSameWeight) {
                bucket[weakestSameIdx] = MutableEntry(word, exactCode, weight)
            }
            return
        }

        // Under-represented exactCode: prefer evicting the weakest entry from an over-represented
        // exactCode so exact swipe queries always retain top entries for every reading.
        val countsByCode = HashMap<String, Int>(8)
        for (i in bucket.indices) {
            val c = bucket[i].exactCode
            countsByCode[c] = (countsByCode[c] ?: 0) + 1
        }
        var victimIdx = -1
        var victimWeight = Int.MAX_VALUE
        for (i in bucket.indices) {
            val e = bucket[i]
            if ((countsByCode[e.exactCode] ?: 0) > protectedPerExactCode && e.weight < victimWeight) {
                victimWeight = e.weight
                victimIdx = i
            }
        }
        if (victimIdx >= 0) {
            bucket[victimIdx] = MutableEntry(word, exactCode, weight)
        } else if (weakestOverallIdx >= 0 && weight > weakestOverallWeight) {
            bucket[weakestOverallIdx] = MutableEntry(word, exactCode, weight)
        }
    }

    private fun packShard(
        sourceId: String,
        sourceLabel: String,
        sourcePriority: Int,
        fingerprint: FileFingerprint,
        budgetLimit: Int,
        wasTruncated: Boolean,
        buckets: HashMap<String, ArrayList<MutableEntry>>,
        totalEntries: Int
    ): DictShard {
        val bucketCount = buckets.size
        val tableSize = nextPowerOfTwo(maxOf(8, (bucketCount * 10) / 6 + 2))
        val tableMask = tableSize - 1

        val keyStream = ByteArrayOutputStream(bucketCount * 5)
        val tableKeyStart = IntArray(tableSize) { -1 }
        val tableKeyLen = ByteArray(tableSize)
        val tableBucketStart = IntArray(tableSize)
        val tableBucketCount = IntArray(tableSize)

        val textStream = ByteArrayOutputStream(totalEntries * 7)
        val textOffsets = IntArray(totalEntries + 1)
        val exactCodeStream = ByteArrayOutputStream(totalEntries * 5)
        val exactCodeOffsets = IntArray(totalEntries + 1)
        val weights = IntArray(totalEntries)

        var cursor = 0
        var lengthMask = 0
        var maxWordLength = 0

        for ((mergedKey, entries) in buckets) {
            if (entries.isEmpty()) continue
            entries.sortWith(MUTABLE_ENTRY_COMPARATOR)

            val syllableLen = mergedKey.length / 2
            if (syllableLen in MIN_WORD_LENGTH..MAX_WORD_LENGTH) {
                lengthMask = lengthMask or (1 shl syllableLen)
                if (syllableLen > maxWordLength) {
                    maxWordLength = syllableLen
                }
            }

            val keyBytesRaw = mergedKey.toByteArray(StandardCharsets.ISO_8859_1)
            val keyStart = keyStream.size()
            keyStream.write(keyBytesRaw)

            var slot = hashByteSlice(keyBytesRaw, 0, keyBytesRaw.size) and tableMask
            while (tableKeyStart[slot] >= 0) {
                slot = (slot + 1) and tableMask
            }
            tableKeyStart[slot] = keyStart
            tableKeyLen[slot] = keyBytesRaw.size.toByte()
            tableBucketStart[slot] = cursor
            tableBucketCount[slot] = entries.size

            for (i in entries.indices) {
                val entry = entries[i]
                textOffsets[cursor] = textStream.size()
                textStream.write(entry.text.toByteArray(StandardCharsets.UTF_8))

                exactCodeOffsets[cursor] = exactCodeStream.size()
                exactCodeStream.write(entry.exactCode.toByteArray(StandardCharsets.ISO_8859_1))

                weights[cursor] = entry.weight
                cursor++
            }
        }
        textOffsets[cursor] = textStream.size()
        exactCodeOffsets[cursor] = exactCodeStream.size()

        val finalTextOffsets = if (cursor == totalEntries) textOffsets else textOffsets.copyOf(cursor + 1)
        val finalCodeOffsets = if (cursor == totalEntries) exactCodeOffsets else exactCodeOffsets.copyOf(cursor + 1)
        val finalWeights = if (cursor == totalEntries) weights else weights.copyOf(cursor)

        return DictShard(
            sourceId = sourceId,
            sourceLabel = sourceLabel,
            sourcePriority = sourcePriority,
            fingerprint = fingerprint,
            entryCount = cursor,
            lengthMask = lengthMask,
            maxWordLength = maxWordLength,
            budgetLimit = budgetLimit,
            wasTruncated = wasTruncated,
            keyBytes = keyStream.toByteArray(),
            tableKeyStart = tableKeyStart,
            tableKeyLen = tableKeyLen,
            tableBucketStart = tableBucketStart,
            tableBucketCount = tableBucketCount,
            textBytes = textStream.toByteArray(),
            textOffsets = finalTextOffsets,
            exactCodeBytes = exactCodeStream.toByteArray(),
            exactCodeOffsets = finalCodeOffsets,
            weights = finalWeights
        )
    }

    /**
     * Read-only discovery of active public dictionary sources under `<sharedDir>/cn_dicts/`.
     * Strictly excludes personal sources (`CONTACTS`, `GBOARD`) and disabled user lexicons.
     */
    private fun discoverActiveDictSources(sharedDir: File): List<DictSourceSpec> {
        val cnDictsDir = File(sharedDir, "cn_dicts")
        if (!cnDictsDir.isDirectory) return emptyList()

        val result = ArrayList<DictSourceSpec>(12)

        fun addIfPresent(
            sourceId: String,
            sourceLabel: String,
            fileName: String,
            priority: Int,
            defaultWeight: Int,
            maxEntries: Int,
            requirePinyinSample: Boolean = false
        ) {
            val file = File(cnDictsDir, fileName)
            if (!file.isFile || file.length() !in 1L..MAX_FILE_BYTES) return
            if (requirePinyinSample && !hasExplicitPinyinSample(file)) return
            result.add(
                DictSourceSpec(
                    sourceId = sourceId,
                    sourceLabel = sourceLabel,
                    file = file,
                    priority = priority,
                    defaultWeight = defaultWeight,
                    maxEntries = maxEntries
                )
            )
        }

        // Core built-in & high-priority everyday dictionaries first so they always receive full budget.
        addIfPresent(
            sourceId = "8105",
            sourceLabel = "8105",
            fileName = "8105.dict.yaml",
            priority = PRIORITY_CHAR,
            defaultWeight = DEFAULT_CHAR_WEIGHT,
            maxEntries = MAX_ENTRIES_CHAR_SHARD
        )
        addIfPresent(
            sourceId = "oral_guard",
            sourceLabel = "oral_guard",
            fileName = "oral_guard.dict.yaml",
            priority = PRIORITY_ORAL_GUARD,
            defaultWeight = DEFAULT_ORAL_GUARD_WEIGHT,
            maxEntries = MAX_ENTRIES_ORAL_GUARD_SHARD
        )
        addIfPresent(
            sourceId = "base",
            sourceLabel = "base",
            fileName = "base.dict.yaml",
            priority = PRIORITY_BASE,
            defaultWeight = DEFAULT_BASE_WEIGHT,
            maxEntries = MAX_ENTRIES_BASE_SHARD
        )

        // Enabled non-personal extension / curated / live hotword dictionaries from manifest + fallback.
        val enabledUserSources = discoverEnabledPublicUserDictSources(sharedDir, cnDictsDir)
        result.addAll(enabledUserSources)

        // Optional full rime-ice expansion dictionaries.
        addIfPresent(
            sourceId = "ext",
            sourceLabel = "ext",
            fileName = "ext.dict.yaml",
            priority = PRIORITY_EXT,
            defaultWeight = DEFAULT_EXT_WEIGHT,
            maxEntries = MAX_ENTRIES_EXT_SHARD
        )
        addIfPresent(
            sourceId = "others",
            sourceLabel = "others",
            fileName = "others.dict.yaml",
            priority = PRIORITY_OTHERS,
            defaultWeight = DEFAULT_OTHERS_WEIGHT,
            maxEntries = MAX_ENTRIES_OTHERS_SHARD
        )
        addIfPresent(
            sourceId = "tencent",
            sourceLabel = "tencent",
            fileName = "tencent.dict.yaml",
            priority = PRIORITY_TENCENT,
            defaultWeight = DEFAULT_TENCENT_WEIGHT,
            maxEntries = MAX_ENTRIES_TENCENT_SHARD,
            requirePinyinSample = true
        )

        return result
    }

    private fun discoverEnabledPublicUserDictSources(
        sharedDir: File,
        cnDictsDir: File
    ): List<DictSourceSpec> {
        val result = ArrayList<DictSourceSpec>(6)
        val seenIds = HashSet<String>()
        val manifestFile = File(cnDictsDir, UserRimeLexiconManager.MANIFEST_FILENAME)

        if (manifestFile.isFile) {
            runCatching {
                manifestFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    for (raw in lines) {
                        if (raw.isBlank() || raw.startsWith("#")) continue
                        val cols = raw.split('\t')
                        val id = sanitizeId(cols.firstOrNull().orEmpty())
                        if (id.isNotEmpty()) {
                            seenIds.add(id)
                        }
                        if (cols.size < 6 || id.isEmpty()) continue
                        if (id == UserRimeLexiconManager.CONTACTS_LEXICON_ID) continue

                        val source = parseExplicitPublicUserSource(cols[2].trim()) ?: continue
                        val enabledCol = cols[3].trim()
                        val enabled = enabledCol == "1" || enabledCol.equals("true", ignoreCase = true)
                        if (!enabled) continue

                        val file = File(sharedDir, UserRimeLexiconManager.filePathFor(id))
                        if (file.isFile && file.length() in 1L..MAX_FILE_BYTES) {
                            result.add(buildUserSourceSpec(id, source, file))
                        }
                    }
                }
            }
        }

        // Unmanifested user_*.dict.yaml fallback: only allow known built-in curated packs and
        // remote open-source catalog IDs. Never infer unknown files as PLAIN_TEXT so private
        // user/Gboard/contact files cannot leak into the shared graph index.
        val diskFiles = cnDictsDir.listFiles().orEmpty()
            .filter {
                it.isFile &&
                    it.name.startsWith(USER_DICT_FILE_PREFIX) &&
                    it.name.endsWith(DICT_YAML_SUFFIX) &&
                    it.length() in 1L..MAX_FILE_BYTES
            }
            .sortedBy { it.name }

        for (file in diskFiles) {
            val rawId = file.name.removePrefix(USER_DICT_FILE_PREFIX).removeSuffix(DICT_YAML_SUFFIX)
            val id = sanitizeId(rawId)
            if (id.isEmpty() || id in seenIds) continue
            if (id == UserRimeLexiconManager.CONTACTS_LEXICON_ID) continue

            val inferredSource = when {
                CuratedLexiconCatalog.isCuratedPackId(id) -> UserLexiconSource.CURATED_PACK
                RemoteLexiconCatalog.isRemotePresetId(id) -> UserLexiconSource.REMOTE_OPEN_SOURCE
                else -> continue
            }

            seenIds.add(id)
            result.add(buildUserSourceSpec(id, inferredSource, file))
        }

        // Prioritize hotwords -> curated packs -> other enabled extensions.
        result.sortByDescending { it.priority }
        return result
    }

    private fun buildUserSourceSpec(
        id: String,
        source: UserLexiconSource,
        file: File
    ): DictSourceSpec {
        val isHotwords = id == RemoteLexiconCatalog.ID_LIVE_DAILY_HOTWORDS
        val label = if (isHotwords) SOURCE_HOTWORDS else "ext:$id"
        val priority = when {
            isHotwords -> PRIORITY_HOTWORDS
            source == UserLexiconSource.CURATED_PACK -> PRIORITY_CURATED
            else -> PRIORITY_USER_EXT
        }
        val maxEntries = if (isHotwords) MAX_ENTRIES_HOTWORDS_SHARD else MAX_ENTRIES_USER_EXT_SHARD
        return DictSourceSpec(
            sourceId = "$USER_SOURCE_ID_PREFIX$id",
            sourceLabel = label,
            file = file,
            priority = priority,
            defaultWeight = DEFAULT_USER_EXT_WEIGHT,
            maxEntries = maxEntries
        )
    }

    private fun buildSnapshotHeader(
        shards: List<DictShard>,
        version: Long,
        ready: Boolean
    ): Snapshot {
        var total = 0
        var mask = 0
        var maxLen = 0
        for (shard in shards) {
            total += shard.entryCount
            mask = mask or shard.lengthMask
            if (shard.maxWordLength > maxLen) {
                maxLen = shard.maxWordLength
            }
        }
        return Snapshot(
            shards = shards,
            entryCount = total,
            lengthMask = mask,
            maxWordLength = maxLen,
            version = version,
            ready = ready
        )
    }

    private fun emptyShard(
        sourceId: String,
        sourceLabel: String,
        sourcePriority: Int,
        fingerprint: FileFingerprint,
        budgetLimit: Int
    ): DictShard = DictShard(
        sourceId = sourceId,
        sourceLabel = sourceLabel,
        sourcePriority = sourcePriority,
        fingerprint = fingerprint,
        entryCount = 0,
        lengthMask = 0,
        maxWordLength = 0,
        budgetLimit = budgetLimit,
        wasTruncated = false,
        keyBytes = ByteArray(0),
        tableKeyStart = IntArray(0),
        tableKeyLen = ByteArray(0),
        tableBucketStart = IntArray(0),
        tableBucketCount = IntArray(0),
        textBytes = ByteArray(0),
        textOffsets = IntArray(1),
        exactCodeBytes = ByteArray(0),
        exactCodeOffsets = IntArray(1),
        weights = IntArray(0)
    )

    companion object {
        const val MIN_WORD_LENGTH: Int = 1
        const val MAX_WORD_LENGTH: Int = 12
        const val MAX_FILE_BYTES: Long = 64L * 1024L * 1024L
        const val DEFAULT_MAX_TOTAL_ENTRIES: Int = 260_000
        const val DEFAULT_MAX_ENTRIES_PER_BUCKET: Int = 32
        const val DEFAULT_MAX_ENTRIES_PER_SINGLE_CHAR_BUCKET: Int = 256
        const val SOURCE_HOTWORDS: String = "hotwords"

        private const val MAX_RESULTS_PER_SINGLE_CHAR_QUERY: Int = 64
        private const val MAX_RESULTS_PER_MULTI_CHAR_QUERY: Int = 32
        private const val MIN_PROTECTED_PER_EXACT_CODE: Int = 4
        private const val MAX_LINES_PER_FILE: Int = 600_000
        private const val STREAM_BUFFER_CHARS: Int = 16 * 1024
        private const val FULL_HASH_MAX_FILE_BYTES: Long = 64L * 1024L
        private const val SAMPLE_CHUNK_BYTES: Int = 4096
        private const val PINYIN_SAMPLE_PROBE_LINES: Int = 32
        private const val DELTA_TRUNCATED: Int = -1

        private const val USER_SOURCE_ID_PREFIX = "user:"
        private const val USER_DICT_FILE_PREFIX = "user_"
        private const val DICT_YAML_SUFFIX = ".dict.yaml"

        internal const val CACHE_DIR_NAME: String = "flypy14_graph_cache"
        private const val CACHE_FILE_SUFFIX: String = ".f14shard"
        private const val CACHE_MAGIC: Int = 0x46313447 // "F14G"
        private const val CACHE_FORMAT_VERSION: Int = 1
        private const val CACHE_ENCODING_VERSION: Int = 1
        private const val SHA256_BYTES: Int = 32
        private const val CACHE_IO_BUFFER_BYTES: Int = 64 * 1024
        private const val MIN_CACHE_FILE_BYTES: Long = 96L
        private const val MAX_CACHE_FILE_BYTES: Long = 24L * 1024L * 1024L
        private const val MAX_CACHE_BYTES_ARRAY: Int = 16 * 1024 * 1024
        private const val MAX_CACHE_TABLE_SIZE: Int = 1 shl 20
        private const val MAX_CACHED_ENTRIES_PER_SHARD: Int = 260_000

        /**
         * Only large built-in public dictionaries are eligible for cross-process shard disk cache.
         * User lexicons, hotwords, contacts, and Gboard dictionaries are never written to disk cache.
         */
        internal val CACHEABLE_BUILTIN_SOURCE_IDS: Set<String> = setOf(
            "8105",
            "base",
            "ext",
            "others"
        )

        private const val PRIORITY_CHAR = 60
        private const val PRIORITY_ORAL_GUARD = 55
        private const val PRIORITY_BASE = 50
        private const val PRIORITY_HOTWORDS = 48
        private const val PRIORITY_CURATED = 45
        private const val PRIORITY_USER_EXT = 40
        private const val PRIORITY_EXT = 30
        private const val PRIORITY_OTHERS = 20
        private const val PRIORITY_TENCENT = 15

        private const val DEFAULT_CHAR_WEIGHT = 100
        private const val DEFAULT_ORAL_GUARD_WEIGHT = 300
        private const val DEFAULT_BASE_WEIGHT = 100
        private const val DEFAULT_USER_EXT_WEIGHT = 80
        private const val DEFAULT_EXT_WEIGHT = 60
        private const val DEFAULT_OTHERS_WEIGHT = 40
        private const val DEFAULT_TENCENT_WEIGHT = 30

        private const val MAX_ENTRIES_CHAR_SHARD = 15_000
        private const val MAX_ENTRIES_ORAL_GUARD_SHARD = 5_000
        private const val MAX_ENTRIES_BASE_SHARD = 120_000
        private const val MAX_ENTRIES_HOTWORDS_SHARD = 25_000
        private const val MAX_ENTRIES_USER_EXT_SHARD = 30_000
        private const val MAX_ENTRIES_EXT_SHARD = 90_000
        private const val MAX_ENTRIES_OTHERS_SHARD = 20_000
        private const val MAX_ENTRIES_TENCENT_SHARD = 30_000

        val shared: Flypy14GraphIndex = Flypy14GraphIndex()

        /**
         * Independent test factory for constructing an isolated [Flypy14GraphIndex] directly from
         * small in-memory Rime `.dict.yaml` strings (`sourceName -> dictContent`).
         */
        internal fun fromDictContentsForTest(
            dicts: Map<String, String>,
            maxTotalEntries: Int = DEFAULT_MAX_TOTAL_ENTRIES,
            maxEntriesPerBucket: Int = DEFAULT_MAX_ENTRIES_PER_BUCKET,
            defaultWeight: Int = DEFAULT_BASE_WEIGHT
        ): Flypy14GraphIndex {
            val index = Flypy14GraphIndex(
                backgroundExecutor = Executor { it.run() },
                maxTotalEntries = maxTotalEntries,
                maxEntriesPerBucket = maxEntriesPerBucket
            )
            index.replaceFromInMemoryDictsForTest(dicts, defaultWeight = defaultWeight)
            return index
        }

        private val CHAR_TO_MERGED_TOKEN: CharArray = CharArray(128).apply {
            for (row in Flypy14KeyHelper.KEY_ROWS) {
                for (spec in row) {
                    this[spec.tapToken.code] = spec.tapToken
                    this[spec.leftChar.code] = spec.tapToken
                    spec.rightChar?.let { this[it.code] = spec.tapToken }
                }
            }
        }

        private val MUTABLE_ENTRY_COMPARATOR: Comparator<MutableEntry> =
            compareByDescending<MutableEntry> { it.weight }
                .thenBy { it.text }
                .thenBy { it.exactCode }

        private val CANDIDATE_COMPARATOR: Comparator<CandidateWithPriority> =
            compareByDescending<CandidateWithPriority> { it.entry.weight }
                .thenByDescending { it.sourcePriority }
                .thenBy { it.entry.text }
                .thenBy { it.entry.exactCode }

        private fun defaultBackgroundExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "Flypy14GraphIndex").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }

        private fun defaultPriorityForSourceName(sourceName: String, fallbackOrder: Int): Int =
            when (sourceName) {
                "8105" -> PRIORITY_CHAR
                "oral_guard" -> PRIORITY_ORAL_GUARD
                "base" -> PRIORITY_BASE
                SOURCE_HOTWORDS -> PRIORITY_HOTWORDS
                "ext" -> PRIORITY_EXT
                "others" -> PRIORITY_OTHERS
                "tencent" -> PRIORITY_TENCENT
                else -> (PRIORITY_USER_EXT - fallbackOrder).coerceAtLeast(1)
            }

        /**
         * Encodes a normalized space-separated pinyin sequence (1..12 syllables) into exact 2-key
         * Xiaohe codes by reusing [Flypy14PersonalLexicon.encodePinyinToXiaoheCodes].
         */
        internal fun encodePinyinToXiaoheCodes(normalizedPinyin: String): List<String> {
            if (normalizedPinyin.isEmpty()) return emptyList()
            val firstSpace = normalizedPinyin.indexOf(' ')
            if (firstSpace < 0) {
                val doubled = Flypy14PersonalLexicon.encodePinyinToXiaoheCodes(
                    "$normalizedPinyin $normalizedPinyin"
                )
                if (doubled.isEmpty()) return emptyList()
                if (doubled.size == 1) {
                    return listOf(doubled[0].substring(0, 2))
                }
                val unique = ArrayList<String>(4)
                for (code in doubled) {
                    val prefix = code.substring(0, 2)
                    if (prefix !in unique) {
                        unique.add(prefix)
                    }
                }
                return unique
            }
            return Flypy14PersonalLexicon.encodePinyinToXiaoheCodes(normalizedPinyin)
        }

        private fun isExplicitPinyinField(raw: String): Boolean {
            if (raw.isEmpty()) return false
            var hasLetter = false
            for (i in raw.indices) {
                val ch = raw[i]
                when {
                    ch in 'a'..'z' || ch in 'A'..'Z' || ch == 'ü' || ch == 'Ü' -> hasLetter = true
                    ch == ' ' || ch == '\'' || ch == ':' -> Unit
                    else -> return false
                }
            }
            return hasLetter
        }

        private fun parseWeight(raw: String, defaultWeight: Int): Int {
            if (raw.isEmpty()) return defaultWeight
            val clean = if (raw.endsWith('%')) raw.dropLast(1).trim() else raw
            val parsed = clean.toLongOrNull() ?: return defaultWeight
            if (parsed <= 0L) return 1
            return parsed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        /**
         * Probes the first [PINYIN_SAMPLE_PROBE_LINES] data lines of a large optional dictionary
         * (e.g. upstream pinyin-less `tencent.dict.yaml`) so files without explicit pinyin are
         * skipped in sub-millisecond time without guessing pronunciations.
         */
        private fun hasExplicitPinyinSample(file: File): Boolean {
            return runCatching {
                BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { br ->
                    var inHeader = false
                    var isFirstLine = true
                    var checkedDataLines = 0
                    var rawLine = br.readLine()
                    while (rawLine != null && checkedDataLines < PINYIN_SAMPLE_PROBE_LINES) {
                        val line = if (isFirstLine) {
                            isFirstLine = false
                            rawLine.removePrefix("\uFEFF")
                        } else {
                            rawLine
                        }
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                            rawLine = br.readLine()
                            continue
                        }
                        if (!inHeader && trimmed == "---") {
                            inHeader = true
                            rawLine = br.readLine()
                            continue
                        }
                        if (inHeader) {
                            if (trimmed == "...") inHeader = false
                            rawLine = br.readLine()
                            continue
                        }
                        checkedDataLines++
                        val firstTab = line.indexOf('\t')
                        if (firstTab > 0 && firstTab < line.lastIndex) {
                            val word = line.substring(0, firstTab).trim()
                            val secondTab = line.indexOf('\t', firstTab + 1)
                            val rawPinyin = if (secondTab > firstTab) {
                                line.substring(firstTab + 1, secondTab).trim()
                            } else {
                                line.substring(firstTab + 1).trim()
                            }
                            if (LocalHanziPinyinConverter.isPureHanzi(word) &&
                                isExplicitPinyinField(rawPinyin) &&
                                LocalHanziPinyinConverter.normalizePinyinSequence(rawPinyin, word) != null
                            ) {
                                return@use true
                            }
                        }
                        rawLine = br.readLine()
                    }
                    false
                }
            }.getOrDefault(false)
        }

        private fun computeFileFingerprint(file: File): FileFingerprint? {
            return runCatching {
                val len = file.length()
                val mtime = file.lastModified()
                val path = file.canonicalPath
                var digest = -3750763034362895579L // FNV-1a 64-bit offset basis
                digest = (digest xor len) * 1099511628211L
                if (len <= FULL_HASH_MAX_FILE_BYTES) {
                    val buf = ByteArray(minOf(len.toInt().coerceAtLeast(1), 8192))
                    FileInputStream(file).use { fis ->
                        var read = fis.read(buf)
                        while (read > 0) {
                            for (i in 0 until read) {
                                digest = (digest xor (buf[i].toLong() and 0xFFL)) * 1099511628211L
                            }
                            read = fis.read(buf)
                        }
                    }
                } else {
                    val buf = ByteArray(SAMPLE_CHUNK_BYTES)
                    RandomAccessFile(file, "r").use { raf ->
                        val offsets = longArrayOf(
                            0L,
                            (len / 2L - SAMPLE_CHUNK_BYTES / 2L).coerceAtLeast(0L),
                            (len - SAMPLE_CHUNK_BYTES).coerceAtLeast(0L)
                        )
                        for (offset in offsets) {
                            raf.seek(offset)
                            val read = raf.read(buf)
                            if (read > 0) {
                                for (i in 0 until read) {
                                    digest = (digest xor (buf[i].toLong() and 0xFFL)) * 1099511628211L
                                }
                            }
                        }
                    }
                }
                FileFingerprint(
                    canonicalPath = path,
                    length = len,
                    lastModified = mtime,
                    contentDigest = digest
                )
            }.getOrNull()
        }

        private fun hashString64(text: String): Long {
            var digest = -3750763034362895579L
            for (i in text.indices) {
                digest = (digest xor text[i].code.toLong()) * 1099511628211L
            }
            return digest
        }

        private fun hashAsciiSlice(buf: CharArray, start: Int, len: Int): Int {
            var h = -2128831035
            for (i in 0 until len) {
                h = (h xor (buf[start + i].code and 0xFF)) * 16777619
            }
            return h xor (h ushr 16)
        }

        private fun hashByteSlice(buf: ByteArray, start: Int, len: Int): Int {
            var h = -2128831035
            for (i in 0 until len) {
                h = (h xor (buf[start + i].toInt() and 0xFF)) * 16777619
            }
            return h xor (h ushr 16)
        }

        private fun bytesEqualChars(
            bytes: ByteArray,
            byteStart: Int,
            chars: CharArray,
            charStart: Int,
            len: Int
        ): Boolean {
            for (i in 0 until len) {
                if ((bytes[byteStart + i].toInt() and 0xFF) != chars[charStart + i].code) {
                    return false
                }
            }
            return true
        }

        private fun matchesExactSwipesBytes(
            compactRaw: CharArray,
            rawStart: Int,
            rawLen: Int,
            exactCodeBytes: ByteArray,
            codeStart: Int
        ): Boolean {
            for (i in 0 until rawLen) {
                val token = compactRaw[rawStart + i]
                if (token in 'a'..'z' && token.code != (exactCodeBytes[codeStart + i].toInt() and 0xFF)) {
                    return false
                }
            }
            return true
        }

        private fun nextPowerOfTwo(value: Int): Int {
            var n = value.coerceAtLeast(1) - 1
            n = n or (n ushr 1)
            n = n or (n ushr 2)
            n = n or (n ushr 4)
            n = n or (n ushr 8)
            n = n or (n ushr 16)
            return n + 1
        }

        private fun shardCacheFile(cacheDir: File, sourceId: String): File =
            File(cacheDir, "$sourceId$CACHE_FILE_SUFFIX")

        private fun isPathInside(candidate: File, parent: File): Boolean {
            return runCatching {
                val candPath = candidate.canonicalPath
                val parentPath = parent.canonicalPath
                candPath == parentPath || candPath.startsWith(parentPath + File.separator)
            }.getOrDefault(false)
        }

        private fun computeFullFileSha256(file: File): ByteArray? {
            return runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(CACHE_IO_BUFFER_BYTES)
                FileInputStream(file).use { fis ->
                    var read = fis.read(buf)
                    while (read > 0) {
                        digest.update(buf, 0, read)
                        read = fis.read(buf)
                    }
                }
                digest.digest()
            }.getOrNull()
        }

        private fun validateShardStructure(
            entryCount: Int,
            keyBytes: ByteArray,
            tableKeyStart: IntArray,
            tableKeyLen: ByteArray,
            tableBucketStart: IntArray,
            tableBucketCount: IntArray,
            textBytes: ByteArray,
            textOffsets: IntArray,
            exactCodeBytes: ByteArray,
            exactCodeOffsets: IntArray
        ): Boolean {
            if (textOffsets.size != entryCount + 1 || exactCodeOffsets.size != entryCount + 1) {
                return false
            }
            if (textOffsets[0] != 0 || textOffsets[entryCount] != textBytes.size) return false
            if (exactCodeOffsets[0] != 0 || exactCodeOffsets[entryCount] != exactCodeBytes.size) return false

            for (i in 0 until entryCount) {
                if (textOffsets[i] > textOffsets[i + 1]) return false
                val codeLen = exactCodeOffsets[i + 1] - exactCodeOffsets[i]
                if (codeLen < 2 || codeLen > MAX_WORD_LENGTH * 2 || (codeLen and 1) != 0) {
                    return false
                }
            }

            if (entryCount == 0) {
                return tableKeyStart.isEmpty()
            }

            val tableSize = tableKeyStart.size
            if (tableSize < 8 || (tableSize and (tableSize - 1)) != 0) return false

            var emptySlots = 0
            var totalBucketEntries = 0L
            for (s in 0 until tableSize) {
                val kStart = tableKeyStart[s]
                if (kStart < 0) {
                    emptySlots++
                    continue
                }
                val kLen = tableKeyLen[s].toInt() and 0xFF
                if (kLen < 2 || kLen > MAX_WORD_LENGTH * 2 || (kLen and 1) != 0) return false
                if (kStart + kLen > keyBytes.size) return false
                val bStart = tableBucketStart[s]
                val bCount = tableBucketCount[s]
                if (bStart < 0 || bCount <= 0 || bStart + bCount > entryCount) return false
                totalBucketEntries += bCount
            }

            return emptySlots > 0 && totalBucketEntries == entryCount.toLong()
        }

        private fun parseExplicitPublicUserSource(rawCode: String): UserLexiconSource? {
            if (rawCode.isEmpty()) return null
            val matched = UserLexiconSource.entries.firstOrNull {
                it.code.equals(rawCode, ignoreCase = true)
            } ?: return null
            return if (matched in Flypy14PersonalLexicon.PERSONAL_SOURCES) null else matched
        }

        private fun sanitizeId(raw: String): String {
            val sb = StringBuilder(raw.length)
            var lastUnderscore = false
            for (ch in raw.lowercase()) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> {
                        sb.append(ch)
                        lastUnderscore = false
                    }
                    ch == '_' || ch == '-' || ch == ' ' -> {
                        if (sb.isNotEmpty() && !lastUnderscore) {
                            sb.append('_')
                            lastUnderscore = true
                        }
                    }
                }
            }
            return sb.toString().trim('_').take(36)
        }
    }
}
