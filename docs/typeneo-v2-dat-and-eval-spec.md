# TypeNeo Engine v2 · Layered mmap DAT (`TDAT2`) Binary Format & 7-Axis Eval Suite Specification

> **Status**: Wave 1 / Milestone 1–2 Foundation Specification (frozen binary contract for Wave 2 `libtypeneo_v2.so` `LayeredDatLexicon` implementation).
> **References**: [AGENTS.md](../AGENTS.md) · [Flypy14KeyHelper.kt](../app/src/main/java/com/typefree/ime/ime/engine/Flypy14KeyHelper.kt) · [build_flypy14_words.py](../scripts/build_flypy14_words.py) · [build_flypy14_lm.py](../scripts/build_flypy14_lm.py)

---

## 1. Design Goals & Non-Negotiable Constraints

`TDAT2` (`.tdat`) is TypeNeo Engine v2's zero-copy, `mmap(PROT_READ, MAP_PRIVATE)` binary lexicon and distilled language-model container. It replaces fragmented text assets (`flypy14_words.tsv`, `flypy14_lm.tsv`, `8105.dict.yaml`, `base.dict.yaml`, `oral_guard.dict.yaml`, `en.dict.yaml`, `en_ext.dict.yaml`, `cn_en_flypy.txt`) and eliminates Rime's full-rebuild stall on hotword/dictionary updates.

1. **Zero-copy, zero-heap-allocation lookup on ARM64**: Every table is little-endian, naturally aligned (8-byte section boundaries, 2/4/8-byte typed arrays), and directly addressable via `reinterpret_cast` on `const uint8_t*` mmap pointers.
2. **Compact `< 6 MB` Layer-0 footprint for 260k+ CN words + 8,105 chars + 25k EN/CN-EN + distilled char LM**: Achieves >55% reduction vs. the current 14.64 MB text assets while removing the legacy 16-entry bucket saturation cap.
3. **Unified 14-Key + 26-Key Exact Xiaohe Pass-Through (ADR-001)**: Stores a single 14-key length-partitioned index with a compact per-entry `exact_bits` bitmask so 14-key taps, left/right exact swipes, locked syllable prefixes, 26-key exact Xiaohe lowercase pass-through, and odd-length lookahead prefixes all run on the same index in `O(1)`–`O(log K)` time with a single bitwise filter instruction.
4. **No 16-entry bucket truncation**: Supports up to `65,535` entries/bucket for 2-syllable words (`L=2` direct offset table) and up to `255` entries/bucket for `L=3..8` (default builder caps: `128` for `L=2`, `64` for `L>=3`).
5. **Unified calibrated natural log-probability scale (`int16_t log_freq_q8`)**: Eliminates `[40, 400]` hotword clamping and incompatible heuristic score spaces across base lexicon, oral guard, hotwords, English Zipf ranking, and user overlays.
6. **Three-layer hot-pluggable composition (`layer_id = 0, 1, 2`)**:
   - **Layer 0 (`BASE`)**: Bundled read-only core `.tdat` (~5.5–5.9 MB).
   - **Layer 1 (`DELTA`)**: Zero-compile hot-pluggable shards (`.tdat` compiled from Rime `.dict.yaml`, Sogou `.scel`, or live hotword TSVs, preserving mixed CN-EN & digits such as `DeepSeek`, `Qwen3.5`, `Citywalk`). Loads in `< 5 ms` via `mmap`.
   - **Layer 2 (`USER`)**: Periodic snapshot or in-memory mirror from `UnifiedUserMemory`, supporting tombstones (long-press block/delete) and pinned overrides without rewriting Layer 0.

---

## 2. File-Level Binary Layout

All multi-byte integers are **little-endian**. All sections start at **8-byte aligned** file offsets (zero-padded with `0x00`).

```text
+-------------------------------------------------------------------+ offset 0x00
| Tdat2Header (fixed 64 bytes)                                      |
+-------------------------------------------------------------------+ offset 0x40
| SectionDesc[section_count] (24 bytes each, 8-byte aligned)        |
+-------------------------------------------------------------------+ 8-byte aligned
| Section 1: CN_WORDS       (optional, id = 1)                      |
| Section 2: SINGLE_CHARS   (optional, id = 2)                      |
| Section 3: CHAR_LM        (optional, id = 3)                      |
| Section 4: EN_MIXED       (optional, id = 4)                      |
| Section 5: DELTA_META     (optional, id = 5)                      |
+-------------------------------------------------------------------+ file_size - 32
| SHA-256 Footer (32 bytes, present when FLAG_HAS_SHA256_FOOTER=1)  |
+-------------------------------------------------------------------+ file_size
```

### 2.1 Fixed 64-Byte Header (`Tdat2Header`)

