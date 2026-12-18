// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <shared_mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

namespace typeneo::v2 {

// Shared entry flags (frozen in docs/typeneo-v2-dat-and-eval-spec.md)
constexpr uint8_t kEntryIsWord = 0x01;
constexpr uint8_t kEntryIsMixed = 0x02;
constexpr uint8_t kEntryIsEn = 0x04;
constexpr uint8_t kEntryIsOral = 0x08;
constexpr uint8_t kEntryIsHotword = 0x10;
constexpr uint8_t kEntryIsUser = 0x20;
constexpr uint8_t kEntryIsCuratedMixed = 0x40;
constexpr uint8_t kEntryUtf8Overflow = 0x80;

// Single-char flags
constexpr uint8_t kCharFlagAttested = 0x01;
constexpr uint8_t kCharFlagPolyphone = 0x02;
constexpr uint8_t kCharFlagPrimary = 0x04;
constexpr uint8_t kCharFlagUnattestedZero = 0x08;

// Layer IDs
constexpr uint8_t kLayerBase = 0;
constexpr uint8_t kLayerDelta = 1;
constexpr uint8_t kLayerUser = 2;

struct WordHit {
  std::string utf8_word;
  std::string exact_xiaohe;  // 2*L lowercase Xiaohe chars (or empty for non-Hanzi user entries)
  float log_freq = -12.0f;
  uint8_t flags = 0;
  uint8_t layer_id = 0;
  bool pinned = false;
};

struct SlotCharHit {
  uint32_t codepoint = 0;
  std::string utf8_char;
  std::string pinyin;
  std::string exact_xiaohe;  // 2 lowercase chars
  float log_freq = -12.0f;
  float polyphone_prior = 0.0f;
  uint16_t attested_count = 0;
  uint8_t flags = 0;
  bool pinned = false;
};

struct EnHit {
  std::string lower_code;
  std::string display_text;
  float log_freq = -12.0f;
  uint8_t flags = 0;
  uint8_t layer_id = 0;
  bool pinned = false;
};

struct CharFollowupHit {
  uint16_t codepoint = 0;
  int cost_q6 = 80;
};

// ============================================================================
// Canonical 14-Key & UTF-8 Utility Functions
// ============================================================================
int TokenToDigit(char ch) noexcept;
bool IsRightLetter(char ch) noexcept;
char DigitToToken(int d) noexcept;
char DigitToLetter(int d, int right_bit) noexcept;

bool ParseQueryCode(
    std::string_view code,
    uint8_t* digits_out,
    size_t max_len,
    size_t* out_len,
    uint32_t* out_mask,
    uint32_t* out_bits) noexcept;

std::string ReconstructXiaohe(const uint8_t* digits, size_t len, uint32_t exact_bits);
std::string DigitsToCode14(const uint8_t* digits, size_t len);
uint64_t PackEnKey14U64(std::string_view alpha_lower) noexcept;
std::pair<uint64_t, uint64_t> PackCode14QueryU64(std::string_view code14) noexcept;

void AppendUtf8(uint32_t cp, std::string& out);
void Utf16LeToUtf8(const uint8_t* raw_le, size_t num_u16, std::string& out);
bool DecodeUtf8Codepoints(std::string_view text, std::vector<uint32_t>& out);
uint32_t ComputeCrc32(const uint8_t* data, size_t len) noexcept;

// ============================================================================
// Single Zero-Copy mmap TDAT2 File Representation
// ============================================================================
class Tdat2File {
 public:
  Tdat2File() = default;
  ~Tdat2File();

  Tdat2File(const Tdat2File&) = delete;
  Tdat2File& operator=(const Tdat2File&) = delete;

  bool Open(const std::string& file_path, std::string* error_out = nullptr);
  bool OpenMemory(const uint8_t* data, size_t size, std::string* error_out = nullptr);
  void Close();

  bool IsValid() const noexcept { return valid_; }
  uint8_t LayerId() const noexcept { return layer_id_; }
  uint32_t WordEntryCount() const noexcept { return word_entry_count_; }
  uint32_t CharEntryCount() const noexcept { return char_entry_count_; }
  uint32_t LmTransitionCount() const noexcept { return lm_transition_count_; }
  uint32_t EnMixedEntryCount() const noexcept { return en_mixed_entry_count_; }
  float PriorityBias() const noexcept { return priority_bias_; }
  const std::unordered_set<std::string>& Tombstones() const noexcept { return tombstones_; }

  bool HasCnWords() const noexcept { return has_cn_words_; }
  bool HasSingleChars() const noexcept { return has_single_chars_; }
  bool HasCharLm() const noexcept { return has_char_lm_; }
  bool HasEnMixed() const noexcept { return has_en_mixed_; }

