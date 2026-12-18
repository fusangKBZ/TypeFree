// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <cstdint>
#include <shared_mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "layered_dat_lexicon.h"

namespace typeneo::v2 {

// Exact pinned candidate bit flags matching com.typefree.imecore.V2Candidate
constexpr int32_t kCandFlagWord = 1;
constexpr int32_t kCandFlagSentence = 2;
constexpr int32_t kCandFlagChar = 4;
constexpr int32_t kCandFlagUser = 8;
constexpr int32_t kCandFlagHotword = 16;
constexpr int32_t kCandFlagMixedEn = 32;
constexpr int32_t kCandFlagCacheBoost = 64;
constexpr int32_t kCandFlagFuzzy = 128;

// App domain IDs (aligned with SessionCacheContextExtractor)
constexpr int32_t kDomainGeneral = 0;
constexpr int32_t kDomainSocialChat = 1;
constexpr int32_t kDomainTechCode = 2;
constexpr int32_t kDomainMediaSlang = 3;
constexpr int32_t kDomainMapsPoi = 4;
constexpr int32_t kDomainWorkFormal = 5;

// Fuzzy pinyin bitmask (opt-in, default 0)
constexpr int32_t kFuzzyZhZ = 1 << 0;
constexpr int32_t kFuzzyChC = 1 << 1;
constexpr int32_t kFuzzyShS = 1 << 2;
constexpr int32_t kFuzzyNL = 1 << 3;
constexpr int32_t kFuzzyRL = 1 << 4;
constexpr int32_t kFuzzyFH = 1 << 5;
constexpr int32_t kFuzzyAnAng = 1 << 6;
constexpr int32_t kFuzzyEnEng = 1 << 7;
constexpr int32_t kFuzzyInIng = 1 << 8;

struct ScoringWeights {
  // 5-fold CV MERT/Powell calibrated weights on 245-case 7-axis 8x448 eval suite
  // (synced with scripts/eval_suite_v2/v2_scoring_weights.json)
  float w_sp = 0.3380f;     // spatial / fuzzy keystroke log-penalty weight
  float w_nn = 1.0000f;     // neural log-prob weight (scale anchor)
  float w_lex = 0.2670f;    // lexicon word/char log-freq weight
  float w_pr = 0.2500f;     // polyphone reading prior weight
  float w_cache = 0.8550f;  // session cache entity/char + after-context boost weight
  float w_user = 2.4317f;   // user personal memory / pin boost weight
  float w_dom = 2.2000f;    // app domain prior weight
};

struct V2SpatialKey {
  char key_char = '\0';
  char alt_key1 = '\0';
  float alt_penalty1 = 0.0f;  // negative or positive penalty; normalized internally to <= 0
  char alt_key2 = '\0';
  float alt_penalty2 = 0.0f;
};

struct V2DecodeRequest {
  std::string raw_code;
  std::string locked_prefix_pinyin;
  std::string preceding_context;
  std::string after_context;
  int32_t app_domain_id = 0;
  int32_t max_candidates = 40;
  int32_t fuzzy_mask = 0;
  bool enable_spatial = false;
  bool incognito = false;
  std::vector<V2SpatialKey> spatial_keys;
};

struct V2Candidate {
  std::string text;
  std::string reading;
  float score = 0.0f;
  float word_log_prob = 0.0f;
  float neural_log_prob = 0.0f;
  int32_t flags = 0;
  int32_t consumed_keys = 0;
  // Unified 7-feature breakdown [sp, nn, lex, pr, cache, user, dom] for MERT calibration & diagnostics
  float features[7] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
};

// Lightweight thread-safe session topic/entity cache LM (strictly bypassed when incognito=true).
class SessionCacheLM {
 public:
  SessionCacheLM() = default;

  void Update(
      std::string_view before_ctx,
      std::string_view after_ctx,
      std::string_view chat_ctx,
      int32_t app_domain_id);
  void Clear();

  // Temporary negative-feedback suppression after an immediate undo/deletion (strictly bypassed in
  // incognito mode; auto-decays over subsequent context turns and clears on explicit re-selection).
  void RecordUndoRejection(std::string_view utf8_text);
  void ClearUndoRejection(std::string_view utf8_text);
  float ScoreUndoPenalty(std::string_view utf8_text, bool incognito) const;

  float ScoreTextBoost(std::string_view utf8_text, bool incognito) const;
  float ScoreCharBoost(uint32_t cp, bool incognito) const;
  int32_t CurrentDomainId() const noexcept;

 private:
  mutable std::shared_mutex mutex_;
  std::unordered_map<std::string, float> phrase_boost_;
  std::unordered_map<uint32_t, float> char_boost_;
  std::unordered_map<std::string, int> undo_rejections_;  // text -> remaining decay turns
  int32_t domain_id_ = kDomainGeneral;
  uint64_t last_sig_ = 0;
  bool has_sig_ = false;
};

struct LatticeCharEdge {
  uint32_t codepoint = 0;
  std::string utf8_char;
  std::string exact_xiaohe;
  std::string pinyin;
  float char_log_freq = -12.0f;
  float polyphone_prior = 0.0f;
  float spatial_penalty = 0.0f;  // <= 0
  bool is_fuzzy = false;
  bool pinned = false;
};

struct LatticeWordEdge {
  int start_slot = 0;
  int end_slot = 0;  // exclusive
  std::string utf8_word;
  std::string exact_xiaohe;
  std::vector<uint32_t> codepoints;
  float word_log_freq = -12.0f;
  float edge_score = 0.0f;       // calibrated unified edge score (higher is better)
  float spatial_penalty = 0.0f;  // <= 0
  uint8_t entry_flags = 0;
  uint8_t layer_id = 0;
  bool pinned = false;
  bool is_fuzzy = false;
  bool cache_boosted = false;
};

struct LatticeBuildResult {
  std::string effective_code;
  int num_complete_slots = 0;
  bool has_trailing_odd = false;
  char trailing_odd_token = '\0';
  int locked_slots = 0;

  // Per-slot candidate chars (size == num_complete_slots)
  std::vector<std::vector<LatticeCharEdge>> slot_chars;

  // Word edges indexed by start_slot (size == num_complete_slots)
  std::vector<std::vector<LatticeWordEdge>> word_edges_by_start;

  // Reverse Word-Lattice Viterbi A* Future-Cost upper bound h*(s) for s in [0..num_complete_slots].
  // h_star[num_complete_slots] = 0.0f; h_star[s] >= expected best remaining score from slot s..T.
  std::vector<float> h_star;

  // Synchronous Pass-1 ranked candidates
  std::vector<V2Candidate> pass1_candidates;
};

class UnifiedFlypy14Lattice {
 public:
  UnifiedFlypy14Lattice() = default;

  // Builds the word-char hybrid lattice, computes reverse Viterbi A* potential h*(s),
  // and returns synchronous <3ms Pass-1 candidates.
  LatticeBuildResult DecodePass1(
      const LayeredDatLexicon& lexicon,
      const SessionCacheLM& session_cache,
      const ScoringWeights& weights,
      const V2DecodeRequest& req) const;

  // Helper: computes right-context (after_context) bigram/trigram PMI bonus for a candidate ending.
  static float ComputeAfterContextBonus(
      const LayeredDatLexicon& lexicon,
      const std::vector<uint32_t>& cand_cps,
      const std::vector<uint32_t>& after_cps);

  // Helper: computes domain prior bonus based on entry flags & app_domain_id.
  static float ComputeDomainBonus(
      uint8_t entry_flags,
      int32_t cand_flags,
      int32_t app_domain_id) noexcept;
};

}  // namespace typeneo::v2