```cpp
#pragma pack(push, 1)
struct Tdat2Header {
    char     magic[8];              // 0x00: "TDAT2\0\0\0" (exact 8 bytes)
    uint16_t format_version;        // 0x08: 0x0002 (major=2, minor=0)
    uint16_t flags;                 // 0x0A: Tdat2HeaderFlags bitmask
    uint8_t  layer_id;              // 0x0C: 0=BASE, 1=DELTA_HOTWORD, 2=USER
    uint8_t  section_count;         // 0x0D: Number of SectionDesc entries at 0x40
    uint16_t header_size;           // 0x0E: Must equal 64
    uint32_t file_size;             // 0x10: Total file size in bytes (including SHA-256 footer)
    uint32_t section_dir_offset;    // 0x14: Byte offset of SectionDesc[0] (always 64)
    uint32_t word_entry_count;      // 0x18: Total CN word entries across L=2..8 (+ overflow)
    uint32_t char_entry_count;      // 0x1C: Total single-char (8105) syllable-char entries
    uint32_t lm_transition_count;   // 0x20: Total char-LM bigram + trigram transitions
    uint32_t en_mixed_entry_count;  // 0x24: Total EN + CN-EN mixed entries
    uint32_t build_timestamp;       // 0x28: UTC Unix epoch seconds
    uint32_t content_crc32;         // 0x2C: IEEE CRC32 over [0x40 .. payload_end)
    uint64_t sha256_prefix;         // 0x30: First 8 bytes (LE u64) of SHA-256([0x40 .. payload_end))
    uint32_t header_crc32;          // 0x38: IEEE CRC32 over [0x00 .. 0x38)
    uint32_t reserved;              // 0x3C: Reserved (must be 0)
};
static_assert(sizeof(Tdat2Header) == 64, "Tdat2Header must be 64 bytes");
#pragma pack(pop)
```

**Header `flags` (`uint16_t`)**:
| Bit | Constant | Meaning |
| :-: | :--- | :--- |
| `0` | `FLAG_HAS_CN_WORDS (0x0001)` | `CN_WORDS` section present |
| `1` | `FLAG_HAS_SINGLE_CHARS (0x0002)` | `SINGLE_CHARS` section present |
| `2` | `FLAG_HAS_CHAR_LM (0x0004)` | `CHAR_LM` section present |
| `3` | `FLAG_HAS_EN_MIXED (0x0008)` | `EN_MIXED` section present |
| `4` | `FLAG_HAS_SHA256_FOOTER (0x0010)` | Trailing 32 bytes contain full `SHA-256([0x40 .. file_size-32))` |
| `5` | `FLAG_HAS_DELTA_META (0x0020)` | `DELTA_META` section (shard metadata & tombstones) present |
| `6` | `FLAG_LM_FULL_PROFILE (0x0040)` | Set when `CHAR_LM` was built with `--lm-mode full` (unset = `compact`) |

**Integrity Validation Order (C++ `LayeredDatLexicon::Open`)**:
1. Check `mapped_size >= 64`, `memcmp(hdr->magic, "TDAT2\0\0\0", 8) == 0`, `hdr->format_version == 2`, `hdr->header_size == 64`, `hdr->file_size == mapped_size`.
2. Verify `crc32(base, 0x38) == hdr->header_crc32`.
3. Define `payload_end = (hdr->flags & FLAG_HAS_SHA256_FOOTER) ? (file_size - 32) : file_size`.
4. Verify `crc32(base + 0x40, payload_end - 0x40) == hdr->content_crc32` (fast path `< 2 ms` on mobile ARM64).
5. Optionally (at install/verify time) compute full `SHA-256(base, payload_end)`, check against the 32-byte footer AND confirm its first 8 bytes match `hdr->sha256_prefix` (note: `sha256_prefix` is computed over `[0x40 .. payload_end)` so the header's own bytes do not create a circular dependency! Wait — let's make that crystal clear and unambiguous:
   - **`payload_sha256 = SHA256(file[0x40 .. payload_end))`**!
   - `hdr->sha256_prefix` = first 8 bytes of `payload_sha256` as little-endian `uint64_t`.
   - `footer[0..32]` = exact 32 bytes of `payload_sha256`.
   - `hdr->header_crc32 = CRC32(file[0x00 .. 0x38))` protects the header including `sha256_prefix` and `content_crc32`!
   This eliminates any circular hash dependency and keeps streaming verification single-pass!).

### 2.2 Section Directory (`SectionDesc`, 24 bytes each)

Located at `offset = 0x40`, array length `header.section_count`.

```cpp
struct SectionDesc {
    uint32_t section_id;     // 1=CN_WORDS, 2=SINGLE_CHARS, 3=CHAR_LM, 4=EN_MIXED, 5=DELTA_META
    uint32_t section_flags;  // Section-specific flags
    uint32_t offset;         // 8-byte aligned offset from file start
    uint32_t size;           // Byte size of section (excluding trailing alignment pad)
    uint32_t item_count;     // Logical item count for diagnostics
    uint32_t crc32;          // IEEE CRC32 over file[offset .. offset + size)
};
static_assert(sizeof(SectionDesc) == 24, "SectionDesc must be 24 bytes");
```