  void LookupWords(std::string_view code, int max_results, std::vector<WordHit>& out) const;
  void LookupOddPrefix(std::string_view odd_code, int max_results, std::vector<WordHit>& out) const;
  void LookupSlotChars(char t0, char t1, int max_chars, std::vector<SlotCharHit>& out) const;
  void LookupOddSlotChars(char t0, int max_chars, std::vector<SlotCharHit>& out) const;
  bool LookupCharMaxFreq(uint32_t cp, float* out_log_freq, uint16_t* out_primary_xh_idx) const;
  std::string XiaoheIdxToPinyin(uint16_t idx26) const;

  int CharLmStepCost(uint16_t prev_prev, uint16_t prev, uint16_t curr) const noexcept;
  int CharLmUnigramCost(uint16_t ch) const noexcept;
  void CharLmTopFollowups(
      uint16_t prev_prev,
      uint16_t prev,
      int max_results,
      std::vector<CharFollowupHit>& out) const;

  void LookupEnMixedPrefix(std::string_view prefix, int max_results, std::vector<EnHit>& out) const;
  void LookupEnMixed14Key(
      std::string_view code14,
      int max_results,
      bool exact_len,
      std::vector<EnHit>& out) const;

 private:
  struct LenTableView {
    bool present = false;
    uint8_t syl_len = 0;
    uint8_t index_mode = 0;
    uint8_t meta_stride = 0;
    uint32_t num_buckets = 0;
    uint32_t num_entries = 0;
    const uint8_t* index_ptr = nullptr;
    const uint8_t* count_ptr = nullptr;
    const uint8_t* meta_ptr = nullptr;
    const uint8_t* text_ptr = nullptr;
    const uint8_t* utf8_pool_ptr = nullptr;
    size_t utf8_pool_max = 0;
  };

  bool ParseAndVerify(std::string* error_out);
  void BucketRangeNonDirect(const LenTableView& tbl, uint32_t bucket_idx, uint32_t& start, uint32_t& end) const noexcept;
  void ReadCnEntry(const LenTableView& tbl, uint32_t entry_idx, const uint8_t* digits, WordHit& hit) const;
  int32_t LmCharId(uint16_t cp) const noexcept;
  int LmSearchTrans(const uint8_t* trans_base, uint32_t start, uint32_t end, uint16_t target_id) const noexcept;
  void ReadEnEntry(uint32_t idx, EnHit& hit) const;

  const uint8_t* base_ = nullptr;
  size_t size_ = 0;
  bool owns_mmap_ = false;
#if defined(_WIN32)
  void* win_file_ = nullptr;
  void* win_mapping_ = nullptr;
#else
  int posix_fd_ = -1;
#endif

  bool valid_ = false;
  uint8_t layer_id_ = 0;
  uint32_t word_entry_count_ = 0;
  uint32_t char_entry_count_ = 0;
  uint32_t lm_transition_count_ = 0;
  uint32_t en_mixed_entry_count_ = 0;

  // Section 1: CN_WORDS (index 0 -> L=2 .. index 6 -> L=8)
  bool has_cn_words_ = false;
  LenTableView cn_tables_[7];

  // Section 2: SINGLE_CHARS
  bool has_single_chars_ = false;
  const uint8_t* sc_xiaohe_tbl_ = nullptr;
  const uint8_t* sc_slot14_tbl_ = nullptr;
  const uint8_t* sc_entries_ = nullptr;
  const uint8_t* sc_char_max_ = nullptr;
  const uint8_t* sc_pinyin_pool_ = nullptr;
  size_t sc_pinyin_pool_max_ = 0;
  uint32_t sc_total_entries_ = 0;
  uint32_t sc_unique_chars_ = 0;

  // Section 3: CHAR_LM
  bool has_char_lm_ = false;
  uint32_t lm_vocab_size_ = 0;
  uint32_t lm_bi_trans_count_ = 0;
  uint32_t lm_tri_row_count_ = 0;
  uint32_t lm_tri_trans_count_ = 0;
  const uint8_t* lm_vocab_ = nullptr;
  const uint8_t* lm_init_cost_ = nullptr;
  const uint8_t* lm_uni_cost_ = nullptr;
  const uint8_t* lm_bi_offsets_ = nullptr;
  const uint8_t* lm_bi_trans_ = nullptr;
  const uint8_t* lm_tri_first_dir_ = nullptr;
  const uint8_t* lm_tri_id1_ = nullptr;
  const uint8_t* lm_tri_blocks_ = nullptr;
  const uint8_t* lm_tri_trans_ = nullptr;
  uint8_t lm_default_init_ = 80;
  uint8_t lm_default_uni_ = 80;
  uint8_t lm_tri_backoff_ = 3;
  uint8_t lm_uni_backoff_ = 7;

