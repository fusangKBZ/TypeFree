package com.typefree.ime.ime.v2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.core.ime.lexicon.PinyinAnnotateMode
import com.typefree.ime.data.DictionaryEntry
import com.typefree.ime.data.DictionarySource
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.pow

/**
 * Unified user-memory entry shared across 14-key Flypy, 26-key Flypy, and English/mixed input.
 * Indexed by canonical full-pinyin (or lowercase ASCII/mixed code) + surface [text].
 */
data class UserMemoryEntry(
    val canonicalPinyin: String,
    val text: String,
    val logBoost: Float,
    val flags: Int,
    val pinState: Int = UnifiedUserMemory.PIN_STATE_NORMAL,
    val useCount: Int = 1,
    val lastUsedMs: Long = 0L,
    val source: Int = UnifiedUserMemory.SOURCE_COMMIT,
    val undoPenalty: Float = 0f
)

data class PendingPhraseRecord(
    val canonicalPinyin: String,
    val text: String,
    val seenCount: Int,
    val lastSeenMs: Long
)

data class VoiceDictionarySyncResult(
    val importedToUserMemory: Int,
    val exportedToVoiceDictionary: List<DictionaryEntry>
)

/**
 * Persistence SPI for [UnifiedUserMemory] so production uses SQLite (`typeneo_user_memory_v2.db`)
 * while pure JVM unit tests can run deterministically with [InMemoryUserMemoryStore].
 */
interface UserMemoryStore {
    fun loadAllEntries(): List<UserMemoryEntry>
    fun upsertEntry(entry: UserMemoryEntry)
    fun deleteEntry(canonicalPinyin: String, text: String)
    fun deleteBySourceExcept(source: Int, keepKeys: Set<Pair<String, String>>)
    fun loadPendingPhrases(): List<PendingPhraseRecord>
    fun upsertPendingPhrase(record: PendingPhraseRecord)
    fun deletePendingPhrase(canonicalPinyin: String, text: String)
    fun getMeta(key: String): String?
    fun putMeta(key: String, value: String)
    fun clearAll()
    fun close() = Unit
}

class InMemoryUserMemoryStore : UserMemoryStore {
    private val entries = LinkedHashMap<Pair<String, String>, UserMemoryEntry>()
    private val pending = LinkedHashMap<Pair<String, String>, PendingPhraseRecord>()
    private val meta = HashMap<String, String>()

    @Synchronized
    override fun loadAllEntries(): List<UserMemoryEntry> = entries.values.toList()

    @Synchronized
    override fun upsertEntry(entry: UserMemoryEntry) {
        entries[entry.canonicalPinyin to entry.text] = entry
    }

    @Synchronized
    override fun deleteEntry(canonicalPinyin: String, text: String) {
        entries.remove(canonicalPinyin to text)
    }

    @Synchronized
    override fun deleteBySourceExcept(source: Int, keepKeys: Set<Pair<String, String>>) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val (key, value) = it.next()
            if (value.source == source && key !in keepKeys) {
                it.remove()
            }
        }
    }

    @Synchronized
    override fun loadPendingPhrases(): List<PendingPhraseRecord> = pending.values.toList()

    @Synchronized
    override fun upsertPendingPhrase(record: PendingPhraseRecord) {
        pending[record.canonicalPinyin to record.text] = record
    }

    @Synchronized
    override fun deletePendingPhrase(canonicalPinyin: String, text: String) {
        pending.remove(canonicalPinyin to text)
    }

    @Synchronized
    override fun getMeta(key: String): String? = meta[key]

    @Synchronized
    override fun putMeta(key: String, value: String) {
        meta[key] = value
    }

    @Synchronized
    override fun clearAll() {
        entries.clear()
        pending.clear()
        meta.clear()
    }
}