---

## 3. Canonical 14-Key Token & Exact-Xiaohe Bit Encoding

Derived directly from `Flypy14KeyHelper.kt` (`KEY_ROWS.flatten().sortedBy { it.tapToken }`):

| Dense Digit `d` (`0..13`) | 4-bit Key Nibble (`d+1`) | 14-Key Tap Token | Left Letter (`exact_bit = 0`) | Right Letter (`exact_bit = 1`) |
| :---: | :---: | :---: | :---: | :---: |
| `0` | `1` | `A` | `a` | `s` |
| `1` | `2` | `B` | `b` | `n` |
| `2` | `3` | `C` | `c` | `v` |
| `3` | `4` | `D` | `d` | `f` |
| `4` | `5` | `E` | `e` | `r` |
| `5` | `6` | `G` | `g` | `h` |
| `6` | `7` | `J` | `j` | `k` |
| `7` | `8` | `O` | `o` | `p` |
| `8` | `9` | `Q` | `q` | `w` |
| `9` | `10` | `T` | `t` | `y` |
| `10` | `11` | `U` | `u` | `i` |
| `11` | `12` | `Z` | `z` | `x` |
| `12` | `13` | `l` | `l` | *(none, always 0)* |
| `13` | `14` | `m` | `m` | *(none, always 0)* |

- **2-Token Prefix Index**: `p2 = d0 * 14 + d1` in `[0 .. 195]` (`196` buckets).
- **4-Token Prefix Index**: `p4 = ((d0 * 14 + d1) * 14 + d2) * 14 + d3` in `[0 .. 38415]` (`38,416` buckets).
- **Suffix Packing (MSB = earliest remaining token)**: Each remaining dense digit `d_k` is stored in 4 bits (`(d_k & 0xF)`), preserving exact lexicographical ordering for binary search and contiguous odd-length prefix range scans!
- **Unified Query Filter (`exact_mask`, `exact_bits`)**:
  - For input `code[0 .. 2L-1]` (supporting any mix of 14-key uppercase taps, 14-key lowercase exact swipes, locked syllable prefixes, or 26-key lowercase Xiaohe):
    - Bit `i` of `query_exact_mask` is `1` iff `code[i]` is lowercase `'a'..'z'`.
    - Bit `i` of `query_exact_bits` is `1` iff `code[i]` is a right letter (`s, n, v, f, r, h, k, p, w, y, i, x`).
  - Entry match predicate (1 CPU cycle):
    ```cpp
    bool matches = ((entry_exact_bits & query_exact_mask) == query_exact_bits);
    ```
  - Exact 2-char-per-syllable Xiaohe reconstruction:
    ```cpp
    exact_xiaohe[i] = kCapLetters[d_i][(entry_exact_bits >> i) & 1u];
    ```

---

## 4. Calibrated Log-Frequency Scale (`log_freq_q8`) & Entry Flags

All word, character, English, and mixed scores share one natural-log scale stored as signed **`int16_t log_freq_q8`** (`float log_freq = log_freq_q8 / 256.0f`, range `[-128.0, +127.996]`, resolution `0.0039` nat):

| Source | Formula | Typical Range (`log_freq` / `q8`) |
| :--- | :--- | :--- |
| Rime `base.dict.yaml` / Layer-1 `.dict.yaml` | $\ln(\max(1, \text{weight}) / 10^9)$ | `-5.2 .. -16.1` (`-1331 .. -4122`) |
| `flypy14_words.tsv` (`cost` 48..99) | Invert `cost = 60 - 5*ln(wt/1e5)` -> `wt = 1e5 * exp((60-cost)/5)` -> $\ln(\text{wt} / 10^9)$ | `-6.8 .. -17.0` (`-1741 .. -4352`) |
| `oral_guard.dict.yaml` | $\max(\ln(\text{wt} / 10^9), -9.50)$ (preserves spoken pairs without dominating top nouns) | `-9.50 .. -8.20` (`-2432 .. -2099`) |
| Layer-1 Hotword TSV (rank-based, NO `[40, 400]` clamp!) | Explicit weight -> $\ln(\text{wt}/10^9)$; rank $r \ge 1$ -> $-6.8 - 0.95 \ln(r + 4)$ | `-8.3 .. -13.5` (`-2125 .. -3456`) |
| `8105.dict.yaml` single chars | $\ln(\max(1, \text{wt}) / Z_{8105})$, $Z_{8105} = \sum \text{wt}$ | `-3.0 .. -21.6` (`-768 .. -5530`) |
| English & Mixed CN-EN (Zipf) | Top-1200 core rank $r$: $-3.2 - 1.05\ln(r+1.7)$; Curated AI/Tech: `-6.2..-8.2`; `cn_en`: `-8.0..-9.5`; `en_ext`: `-10.5..-11.8`; general `en`: `-11.5..-13.5` | `-4.2 .. -13.5` (`-1086 .. -3456`) |