  // Section 4: EN_MIXED
  bool has_en_mixed_ = false;
  uint32_t en_entry_count_ = 0;
  uint32_t en_code14_count_ = 0;
  const uint8_t* en_entries_ = nullptr;
  const uint8_t* en_code14_idx_ = nullptr;
  const uint8_t* en_string_pool_ = nullptr;
  uint32_t en_string_pool_size_ = 0;
  uint32_t en_first_char_dir_[27]{};

  // Section 5: DELTA_META
  float priority_bias_ = 0.0f;
  std::string shard_name_;
  std::string source_format_;
  std::unordered_set<std::string> tombstones_;
};

// ============================================================================
// Three-Layer Hot-Swappable Lexicon (Layer 0 Base + Layer 1 Deltas + Layer 2 User)
// ============================================================================
class LayeredDatLexicon {
 public:
  LayeredDatLexicon();

  bool InitBase(const std::string& base_tdat_path, std::string* error_out = nullptr);
  bool MountDeltaShard(
      const std::string& shard_id,
      const std::string& delta_tdat_path,
      std::string* error_out = nullptr);
  bool UnmountDeltaShard(const std::string& shard_id);

  bool UpsertUserEntry(
      const std::string& canonical_pinyin,
      const std::string& text,
      float log_boost,
      int flags);
  bool DeleteUserEntry(const std::string& canonical_pinyin, const std::string& text);
  bool SetPinOrBlock(const std::string& canonical_pinyin, const std::string& text, int state);
  void ClearUserLayer();

  bool IsBaseLoaded() const;

  void LookupWords(
      std::string_view code,
      int max_results,
      bool incognito,
      std::vector<WordHit>& out) const;

  void LookupOddPrefix(
      std::string_view odd_code,
      int max_results,
      bool incognito,
      std::vector<WordHit>& out) const;

  void LookupSlotChars(
      char t0,
      char t1,
      int max_chars,
      bool incognito,
      std::vector<SlotCharHit>& out) const;

  void LookupOddSlotChars(char t0, int max_chars, std::vector<SlotCharHit>& out) const;

  int CharLmStepCost(uint16_t prev_prev, uint16_t prev, uint16_t curr) const;
  int CharLmUnigramCost(uint16_t ch) const;
  void CharLmTopFollowups(
      uint16_t prev_prev,
      uint16_t prev,
      int max_results,
      std::vector<CharFollowupHit>& out) const;

  void LookupEnMixedPrefix(
      std::string_view prefix,
      int max_results,
      bool incognito,
      std::vector<EnHit>& out) const;

  void LookupEnMixed14Key(
      std::string_view code14,
      int max_results,
      bool exact_len,
      bool incognito,
      std::vector<EnHit>& out) const;

  bool LookupCharMaxFreq(uint32_t cp, float* out_log_freq) const;
  std::string PinyinToXiaohe(std::string_view syllable) const;
  std::string XiaoheToPinyin(std::string_view xh2) const;
  std::string ConvertPinyinSequenceToXiaohe(std::string_view space_pinyin) const;
  std::string ConvertXiaoheSequenceToPinyin(std::string_view xh_seq) const;

  // Query all pinned user entries for a given 14-key / exact query code (empty when incognito).
  void LookupPinnedForCode(
      std::string_view code,
      bool incognito,
      std::vector<WordHit>& out) const;

  bool IsWordSuppressed(std::string_view code14, const std::string& text, bool incognito) const;

 private:
  struct UserEntry {
    std::string canonical_pinyin;
    std::string exact_xiaohe;
    std::string code14;
    uint32_t exact_bits = 0;
    std::string lower_code;
    std::string text;
    float log_boost = 0.0f;
    uint8_t flags = kEntryIsUser;
    int pin_state = 0;  // 0=normal, 1=pin, -1=block
  };

  void InitBuiltinXiaoheTables();
  void RebuildDeltaTombstonesLocked();
  bool IsSuppressedLocked(std::string_view code14, const std::string& text, bool incognito) const;
  int GetPinStateLocked(std::string_view code14, const std::string& text, bool incognito) const;

  mutable std::shared_mutex rw_mutex_;
  std::shared_ptr<const Tdat2File> base_layer_;
  std::unordered_map<std::string, std::shared_ptr<const Tdat2File>> delta_shards_;
  std::unordered_set<std::string> delta_tombstones_;

  // Layer-2 user overlay (bypassed instantly when incognito == true)
  std::unordered_map<std::string, std::vector<UserEntry>> user_by_code14_;
  std::unordered_map<std::string, std::vector<UserEntry>> user_by_lower_;
  std::unordered_map<std::string, int> user_pin_block_;
  std::unordered_set<std::string> user_global_blocked_;

  // Bidirectional Xiaohe <-> full pinyin tables
  std::unordered_map<std::string, std::string> py_to_xh_;
  std::unordered_map<std::string, std::string> xh_to_py_;
};

}  // namespace typeneo::v2