class SqliteUserMemoryStore(
    context: Context,
    dbName: String = UnifiedUserMemory.DB_NAME
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION), UserMemoryStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS user_entries (
                canonical_pinyin TEXT NOT NULL,
                text TEXT NOT NULL,
                log_boost REAL NOT NULL,
                flags INTEGER NOT NULL,
                pin_state INTEGER NOT NULL DEFAULT 0,
                use_count INTEGER NOT NULL DEFAULT 1,
                last_used_ms INTEGER NOT NULL DEFAULT 0,
                source INTEGER NOT NULL DEFAULT 0,
                undo_penalty REAL NOT NULL DEFAULT 0,
                PRIMARY KEY (canonical_pinyin, text)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_user_entries_pinyin ON user_entries(canonical_pinyin)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_user_entries_source ON user_entries(source)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_phrases (
                canonical_pinyin TEXT NOT NULL,
                text TEXT NOT NULL,
                seen_count INTEGER NOT NULL DEFAULT 1,
                last_seen_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (canonical_pinyin, text)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_meta (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    override fun loadAllEntries(): List<UserMemoryEntry> {
        val out = ArrayList<UserMemoryEntry>()
        readableDatabase.rawQuery(
            "SELECT canonical_pinyin, text, log_boost, flags, pin_state, use_count, last_used_ms, source, undo_penalty FROM user_entries",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    UserMemoryEntry(
                        canonicalPinyin = c.getString(0),
                        text = c.getString(1),
                        logBoost = c.getFloat(2),
                        flags = c.getInt(3),
                        pinState = c.getInt(4),
                        useCount = c.getInt(5),
                        lastUsedMs = c.getLong(6),
                        source = c.getInt(7),
                        undoPenalty = c.getFloat(8)
                    )
                )
            }
        }
        return out
    }

    @Synchronized
    override fun upsertEntry(entry: UserMemoryEntry) {
        writableDatabase.execSQL(
            """
            INSERT INTO user_entries
                (canonical_pinyin, text, log_boost, flags, pin_state, use_count, last_used_ms, source, undo_penalty)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(canonical_pinyin, text) DO UPDATE SET
                log_boost = excluded.log_boost,
                flags = excluded.flags,
                pin_state = excluded.pin_state,
                use_count = excluded.use_count,
                last_used_ms = excluded.last_used_ms,
                source = excluded.source,
                undo_penalty = excluded.undo_penalty
            """.trimIndent(),
            arrayOf<Any>(
                entry.canonicalPinyin,
                entry.text,
                entry.logBoost,
                entry.flags,
                entry.pinState,
                entry.useCount,
                entry.lastUsedMs,
                entry.source,
                entry.undoPenalty
            )
        )
    }

    @Synchronized
    override fun deleteEntry(canonicalPinyin: String, text: String) {
        writableDatabase.delete(
            "user_entries",
            "canonical_pinyin = ? AND text = ?",
            arrayOf(canonicalPinyin, text)
        )
    }

    @Synchronized
    override fun deleteBySourceExcept(source: Int, keepKeys: Set<Pair<String, String>>) {
        val existing = loadAllEntries().filter { it.source == source }
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (item in existing) {
                if ((item.canonicalPinyin to item.text) !in keepKeys) {
                    db.delete(
                        "user_entries",
                        "canonical_pinyin = ? AND text = ?",
                        arrayOf(item.canonicalPinyin, item.text)
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    override fun loadPendingPhrases(): List<PendingPhraseRecord> {
        val out = ArrayList<PendingPhraseRecord>()
        readableDatabase.rawQuery(
            "SELECT canonical_pinyin, text, seen_count, last_seen_ms FROM pending_phrases",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PendingPhraseRecord(
                        canonicalPinyin = c.getString(0),
                        text = c.getString(1),
                        seenCount = c.getInt(2),
                        lastSeenMs = c.getLong(3)
                    )
                )
            }
        }
        return out
    }

    @Synchronized
    override fun upsertPendingPhrase(record: PendingPhraseRecord) {
        writableDatabase.execSQL(
            """
            INSERT INTO pending_phrases (canonical_pinyin, text, seen_count, last_seen_ms)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(canonical_pinyin, text) DO UPDATE SET
                seen_count = excluded.seen_count,
                last_seen_ms = excluded.last_seen_ms
            """.trimIndent(),
            arrayOf<Any>(record.canonicalPinyin, record.text, record.seenCount, record.lastSeenMs)
        )
    }

    @Synchronized
    override fun deletePendingPhrase(canonicalPinyin: String, text: String) {
        writableDatabase.delete(
            "pending_phrases",
            "canonical_pinyin = ? AND text = ?",
            arrayOf(canonicalPinyin, text)
        )
    }

    @Synchronized
    override fun getMeta(key: String): String? {
        readableDatabase.rawQuery("SELECT v FROM memory_meta WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    override fun putMeta(key: String, value: String) {
        writableDatabase.execSQL(
            "INSERT INTO memory_meta (k, v) VALUES (?, ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v",
            arrayOf<Any>(key, value)
        )
    }

    @Synchronized
    override fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("user_entries", null, null)
            db.delete("pending_phrases", null, null)
            db.delete("memory_meta", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    override fun close() {
        super<SQLiteOpenHelper>.close()
    }

    companion object {
        private const val DB_VERSION = 1
    }
}

/**
 * Unified closed-loop self-learning memory (ADR-011) replacing fragmented learning stores.
 *
 * Key properties:
 * - Indexed by `(canonicalPinyin, text)` across 14-key, 26-key, and mixed CN-EN/digit tokens
 *   (`Qwen3.5`, `C++`, `iOS 18`).
 * - Backed by SQLite (`typeneo_user_memory_v2.db`) with a lock-free RAM mirror for sub-ms reads
 *   and synchronization into native Engine v2 Layer-2 User Trie (`TypeNeoV2Bridge`).
 * - Automatic self-built phrase promotion (`pending -> promoted`), backspace/swipe-up undo negative
 *   feedback, Pin/Unpin/Block persistence, one-time read-only migration from legacy
 *   `candidate-picks.tsv`, bidirectional Voice `DictionaryEntry` sync, and Contacts incremental sync.
 * - Strict incognito / password-field zero-read & zero-write isolation (ADR-010).
 */
class UnifiedUserMemory(
    private val store: UserMemoryStore = InMemoryUserMemoryStore(),
    private val pinyinConverter: LocalHanziPinyinConverter? = null,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    constructor(
        context: Context,
        pinyinConverter: LocalHanziPinyinConverter? = null,
        clockMs: () -> Long = System::currentTimeMillis
    ) : this(
        store = SqliteUserMemoryStore(context.applicationContext),
        pinyinConverter = pinyinConverter,
        clockMs = clockMs
    )

    private data class EntryKey(val canonicalPinyin: String, val text: String)

    private data class LastCommitRecord(
        val key: EntryKey,
        val previousEntry: UserMemoryEntry?,
        val timestampMs: Long
    )

    private val lock = Any()
    private val entriesByKey = ConcurrentHashMap<EntryKey, UserMemoryEntry>()
    private val entriesByPinyin = ConcurrentHashMap<String, ConcurrentHashMap<String, UserMemoryEntry>>()
    private val pendingPhrases = ConcurrentHashMap<EntryKey, PendingPhraseRecord>()

    @Volatile
    private var lastCommit: LastCommitRecord? = null

    init {
        hydrateFromStore()
    }

    private fun hydrateFromStore() {
        synchronized(lock) {
            entriesByKey.clear()
            entriesByPinyin.clear()
            pendingPhrases.clear()
            for (entry in store.loadAllEntries()) {
                putInRamMirror(entry)
            }
            for (p in store.loadPendingPhrases()) {
                pendingPhrases[EntryKey(p.canonicalPinyin, p.text)] = p
            }
        }
    }

    private fun putInRamMirror(entry: UserMemoryEntry) {
        val key = EntryKey(entry.canonicalPinyin, entry.text)
        entriesByKey[key] = entry
        entriesByPinyin.computeIfAbsent(entry.canonicalPinyin) { ConcurrentHashMap() }[entry.text] = entry
    }

    private fun removeFromRamMirror(key: EntryKey) {
        entriesByKey.remove(key)
        val bucket = entriesByPinyin[key.canonicalPinyin]
        if (bucket != null) {
            bucket.remove(key.text)
            if (bucket.isEmpty()) {
                entriesByPinyin.remove(key.canonicalPinyin, bucket)
            }
        }
    }

    /**
     * Records a committed candidate (tap, space, or neural sentence).
     * Strictly no-ops in [incognito] or password mode.
     */
    fun recordCommit(
        canonicalPinyin: String,
        text: String,
        isExplicitPick: Boolean = true,
        incognito: Boolean = false,
        passwordField: Boolean = false
    ): UserMemoryEntry? {
        if (incognito || passwordField) return null
        val cleanText = text.trim()
        if (cleanText.isEmpty() || cleanText.length > MAX_TEXT_LENGTH) return null
        if (isSensitiveText(cleanText)) return null
        val normKey = normalizeCanonicalKey(canonicalPinyin, cleanText) ?: return null

        val now = clockMs()
        val key = EntryKey(normKey, cleanText)
        val isMixed = containsAsciiOrDigit(cleanText)

        synchronized(lock) {
            val prev = entriesByKey[key]
            if (prev != null && prev.pinState == PIN_STATE_BLOCKED) {
                // Explicitly blocked entry is never re-promoted by normal commits unless unblocked.
                return null
            }

            val decayedBoost = prev?.let { computeDecayedBoost(it, now) } ?: 0f
            val stepGain = if (isExplicitPick) EXPLICIT_PICK_GAIN else SPACE_ACCEPT_GAIN
            val recoveredPenalty = ((prev?.undoPenalty ?: 0f) * 0.5f).coerceAtLeast(0f)
            val nextUseCount = ((prev?.useCount ?: 0) + 1).coerceAtMost(MAX_USE_COUNT)
            val freqBonus = (0.35 * ln((nextUseCount + 1).toDouble())).toFloat()
            val rawNextBoost = if (prev?.pinState == PIN_STATE_PINNED) {
                PINNED_LOG_BOOST
            } else {
                (maxOf(decayedBoost + stepGain, freqBonus) - recoveredPenalty)
                    .coerceIn(MIN_ACTIVE_BOOST, MAX_LEARNED_BOOST)
            }

            val flags = (prev?.flags ?: 0) or FLAG_USER or (if (isMixed) FLAG_MIXED_EN else 0)
            val updated = UserMemoryEntry(
                canonicalPinyin = normKey,
                text = cleanText,
                logBoost = rawNextBoost,
                flags = flags,
                pinState = prev?.pinState ?: PIN_STATE_NORMAL,
                useCount = nextUseCount,
                lastUsedMs = now,
                source = prev?.source ?: SOURCE_COMMIT,
                undoPenalty = recoveredPenalty
            )
            putInRamMirror(updated)
            store.upsertEntry(updated)
            lastCommit = LastCommitRecord(key = key, previousEntry = prev, timestampMs = now)
            trimCapacityLocked(protectedKey = key, now = now)
            return updated
        }
    }

    /**
     * Captures automatic self-built phrases from segmented/locked commits (`pending -> promoted`).
     * Promotes to a full [UserMemoryEntry] once seen [AUTO_PHRASE_PROMOTE_THRESHOLD] times
     * (or immediately when [promoteImmediately] is true).
     */
    fun recordSegmentedCommit(
        segments: List<Pair<String, String>>,
        incognito: Boolean = false,
        passwordField: Boolean = false,
        promoteImmediately: Boolean = false
    ): UserMemoryEntry? {
        if (incognito || passwordField || segments.isEmpty()) return null
        val combinedText = segments.joinToString("") { it.second.trim() }.trim()
        val combinedPinyin = segments.mapNotNull { it.first.trim().takeIf(String::isNotEmpty) }.joinToString(" ")
        return recordSegmentedCommit(
            canonicalPinyin = combinedPinyin,
            text = combinedText,
            incognito = incognito,
            passwordField = passwordField,
            promoteImmediately = promoteImmediately
        )
    }

    fun recordSegmentedCommit(
        canonicalPinyin: String,
        text: String,
        incognito: Boolean = false,
        passwordField: Boolean = false,
        promoteImmediately: Boolean = false
    ): UserMemoryEntry? {
        if (incognito || passwordField) return null
        val cleanText = text.trim()
        if (cleanText.length !in 2..MAX_AUTO_PHRASE_LENGTH) return null
        if (isSensitiveText(cleanText)) return null
        val normKey = normalizeCanonicalKey(canonicalPinyin, cleanText) ?: return null

        val now = clockMs()
        val key = EntryKey(normKey, cleanText)
        val isMixed = containsAsciiOrDigit(cleanText)

        synchronized(lock) {
            val existing = entriesByKey[key]
            if (existing != null) {
                if (existing.pinState == PIN_STATE_BLOCKED) return null
                return recordCommit(normKey, cleanText, isExplicitPick = true, incognito = false)
            }

            val prevPending = pendingPhrases[key]
            val nextSeen = if (prevPending != null && (now - prevPending.lastSeenMs) <= PENDING_PHRASE_TTL_MS) {
                prevPending.seenCount + 1
            } else {
                1
            }

            if (promoteImmediately || nextSeen >= AUTO_PHRASE_PROMOTE_THRESHOLD) {
                pendingPhrases.remove(key)
                store.deletePendingPhrase(normKey, cleanText)
                val promoted = UserMemoryEntry(
                    canonicalPinyin = normKey,
                    text = cleanText,
                    logBoost = AUTO_PHRASE_INITIAL_BOOST,
                    flags = FLAG_USER or (if (isMixed) FLAG_MIXED_EN else 0),
                    pinState = PIN_STATE_NORMAL,
                    useCount = nextSeen,
                    lastUsedMs = now,
                    source = SOURCE_AUTO_PHRASE,
                    undoPenalty = 0f
                )
                putInRamMirror(promoted)
                store.upsertEntry(promoted)
                lastCommit = LastCommitRecord(key = key, previousEntry = null, timestampMs = now)
                trimCapacityLocked(protectedKey = key, now = now)
                return promoted
            } else {
                val nextPending = PendingPhraseRecord(normKey, cleanText, nextSeen, now)
                pendingPhrases[key] = nextPending
                store.upsertPendingPhrase(nextPending)
                trimPendingLocked()
                return null
            }
        }
    }

    /**
     * Applies negative feedback when the user backspaces or swipe-up undoes a recently committed
     * candidate. Rolls back / demotes boost and cancels pending self-built phrases.
     */
    fun recordUndoDeletion(
        deletedText: String,
        canonicalPinyin: String = "",
        incognito: Boolean = false
    ): Boolean {
        if (incognito) return false
        val cleanText = deletedText.trim()
        if (cleanText.isEmpty()) return false
        val now = clockMs()

        synchronized(lock) {
            val recent = lastCommit
            val matchedKey: EntryKey? = when {
                canonicalPinyin.isNotBlank() -> {
                    normalizeCanonicalKey(canonicalPinyin, cleanText)?.let { EntryKey(it, cleanText) }
                }
                recent != null &&
                    (now - recent.timestampMs) <= UNDO_WINDOW_MS &&
                    (recent.key.text == cleanText || recent.key.text.endsWith(cleanText)) -> {
                    recent.key
                }
                else -> {
                    entriesByKey.keys.firstOrNull { it.text == cleanText }
                        ?: pendingPhrases.keys.firstOrNull { it.text == cleanText }
                }
            }
            if (matchedKey == null) return false

            var changed = false
            // Cancel matching pending auto-phrase immediately so mistaken combos never promote.
            if (pendingPhrases.remove(matchedKey) != null) {
                store.deletePendingPhrase(matchedKey.canonicalPinyin, matchedKey.text)
                changed = true
            }

            val current = entriesByKey[matchedKey]
            if (current != null && current.pinState == PIN_STATE_NORMAL) {
                val baseBoost = computeDecayedBoost(current, now)
                val nextPenalty = (current.undoPenalty + UNDO_PENALTY_STEP).coerceAtMost(MAX_UNDO_PENALTY)
                val nextBoost = (baseBoost - UNDO_DEMOTION_STEP).coerceAtLeast(0f)
                val wasJustCreated = recent != null && recent.key == matchedKey && recent.previousEntry == null
                if (wasJustCreated || (current.useCount <= 1 && nextBoost < MIN_KEEP_AFTER_UNDO_BOOST)) {
                    removeFromRamMirror(matchedKey)
                    store.deleteEntry(matchedKey.canonicalPinyin, matchedKey.text)
                } else {
                    val demoted = current.copy(
                        logBoost = nextBoost,
                        useCount = (current.useCount - 1).coerceAtLeast(1),
                        lastUsedMs = now,
                        undoPenalty = nextPenalty
                    )
                    putInRamMirror(demoted)
                    store.upsertEntry(demoted)
                }
                changed = true
            }

            if (recent?.key == matchedKey) {
                lastCommit = null
            }
            return changed
        }
    }

    /**
     * Persists long-press candidate pin (`1`), normal/unpin (`0`), or block (`-1`).
     * Strictly no-ops in [incognito] mode.
     */
    fun setPinOrBlock(
        canonicalPinyin: String,
        text: String,
        state: Int,
        incognito: Boolean = false
    ): UserMemoryEntry? {
        if (incognito) return null
        val cleanText = text.trim()
        if (cleanText.isEmpty() || cleanText.length > MAX_TEXT_LENGTH) return null
        val clampedState = state.coerceIn(PIN_STATE_BLOCKED, PIN_STATE_PINNED)
        val normKey = normalizeCanonicalKey(canonicalPinyin, cleanText) ?: return null
        val now = clockMs()
        val key = EntryKey(normKey, cleanText)
        val isMixed = containsAsciiOrDigit(cleanText)

        synchronized(lock) {
            val prev = entriesByKey[key]
            val nextBoost = when (clampedState) {
                PIN_STATE_PINNED -> PINNED_LOG_BOOST
                PIN_STATE_BLOCKED -> BLOCKED_LOG_BOOST
                else -> prev?.takeIf { it.pinState == PIN_STATE_NORMAL }?.logBoost ?: UNPINNED_DEFAULT_BOOST
            }
            val updated = UserMemoryEntry(
                canonicalPinyin = normKey,
                text = cleanText,
                logBoost = nextBoost,
                flags = (prev?.flags ?: 0) or FLAG_USER or (if (isMixed) FLAG_MIXED_EN else 0),
                pinState = clampedState,
                useCount = (prev?.useCount ?: 1).coerceAtLeast(1),
                lastUsedMs = now,
                source = if (clampedState != PIN_STATE_NORMAL) SOURCE_USER_PIN_BLOCK else (prev?.source ?: SOURCE_COMMIT),
                undoPenalty = 0f
            )
            putInRamMirror(updated)
            store.upsertEntry(updated)
            return updated
        }
    }

    fun lookup(canonicalPinyin: String, incognito: Boolean = false): List<UserMemoryEntry> {
        if (incognito) return emptyList()
        val normKey = normalizePinyinString(canonicalPinyin) ?: return emptyList()
        val bucket = entriesByPinyin[normKey] ?: return emptyList()
        val now = clockMs()
        return bucket.values
            .asSequence()
            .filter { it.pinState != PIN_STATE_BLOCKED }
            .sortedWith(
                compareByDescending<UserMemoryEntry> { it.pinState }
                    .thenByDescending { computeDecayedBoost(it, now) }
                    .thenByDescending { it.lastUsedMs }
            )
            .toList()
    }

    fun isBlocked(canonicalPinyin: String, text: String, incognito: Boolean = false): Boolean {
        if (incognito) return false
        val normKey = normalizeCanonicalKey(canonicalPinyin, text) ?: return false
        return entriesByKey[EntryKey(normKey, text.trim())]?.pinState == PIN_STATE_BLOCKED
    }

    fun hasPendingPhrase(canonicalPinyin: String, text: String, incognito: Boolean = false): Boolean {
        if (incognito) return false
        val normKey = normalizeCanonicalKey(canonicalPinyin, text) ?: return false
        return pendingPhrases.containsKey(EntryKey(normKey, text.trim()))
    }

    /**
     * Exports all active entries (pinned, normal, and blocked) for hydrating native Engine v2's
     * Layer-2 User Trie (`TypeNeoV2Bridge.upsertUserEntry` / `setPinOrBlock`).
     * Always returns empty list in [incognito] mode.
     */
    fun exportEntriesForNative(incognito: Boolean = false): List<UserMemoryEntry> {
        if (incognito) return emptyList()
        val now = clockMs()
        return entriesByKey.values
            .asSequence()
            .map { entry ->
                if (entry.pinState == PIN_STATE_NORMAL) {
                    entry.copy(logBoost = computeDecayedBoost(entry, now))
                } else {
                    entry
                }
            }
            .sortedWith(
                compareByDescending<UserMemoryEntry> { it.pinState }
                    .thenByDescending { it.logBoost }
                    .thenByDescending { it.lastUsedMs }
            )
            .toList()
    }

    /**
     * One-time read-only migration from legacy `SelectionHistory` (`candidate-picks.tsv`).
     * Never modifies or deletes [legacyFile]. Strictly no-ops in [incognito] mode.
     */
    fun migrateLegacySelectionHistoryIfNeeded(
        legacyFile: File,
        incognito: Boolean = false
    ): Int {
        if (incognito) return 0
        if (!legacyFile.isFile || legacyFile.length() <= 0L) return 0
        synchronized(lock) {
            if (store.getMeta(META_LEGACY_MIGRATED) == "1") return 0

            val now = clockMs()
            var imported = 0
            runCatching {
                legacyFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines.take(MAX_LEGACY_IMPORT_LINES)) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) continue
                        val parts = trimmed.split('\t')
                        // Legacy global pick row: key \t word \t strength \t rank \t time
                        if (parts.size != 5) continue
                        val rawKey = parts[0]
                        val word = parts[1].trim()
                        val strength = parts[2].toDoubleOrNull() ?: continue
                        val time = parts[4].toLongOrNull() ?: now
                        if (word.isEmpty() || word.length > MAX_TEXT_LENGTH) continue
                        if (!strength.isFinite() || strength <= 0.1) continue
                        if (isSensitiveText(word)) continue

                        val canonical = resolveLegacyKeyToCanonical(rawKey, word) ?: continue
                        val key = EntryKey(canonical, word)
                        if (entriesByKey.containsKey(key)) continue

                        val boost = (strength.toFloat() * 0.45f).coerceIn(MIN_ACTIVE_BOOST, MAX_LEARNED_BOOST)
                        val entry = UserMemoryEntry(
                            canonicalPinyin = canonical,
                            text = word,
                            logBoost = boost,
                            flags = FLAG_USER or (if (containsAsciiOrDigit(word)) FLAG_MIXED_EN else 0),
                            pinState = PIN_STATE_NORMAL,
                            useCount = strength.toInt().coerceIn(1, 20),
                            lastUsedMs = time,
                            source = SOURCE_LEGACY_MIGRATION,
                            undoPenalty = 0f
                        )
                        putInRamMirror(entry)
                        store.upsertEntry(entry)
                        imported++
                    }
                }
            }
            store.putMeta(META_LEGACY_MIGRATED, "1")
            return imported
        }
    }

    /**
     * Bidirectional sync with Voice `AppRepository.dictionary`:
     * - Imports enabled Voice dictionary terms (Hanzi, English, mixed CN-EN & digits) into UserMemory.
     * - Exports high-confidence IME-learned/pinned terms not yet present in [entries] back for Voice ASR.
     */
    fun syncVoiceDictionary(
        entries: List<DictionaryEntry>,
        incognito: Boolean = false
    ): VoiceDictionarySyncResult {
        if (incognito) return VoiceDictionarySyncResult(0, emptyList())
        val now = clockMs()
        val existingVoiceTerms = HashSet<String>(entries.size * 2)
        val keepVoiceKeys = HashSet<Pair<String, String>>()
        var importedCount = 0

        synchronized(lock) {
            for (dict in entries) {
                val term = dict.term.trim()
                if (term.isEmpty()) continue
                existingVoiceTerms.add(term.lowercase(Locale.ROOT))
                if (!dict.enabled || term.length > MAX_TEXT_LENGTH || isSensitiveText(term)) continue
                val canonical = normalizeCanonicalKey("", term) ?: continue
                val key = EntryKey(canonical, term)
                keepVoiceKeys.add(canonical to term)

                val prev = entriesByKey[key]
                if (prev?.pinState == PIN_STATE_BLOCKED) continue
                val isMixed = containsAsciiOrDigit(term)
                val updated = UserMemoryEntry(
                    canonicalPinyin = canonical,
                    text = term,
                    logBoost = maxOf(prev?.logBoost ?: 0f, VOICE_DICT_LOG_BOOST),
                    flags = (prev?.flags ?: 0) or FLAG_USER or (if (isMixed) FLAG_MIXED_EN else 0),
                    pinState = prev?.pinState ?: PIN_STATE_NORMAL,
                    useCount = maxOf(prev?.useCount ?: 0, 2),
                    lastUsedMs = maxOf(prev?.lastUsedMs ?: 0L, dict.createdAt.takeIf { it > 0L } ?: now),
                    source = if (prev != null && prev.source != SOURCE_VOICE_DICT) prev.source else SOURCE_VOICE_DICT,
                    undoPenalty = 0f
                )
                if (prev == null || prev.logBoost < updated.logBoost) {
                    putInRamMirror(updated)
                    store.upsertEntry(updated)
                    importedCount++
                }
            }

            // Remove disabled/deleted Voice-only entries
            store.deleteBySourceExcept(SOURCE_VOICE_DICT, keepVoiceKeys)
            val iter = entriesByKey.entries.iterator()
            while (iter.hasNext()) {
                val (k, v) = iter.next()
                if (v.source == SOURCE_VOICE_DICT && (k.canonicalPinyin to k.text) !in keepVoiceKeys) {
                    iter.remove()
                    entriesByPinyin[k.canonicalPinyin]?.remove(k.text)
                }
            }

            // Reverse sync: promote pinned or repeatedly-used IME terms to Voice dictionary
            val exported = entriesByKey.values
                .asSequence()
                .filter { e ->
                    e.pinState != PIN_STATE_BLOCKED &&
                        e.source != SOURCE_VOICE_DICT &&
                        e.text.length in 2..MAX_TEXT_LENGTH &&
                        (e.pinState == PIN_STATE_PINNED || e.useCount >= VOICE_EXPORT_MIN_USES) &&
                        e.text.lowercase(Locale.ROOT) !in existingVoiceTerms &&
                        !isSensitiveText(e.text)
                }
                .sortedWith(
                    compareByDescending<UserMemoryEntry> { it.pinState }
                        .thenByDescending { it.useCount }
                        .thenByDescending { it.lastUsedMs }
                )
                .take(MAX_VOICE_EXPORT_BATCH)
                .map { e ->
                    DictionaryEntry(
                        term = e.text,
                        note = "IME 自动同步",
                        enabled = true,
                        source = DictionarySource.AUTO_LEARNED,
                        createdAt = e.lastUsedMs.takeIf { it > 0L } ?: now
                    )
                }
                .toList()

            return VoiceDictionarySyncResult(
                importedToUserMemory = importedCount,
                exportedToVoiceDictionary = exported
            )
        }
    }

    /**
     * Incremental Contacts sync using surname-aware [PinyinAnnotateMode.CONTACT_NAME].
     * Strictly no-ops in [incognito] mode.
     */
    fun syncContacts(
        contactNames: Iterable<String>,
        replaceRemoved: Boolean = false,
        incognito: Boolean = false
    ): Int {
        if (incognito) return 0
        val now = clockMs()
        val keepKeys = HashSet<Pair<String, String>>()
        var synced = 0

        synchronized(lock) {
            for (rawName in contactNames) {
                val clean = rawName.trim()
                if (clean.length !in 2..MAX_CONTACT_NAME_LENGTH) continue
                if (isSensitiveText(clean)) continue
                val canonical = annotateContactName(clean) ?: continue
                val key = EntryKey(canonical, clean)
                keepKeys.add(canonical to clean)

                val prev = entriesByKey[key]
                if (prev?.pinState == PIN_STATE_BLOCKED) continue
                val isMixed = containsAsciiOrDigit(clean)
                if (prev == null) {
                    val entry = UserMemoryEntry(
                        canonicalPinyin = canonical,
                        text = clean,
                        logBoost = CONTACT_LOG_BOOST,
                        flags = FLAG_USER or (if (isMixed) FLAG_MIXED_EN else 0),
                        pinState = PIN_STATE_NORMAL,
                        useCount = 2,
                        lastUsedMs = now,
                        source = SOURCE_CONTACT,
                        undoPenalty = 0f
                    )
                    putInRamMirror(entry)
                    store.upsertEntry(entry)
                    synced++
                }
            }

            if (replaceRemoved) {
                store.deleteBySourceExcept(SOURCE_CONTACT, keepKeys)
                val iter = entriesByKey.entries.iterator()
                while (iter.hasNext()) {
                    val (k, v) = iter.next()
                    if (v.source == SOURCE_CONTACT && (k.canonicalPinyin to k.text) !in keepKeys) {
                        iter.remove()
                        entriesByPinyin[k.canonicalPinyin]?.remove(k.text)
                    }
                }
            }
            store.putMeta(META_CONTACTS_LAST_SYNC_MS, now.toString())
            return synced
        }
    }

    /**
     * Reads Android contacts (when `READ_CONTACTS` is granted) and syncs them incrementally.
     */
    fun syncContactsFromAndroid(context: Context, incognito: Boolean = false): Int {
        if (incognito) return 0
        val granted = runCatching {
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return 0

        val names = ArrayList<String>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim()
                    if (!name.isNullOrEmpty()) names.add(name)
                }
            }
        }
        return if (names.isEmpty()) 0 else syncContacts(names, replaceRemoved = true, incognito = false)
    }

    /**
     * Registers a [ContentObserver] on [ContactsContract.Contacts.CONTENT_URI] for incremental
     * background sync. Returns `null` if permission is not granted or registration fails.
     */
    fun registerContactsObserver(
        context: Context,
        onContactsChanged: () -> Unit
    ): ContentObserver? {
        val granted = runCatching {
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return null

        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onContactsChanged()
            }
        }
        return runCatching {
            context.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                observer
            )
            observer
        }.getOrNull()
    }

    fun clearAll() {
        synchronized(lock) {
            entriesByKey.clear()
            entriesByPinyin.clear()
            pendingPhrases.clear()
            lastCommit = null
            store.clearAll()
        }
    }

    fun close() {
        runCatching { store.close() }
    }

    private fun computeDecayedBoost(entry: UserMemoryEntry, now: Long): Float {
        if (entry.pinState == PIN_STATE_PINNED) return PINNED_LOG_BOOST
        if (entry.pinState == PIN_STATE_BLOCKED) return BLOCKED_LOG_BOOST
        val ageMs = (now - entry.lastUsedMs).coerceAtLeast(0L)
        val decay = 0.5.pow(ageMs / HALF_LIFE_MS)
        return (entry.logBoost * decay).toFloat()
    }

    private fun trimCapacityLocked(protectedKey: EntryKey, now: Long) {
        if (entriesByKey.size <= MAX_USER_ENTRIES) return
        val victims = entriesByKey.entries
            .asSequence()
            .filter { (k, v) -> k != protectedKey && v.pinState == PIN_STATE_NORMAL }
            .sortedWith(compareBy<Map.Entry<EntryKey, UserMemoryEntry>> { computeDecayedBoost(it.value, now) }.thenBy { it.value.lastUsedMs })
            .take(entriesByKey.size - MAX_USER_ENTRIES)
            .map { it.key }
            .toList()
        for (k in victims) {
            removeFromRamMirror(k)
            store.deleteEntry(k.canonicalPinyin, k.text)
        }
    }

    private fun trimPendingLocked() {
        if (pendingPhrases.size <= MAX_PENDING_PHRASES) return
        val victims = pendingPhrases.entries
            .sortedBy { it.value.lastSeenMs }
            .take(pendingPhrases.size - MAX_PENDING_PHRASES)
            .map { it.key }
        for (k in victims) {
            pendingPhrases.remove(k)
            store.deletePendingPhrase(k.canonicalPinyin, k.text)
        }
    }

    private fun resolveLegacyKeyToCanonical(rawKey: String, word: String): String? {
        val stripped = rawKey.substringAfter(':', rawKey).trim()
        // If word is pure Hanzi and converter is available, prefer exact full-pinyin conversion.
        if (pinyinConverter != null && LocalHanziPinyinConverter.isPureHanzi(word)) {
            pinyinConverter.convert(word, PinyinAnnotateMode.STANDARD)?.let { return it }
        }
        // Try converting Xiaohe 2-letter tokens (e.g. "ni hc" -> "ni hao") if applicable.
        val tokens = stripped.lowercase(Locale.ROOT).split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isNotEmpty()) {
            val mapped = tokens.map { tok ->
                if (tok.length == 2 && tok in Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN) {
                    Flypy14KeyHelper.XIAOHE_CODE_TO_PINYIN[tok]!!
                } else {
                    tok
                }
            }
            normalizePinyinString(mapped.joinToString(" "))?.let { return it }
        }
        return normalizeCanonicalKey("", word)
    }

    private fun annotateContactName(name: String): String? {
        if (pinyinConverter != null && LocalHanziPinyinConverter.isPureHanzi(name)) {
            pinyinConverter.convert(name, PinyinAnnotateMode.CONTACT_NAME)?.let { return it }
        }
        return normalizeCanonicalKey("", name)
    }

    /**
     * Normalizes explicit pinyin or derives a canonical lookup key for mixed CN-EN / digit terms
     * (`Qwen3.5` -> `qwen3.5`, `C++` -> `c++`, `iOS 18` -> `ios 18`, `B站` -> `b zhan`).
     */
    internal fun normalizeCanonicalKey(rawPinyin: String, text: String): String? {
        val explicit = normalizePinyinString(rawPinyin)
        if (explicit != null) return explicit

        val cleanText = text.trim()
        if (cleanText.isEmpty()) return null
        if (pinyinConverter != null && LocalHanziPinyinConverter.isPureHanzi(cleanText)) {
            pinyinConverter.convert(cleanText, PinyinAnnotateMode.STANDARD)?.let { return it }
        }

        // Mixed CN-EN / ASCII / digits segmentation (e.g. "Qwen3.5", "C++", "iOS 18", "B站")
        val parts = ArrayList<String>()
        val asciiBuf = StringBuilder()
        var idx = 0
        while (idx < cleanText.length) {
            val cp = cleanText.codePointAt(idx)
            val charLen = Character.charCount(cp)
            if (LocalHanziPinyinConverter.isHanziCodePoint(cp)) {
                if (asciiBuf.isNotEmpty()) {
                    parts.add(asciiBuf.toString().lowercase(Locale.ROOT))
                    asciiBuf.setLength(0)
                }
                val chStr = cleanText.substring(idx, idx + charLen)
                val py = pinyinConverter?.convert(chStr, PinyinAnnotateMode.STANDARD)
                if (py != null) {
                    parts.add(py)
                } else {
                    return null
                }
            } else if (cp in 0x21..0x7E) {
                asciiBuf.append(cp.toChar())
            } else if (Character.isWhitespace(cp)) {
                if (asciiBuf.isNotEmpty()) {
                    parts.add(asciiBuf.toString().lowercase(Locale.ROOT))
                    asciiBuf.setLength(0)
                }
            }
            idx += charLen
        }
        if (asciiBuf.isNotEmpty()) {
            parts.add(asciiBuf.toString().lowercase(Locale.ROOT))
        }
        if (parts.isEmpty()) return null
        return normalizePinyinString(parts.joinToString(" "))
    }

    companion object {
        const val DB_NAME: String = "typeneo_user_memory_v2.db"

        const val PIN_STATE_BLOCKED: Int = -1
        const val PIN_STATE_NORMAL: Int = 0
        const val PIN_STATE_PINNED: Int = 1

        // Matches V2Candidate flags contract in com.typefree.imecore
        const val FLAG_USER: Int = 8
        const val FLAG_MIXED_EN: Int = 32

        const val SOURCE_COMMIT: Int = 0
        const val SOURCE_AUTO_PHRASE: Int = 1
        const val SOURCE_USER_PIN_BLOCK: Int = 2
        const val SOURCE_LEGACY_MIGRATION: Int = 3
        const val SOURCE_VOICE_DICT: Int = 4
        const val SOURCE_CONTACT: Int = 5

        const val AUTO_PHRASE_PROMOTE_THRESHOLD: Int = 2
        const val UNDO_WINDOW_MS: Long = 5_000L
        const val PINNED_LOG_BOOST: Float = 8.0f
        const val BLOCKED_LOG_BOOST: Float = -100.0f
        const val VOICE_EXPORT_MIN_USES: Int = 3

        private const val HALF_LIFE_MS: Double = 30.0 * 24.0 * 3600.0 * 1000.0
        private const val PENDING_PHRASE_TTL_MS: Long = 14L * 24L * 3600L * 1000L
        private const val EXPLICIT_PICK_GAIN: Float = 0.85f
        private const val SPACE_ACCEPT_GAIN: Float = 0.25f
        private const val AUTO_PHRASE_INITIAL_BOOST: Float = 1.40f
        private const val VOICE_DICT_LOG_BOOST: Float = 2.10f
        private const val CONTACT_LOG_BOOST: Float = 1.75f
        private const val UNPINNED_DEFAULT_BOOST: Float = 0.60f
        private const val MIN_ACTIVE_BOOST: Float = 0.15f
        private const val MAX_LEARNED_BOOST: Float = 5.50f
        private const val UNDO_DEMOTION_STEP: Float = 0.90f
        private const val UNDO_PENALTY_STEP: Float = 0.65f
        private const val MAX_UNDO_PENALTY: Float = 3.00f
        private const val MIN_KEEP_AFTER_UNDO_BOOST: Float = 0.20f

        private const val MAX_TEXT_LENGTH: Int = 24
        private const val MAX_AUTO_PHRASE_LENGTH: Int = 12
        private const val MAX_CONTACT_NAME_LENGTH: Int = 16
        private const val MAX_KEY_LENGTH: Int = 96
        private const val MAX_USER_ENTRIES: Int = 8_192
        private const val MAX_USE_COUNT: Int = 100_000
        private const val MAX_PENDING_PHRASES: Int = 2_048
        private const val MAX_LEGACY_IMPORT_LINES: Int = 32_768
        private const val MAX_VOICE_EXPORT_BATCH: Int = 64

        private const val META_LEGACY_MIGRATED: String = "legacy_selection_history_migrated"
        private const val META_CONTACTS_LAST_SYNC_MS: String = "contacts_last_sync_ms"

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val URL_REGEX = Regex("(?i)(https?://|www\\.)\\S+")
        private val LONG_DIGITS_REGEX = Regex("\\d{6,}")

        internal fun normalizePinyinString(raw: String): String? {
            val cleaned = raw.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")
            if (cleaned.isEmpty() || cleaned.length > MAX_KEY_LENGTH) return null
            for (ch in cleaned) {
                val allowed = ch in 'a'..'z' || ch in '0'..'9' || ch == ' ' ||
                    ch == '.' || ch == '+' || ch == '#' || ch == '-' || ch == '_' || ch == '\''
                if (!allowed) return null
            }
            return cleaned
        }

        internal fun containsAsciiOrDigit(text: String): Boolean {
            for (ch in text) {
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') return true
            }
            return false
        }

        internal fun isSensitiveText(text: String): Boolean {
            if (EMAIL_REGEX.containsMatchIn(text)) return true
            if (URL_REGEX.containsMatchIn(text)) return true
            if (LONG_DIGITS_REGEX.containsMatchIn(text)) return true
            return runCatching { ExternalLexiconParser.detectPrivacyReason("", text) != null }.getOrDefault(false)
        }
    }
}