**Shared Entry Flags (`uint8_t`)**:
| Bit | Constant | Meaning |
| :-: | :--- | :--- |
| `0` | `ENTRY_IS_WORD (0x01)` | Standard Chinese multi-char lexical word |
| `1` | `ENTRY_IS_MIXED (0x02)` | Mixed CN-EN or alphanumeric word (e.g. `B站`, `Qwen3.5`, `T恤`) |
| `2` | `ENTRY_IS_EN (0x04)` | Pure English / ASCII token |
| `3` | `ENTRY_IS_ORAL (0x08)` | Colloquial / spoken-guard word (`oral_guard.dict.yaml`) |
| `4` | `ENTRY_IS_HOTWORD (0x10)` | Layer-1 dynamic hotword / trending entity |
| `5` | `ENTRY_IS_USER (0x20)` | Layer-2 user memory / auto-phrase |
| `6` | `ENTRY_IS_CURATED_MIXED (0x40)` | Allowed to surface in Chinese-first mixed input (e.g. `DeepSeek`, `WiFi`, `PDF`, `AI`) |
| `7` | `ENTRY_UTF8_OVERFLOW (0x80)` | Word contains non-BMP UTF-8 (stored in `CN_WORDS` overflow pool instead of fixed BMP `uint16_t[L]`) |

---

## 5. Section Binary Specifications

### 5.1 Section 1: `CN_WORDS` (`section_id = 1`)

Partitioned by syllable length `L = 2..8` (pure-Hanzi Chinese words) plus an optional variable-length UTF-8 overflow table for non-BMP / `L > 8` words.

```cpp
struct CnWordsHeader {
    uint32_t length_table_offsets[7]; // Relative byte offset from CN_WORDS start for L=2..8 (0 = absent)
    uint32_t overflow_table_offset;   // Relative offset to OverflowTable (0 = absent)
    uint32_t total_buckets;
    uint32_t total_entries;
    uint16_t max_bucket_size;         // Diagnostic: largest bucket observed (verifies >16 supported)
    uint16_t reserved;
}; // 44 bytes (+ 4 bytes pad = 48 bytes, 8-byte aligned)
```

Each non-empty `LengthTable` (`L = 2..8`, 8-byte aligned) starts with a 32-byte header:

```cpp
struct LengthTableHeader {
    uint8_t  syl_len;             // L in [2..8]
    uint8_t  index_mode;          // 1=DIRECT14_4, 2=DIR2_SUF16, 3=DIR4_SUF16, 4=DIR2_SUF32, 5=DIR2_SUF64
    uint8_t  meta_stride;         // 4 bytes for L<=4 (WordMeta4), 6 bytes for L>=5 (WordMeta6)
    uint8_t  block_shift;         // 4 (block_size = 16 buckets per base offset; unused for DIRECT14_4)
    uint32_t num_buckets;         // Number of non-empty 14-key buckets (38416 for DIRECT14_4)
    uint32_t num_entries;         // Total word entries in this length table
    uint32_t index_offset;        // Relative to LengthTable start
    uint32_t count_offset;        // Relative to LengthTable start (0 for DIRECT14_4)
    uint32_t meta_offset;         // Relative to LengthTable start (4-byte aligned)
    uint32_t text_offset;         // Relative to LengthTable start (2-byte aligned BMP uint16_t[num_entries * L])
    uint32_t utf8_pool_offset;    // Relative to LengthTable start (for any entry with ENTRY_UTF8_OVERFLOW)
    uint32_t reserved0;           // 0
    uint32_t reserved1;           // 0 (total 40 bytes, 8-byte aligned)
}; // 40 bytes
```

**Index Sub-Layouts (`index_offset`)**:
- `index_mode = 1 (DIRECT14_4, Base L=2)`:
  - `uint32_t direct_offsets[38417]`: Bucket `p4` owns entries `[direct_offsets[p4], direct_offsets[p4+1])`. True **`O(1)`** lookup and **`O(1)`** odd-prefix (`3`-token) range `[direct_offsets[base], direct_offsets[base+14])`. Zero bucket-size limit (`uint32_t`).
- `index_mode = 2 (DIR2_SUF16, Base L=3 & Sparse L=2)`:
  - `uint32_t prefix_dir[197]` followed by `uint16_t suffix_keys[num_buckets]`.
- `index_mode = 3 (DIR4_SUF16, Base L=4)`:
  - `uint32_t prefix_dir[38417]` followed by `uint16_t suffix_keys[num_buckets]`. Average ~2 keys per prefix slot (`O(1)`).
- `index_mode = 4 (DIR2_SUF32, Base L=5 & Sparse L=4)`:
  - `uint32_t prefix_dir[197]` followed by `uint32_t suffix_keys[num_buckets]`.
- `index_mode = 5 (DIR2_SUF64, L=6..8)`:
  - `uint32_t prefix_dir[197]` followed by `uint64_t suffix_keys[num_buckets]` (8-byte aligned after `prefix_dir[197]` + 4-byte pad).

**Bucket Counts (`count_offset`, for `index_mode != 1`)**:
- `uint32_t block_bases[(num_buckets + 15) / 16]` followed by `uint8_t bucket_counts[num_buckets]`.
- Entry start index of bucket `b`:
  ```cpp
  uint32_t start = block_bases[b >> 4];
  for (uint32_t j = (b & ~15u); j < b; ++j) start += bucket_counts[j];
  uint32_t end = start + bucket_counts[b];
  ```
  (At most 15 `uint8_t` additions = ~3 ns; supports up to **255 entries per bucket**!)

**Per-Entry Metadata (`meta_offset`, sorted descending by `log_freq_q8` within each bucket)**:
```cpp
// For L <= 4 (95.5% of vocabulary — 4-byte aligned, cache-friendly scan):
struct WordMeta4 {
    uint8_t  exact_bits;   // Bits [0 .. 2L-1]: right-letter flags
    uint8_t  flags;        // Shared Entry Flags
    int16_t  log_freq_q8;  // Signed Q8.8 natural log-frequency
};
static_assert(sizeof(WordMeta4) == 4, "WordMeta4 must be 4 bytes");

// For L = 5..8 (6 bytes, 2-byte aligned):
struct WordMeta6 {
    uint16_t exact_bits;   // Bits [0 .. 2L-1]: right-letter flags
    int16_t  log_freq_q8;  // Signed Q8.8 natural log-frequency
    uint8_t  flags;        // Shared Entry Flags
    uint8_t  reserved;     // 0
};
static_assert(sizeof(WordMeta6) == 6, "WordMeta6 must be 6 bytes");
```

**Word Text (`text_offset`)**:
- For every entry with `(flags & ENTRY_UTF8_OVERFLOW) == 0`: exact `L` BMP UTF-16LE code units at `uint16_t text_u16[entry_idx * L .. entry_idx * L + L)`. Zero-copy for JNI `NewString`, `CharLM`, and `NeuralCoreV2`; trivial 6-line inline UTF-8 conversion for UTF-8 API callers.
- If `(flags & ENTRY_UTF8_OVERFLOW) != 0`: `text_u16[entry_idx * L + 0..1]` stores a `uint32_t` byte offset into `utf8_pool` (NUL-terminated UTF-8 string).

### 5.2 Section 2: `SINGLE_CHARS` (`section_id = 2`)

Stores the complete `8105.dict.yaml` character-reading table with `base.dict.yaml`-attested polyphone Bayesian log-priors and O(1) lookup for both 26-key exact Xiaohe and 14-key dual-key slots.

```cpp
struct SingleCharsHeader {
    uint32_t xiaohe_table_offset;  // Direct 26x26 = 676 XiaoheSlotDesc entries (5,408 B)
    uint32_t slot14_table_offset;  // Direct 14x14 = 196 Slot14MapDesc entries (1,568 B)
    uint32_t entries_offset;       // SingleCharEntry[total_entries] (12 bytes each)
    uint32_t char_max_offset;      // Sorted CharMaxFreq[unique_chars] (8 bytes each)
    uint32_t pinyin_pool_offset;   // NUL-terminated ASCII pinyin strings
    uint32_t total_entries;
    uint32_t unique_chars;
    uint32_t valid_xiaohe_codes;   // ~423 valid Xiaohe 2-char codes
}; // 32 bytes

struct XiaoheSlotDesc {
    uint32_t entry_start;     // Index into SingleCharEntry[]
    uint16_t entry_count;     // Sorted descending by log_freq_q8
    uint16_t pinyin_offset;   // Byte offset into pinyin_pool (0xFFFF = invalid Xiaohe code)
}; // 8 bytes, indexed by (c0 - 'a') * 26 + (c1 - 'a')

struct Slot14MapDesc {
    uint16_t xiaohe_idx[4];   // Up to 4 valid 26x26 indices (0xFFFF = unused)
}; // 8 bytes, indexed by d0 * 14 + d1

struct SingleCharEntry {
    uint32_t codepoint;          // Full Unicode scalar (supports BMP + 212 non-BMP 8105 chars)
    int16_t  log_freq_q8;        // Calibrated ln(wt / Z_8105) * 256
    int16_t  polyphone_prior_q8; // 0 for monophones & attested; [-640..0] soft prior; -896 for unattested zero
    uint16_t attested_count;     // Word attestation count in base.dict.yaml (clamped 65535)
    uint8_t  flags;              // bit0=ATTESTED, bit1=POLYPHONE, bit2=PRIMARY_READING, bit3=UNATTESTED_ZERO
    uint8_t  reserved;
}; // 12 bytes

struct CharMaxFreq {
    uint32_t codepoint;          // Sorted ascending for O(log V) reverse lookup
    int16_t  max_log_freq_q8;
    uint16_t primary_xiaohe_idx; // 26x26 index of highest-weight reading
}; // 8 bytes
```

### 5.3 Section 3: `CHAR_LM` (`section_id = 3`)

Binary mmap replacement for `flypy14_lm.tsv` with `O(1)` bigram row lookup, near-`O(1)` trigram row lookup (indexed by `id0` -> avg 2–3 `id1` keys), and `O(log K)` binary search inside each row.

```cpp
struct CharLmHeader {
    uint32_t vocab_size;           // V (e.g. 7,042 BMP Hanzi)
    uint32_t bi_trans_count;       // Total bigram transitions
    uint32_t tri_row_count;        // R_tri: number of (c0, c1) trigram rows
    uint32_t tri_trans_count;      // Total trigram transitions
    uint32_t vocab_offset;         // uint16_t vocab_u16[V] (sorted ascending BMP codepoints)
    uint32_t init_cost_offset;     // uint8_t  init_cost_q6[V]
    uint32_t uni_cost_offset;      // uint8_t  uni_cost_q6[V]
    uint32_t bi_offsets_offset;    // uint32_t bi_offsets[V + 1]
    uint32_t bi_trans_offset;      // uint8_t  bi_trans[bi_trans_count * 3]
    uint32_t tri_first_dir_offset; // uint32_t tri_first_dir[V + 1]
    uint32_t tri_id1_offset;       // uint16_t tri_id1[R_tri]
    uint32_t tri_blocks_offset;    // uint32_t tri_block_bases[(R_tri + 15) / 16] + uint8_t tri_counts[R_tri]
    uint32_t tri_trans_offset;     // uint8_t  tri_trans[tri_trans_count * 3]
    uint8_t  cost_scale;           // 6 (1/6 nat units, matches Flypy14Decoder.kt)
    uint8_t  default_init_cost;    // 80
    uint8_t  default_uni_cost;     // 80
    uint8_t  tri_backoff_penalty;  // 3
    uint8_t  uni_backoff_penalty;  // 7
    uint8_t  trans_stride;         // 3 bytes: [u16_le next_char_id, u8 cost_q6]
    uint16_t lm_flags;             // bit0: 0=compact (<6MB total), 1=full (lossless flypy14_lm.tsv)
}; // 60 bytes (+ 4 bytes pad = 64 bytes)
```

**Transition Entry (`3 bytes`, sorted ascending by `next_char_id` per row)**:
- Bytes `[0..1]`: `uint16_t next_char_id` (little-endian index into `vocab_u16`)
- Byte `[2]`: `uint8_t cost_q6` (`0..93`, integer units of `1/6 nat`; `-ln P = cost_q6 / 6.0f`)

**Scoring Rule (exact parity with `Flypy14Decoder.kt`)**:
- `prev == 0`: `init_cost_q6[id]` (or `default_init_cost = 80` if OOV)
- Else:
  - Lookup trigram `(id0, id1) -> id2` (if `prev_prev != 0`) -> `tri_cost`
  - Lookup bigram `(id1) -> id2` -> `bi_cost`
  - If `tri_found`: `tri_cost`
  - Else if `bi_found`: `bi_cost + (tri_row_exists ? tri_backoff_penalty : 0)`
  - Else: `uni_cost_q6[id2] + uni_backoff_penalty`

### 5.4 Section 4: `EN_MIXED` (`section_id = 4`)

Frequency-ranked English + Mixed CN-EN section (`en.dict.yaml`, `en_ext.dict.yaml`, `cn_en_flypy.txt`, curated high-frequency core, and Layer-1 alphanumeric/mixed hotwords like `DeepSeek`, `Qwen3.5`, `Citywalk`).

```cpp
struct EnMixedHeader {
    uint32_t entry_count;        // N entries, sorted lexicographically by lower_code
    uint32_t entries_offset;     // EnMixedEntry[N] (12 bytes each)
    uint32_t code14_idx_offset;  // EnCode14Ref[M] (12 bytes each), sorted by (key14_hash64, -log_freq_q8)
    uint32_t code14_count;       // M entries having valid 14-key alpha projection
    uint32_t string_pool_offset; // Deduplicated NUL-terminated UTF-8 pool (lower_code & display_text share offset when equal)
    uint32_t string_pool_size;
    uint32_t first_char_dir[27]; // Direct index into entries[] by ASCII 'a'..'z' (slot 26 = digits/symbols)
}; // 132 bytes (+ 4 bytes pad = 136 bytes)

struct EnMixedEntry {
    uint32_t code_off;     // Offset in string_pool -> lowercase lookup key (e.g. "deepseek", "bvj", "qwen3.5")
    uint32_t text_off;     // Offset in string_pool -> canonical display UTF-8 (e.g. "DeepSeek", "B站", "Qwen3.5")
    int16_t  log_freq_q8;  // Calibrated Zipf log-frequency * 256
    uint8_t  code_len;     // Byte length of lower_code
    uint8_t  flags;        // Shared Entry Flags (ENTRY_IS_EN / ENTRY_IS_MIXED / ENTRY_IS_CURATED_MIXED / ENTRY_IS_HOTWORD)
}; // 12 bytes

struct EnCode14Ref {
    uint64_t key14_packed; // Up to 16 14-key nibbles (4 bits each, left-aligned MSB = char 0, 0-padded)
    uint32_t entry_idx;    // Index into EnMixedEntry[]
}; // 12 bytes
```

**Supported Queries**:
1. **Exact & Prefix Lookup (`lookupPrefix("hel", topK)`)**: Uses `first_char_dir` + binary search on `EnMixedEntry[]` to obtain the contiguous `[lo, hi)` prefix range in `O(log N)`, then selects Top-K by `log_freq_q8` descending (`"hello"`, `"help"`, `"held"`, ...).
2. **14-Key Dual-Letter Lookup (`lookup14Key("BCJ")` -> `"B站"`, `"GElO"` -> `"hello"`)**: Computes left-aligned `key14_packed` + prefix mask and binary-searches `EnCode14Ref[]`, returning matches already ordered by `log_freq_q8` descending!

### 5.5 Section 5: `DELTA_META` (`section_id = 5`, Layer 1 & Layer 2)

```cpp
struct DeltaMetaHeader {
    uint32_t shard_name_off;      // NUL-terminated UTF-8 shard name in meta_pool
    uint32_t source_format_off;   // "rime_yaml" | "sogou_scel" | "hotword_tsv" | "user_memory"
    int16_t  priority_bias_q8;    // Optional additive calibrated log-odds bias (default 0)
    uint16_t reserved;
    uint32_t tombstone_count;     // Number of suppressed UTF-8 words from lower layers
    uint32_t tombstone_offs_off;  // uint32_t[tombstone_count] offsets into meta_pool (sorted UTF-8)
    uint32_t meta_pool_offset;
    uint32_t meta_pool_size;
    uint32_t pad;                 // 0 (8-byte alignment)
}; // 32 bytes
```

### 5.6 Layer-1 Delta Shard Compilation Rules

`build_typeneo_dat_v2.py --build-delta` accepts:
1. **Rime `.dict.yaml`** (standard `word\tpinyin[\tweight]` with YAML `--- ...` header; supports pure Hanzi, mixed CN-EN, and numeric tokens like `Qwen3.5`, `GPT-5`).
2. **Sogou `.scel`** (binary cell dictionary: parses UTF-16LE metadata, Pinyin table at `0x1540`, and word records at `0x2628`, mapping Pinyin indices to Xiaohe codes automatically).
3. **Hotword TSV / plain list** (`word[\tpinyin][\tweight_or_rank]`; when `pinyin` is omitted for pure Hanzi, auto-annotates using `8105.dict.yaml` primary readings; mixed CN-EN/alphanumeric words like `DeepSeek`, `Qwen3.5`, `Citywalk`, `B站` are automatically indexed in `EN_MIXED` with both lowercase code and 14-key projection, preserving casing and digits!).
- **No `[40, 400]` weight clamping**: All weights calibrate directly into `log_freq_q8` (`ln(wt / 1e9)` or rank-based Zipf `-6.8 - 0.95*ln(r+4)`), tagged with `ENTRY_IS_HOTWORD`.
- **Sparse Index Selection**: Automatically chooses `DIR2_SUF16`/`DIR2_SUF32` instead of `DIRECT14_4`/`DIR4_SUF16` when bucket count `< 8,192`, keeping a 1,000-hotword delta `.tdat` under ~40 KB and loadable in `< 1 ms`.

---

## 6. Wave 2 C++ `LayeredDatLexicon` API Contract

```cpp
struct WordHit {
    std::string utf8_word;
    std::string exact_xiaohe; // 2*L lowercase Xiaohe chars
    float       log_freq;     // log_freq_q8 / 256.0f
    uint8_t     flags;
    uint8_t     layer_id;
};

class LayeredDatLexicon {
public:
    bool MountLayer(uint8_t layer_id, const void* mmap_base, size_t size, std::string* err);
    void UnmountLayer(uint8_t layer_id);

    // Unified 14-key tap / mixed swipe / 26-key exact Xiaohe lookup (max_results >= 64 supported)
    void LookupWords(std::string_view code, int max_results, std::vector<WordHit>& out) const;
    // Odd-length lookahead prefix scan (e.g. 3, 5, 7 tokens -> contiguous range in L=(len+1)/2)
    void LookupOddPrefix(std::string_view odd_code, int max_results, std::vector<WordHit>& out) const;
    // 8105 single-char slot lookup (14-key 2-token or 26-key 2-char exact Xiaohe)
    void LookupSlotChars(char t0, char t1, int max_chars, std::vector<SlotCharHit>& out) const;
    // O(1)/O(log K) distilled char-LM transition cost in 1/6-nat units
    int  CharLmStepCost(uint16_t prev_prev, uint16_t prev, uint16_t curr) const;
    // Zipf-ranked English & Mixed CN-EN prefix / 14-key lookup
    void LookupEnMixedPrefix(std::string_view prefix, int max_results, std::vector<EnHit>& out) const;
    void LookupEnMixed14Key(std::string_view code14, int max_results, std::vector<EnHit>& out) const;
};
```

---

## 7. 7-Axis Commercial Eval Suite (`scripts/eval_suite_v2/`) Specification

To prevent overfitting to a single formal/dialog benchmark, `eval_suite_v2` evaluates 14-key and 26-key Xiaohe across **7 orthogonal axes** (initial curated+synthetic pack: `>= 200` programmatically verified cases in `seed_cases.jsonl`, scalable to `5,000–8,000` via `build_eval_corpus.py`):

| Axis ID | Axis Name | Focus & Real Failure Modes Covered |
| :-: | :--- | :--- |
| `1` | `daily_chat` | Colloquial WeChat/social phrasing, spoken particles (`呀/吗/呢/吧/啦`), temporary 2-char combos (`房吗/您我/的挺/她呀/进一/的地/恭王`), `oral_guard` collisions (`他挑/开心地/笑了`) |
| `2` | `formal_work` | News, policy, workplace emails, long sentences with left-to-right myopia traps (`商旅酒店` vs `长老酒店`, `故宫得游玩` vs `故宫的游玩`, `奶牛主产区` vs `白内助产区`) |
| `3` | `tech_mixed` | Developer & AI workflows, mixed CN-EN & digits (`DeepSeek`, `Qwen3.5`, `Cursor`, `PR`, `API`, `B站`, `Wi-Fi密码`, `iOS`, `C++`, `GitHub`) |
| `4` | `entities_hotwords` | POIs, person names, brands, movies, trending hotwords (`Citywalk`, `护国寺`, `都季`, `哪吒`, `黑神话悟空`, regional landmarks) |
| `5` | `noisy_fuzzy` | Adjacent-key spatial edge taps, single-key typos, Southern/Northern fuzzy initials & finals (`zh/z`, `ch/c`, `sh/s`, `n/l`, `an/ang`, `en/eng`, `in/ing`), odd-length intermediate stability |
| `6` | `after_cursor` | Mid-sentence insertion & editing with non-empty `suffix_context` (up to 32 chars after cursor, e.g., prefix `"今天去"` + suffix `"开会"` / `"吃饭"`) |
| `7` | `multi_turn_replay` | Ordered multi-turn dialogue sessions (`session_id`, `turn_index`) measuring online learning convergence (2nd-occurrence Top-1 hit rate for OOV person names, project codenames, and newly coined phrases, plus undo/delete forgetting checks) |

### 7.1 Required Metrics (`metrics.py`)

| Metric | Definition | Milestone Gate |
| :--- | :--- | :--- |
| **First-Frame Top-1** | Fraction of cases where Frame-1 visible `slot[0] == gold` | P6.5 baseline -> V2 dramatic lift via 16ms fusion |
| **Final Top-1** | Fraction of cases where final settled `slot[0] == gold` | `>= 87%` on long sentences (M2), `>= 92%` (M5) |
| **Top-5** | Fraction of cases where `gold` is in `final_candidates[:5]` | Track overall & per-axis |
| **First-Screen Recall** | Fraction of cases where `gold` is within the first visible candidate screen (`first_screen_size`, default `6`) | Measures zero-scroll hit rate |
| **KSPC** | Keystrokes Per Character: $\frac{\sum (\text{raw\_keystrokes} + \text{selection\_keystrokes})}{\sum \text{len(gold)}}$ (slot 0 Space = 1 key; page/tap penalty for rank > 1; fallback miss penalty) | Lower is better |
| **Candidate Jump Rate** | Fraction of cases where Frame-1 visible `slot[0]` differs from Final `slot[0]` | `< 10%` (M1), `< 5%` (M2) |
| **Space WYSIWYG Mismatch Rate** | Fraction of Space commits where `committed_text != visible_slot0_at_press` | `< 1%` (strictly `0%` when `slot0Pinned=true`, ADR-009) |
| **Latency P50 / P95 / P99 (ms)** | Distribution of per-keystroke / final-key decode latencies in milliseconds | P50 `<= 15 ms` on ARM64 |
| **Multi-Turn Learning Convergence** | On Axis 7 repeat turns (`turn_index >= 1`, `is_repeat_entity = true`), Turn-2+ Top-1 hit rate | `>= 95%` (M3) |

### 7.2 A/B Comparison (`P6.5` vs `Engine v2`)

`metrics.py` and `run_eval.py --compare <p65.jsonl> <v2.jsonl>` emit both JSON and Markdown side-by-side delta tables showing `P6.5`, `Engine v2`, and `Delta (v2 - P6.5)` globally and per-axis across all 7 axes, plus regression case lists (any case that dropped from Top-1 in P6.5 to non-Top-1 in v2).
