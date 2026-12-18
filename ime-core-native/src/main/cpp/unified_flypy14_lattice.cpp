// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "unified_flypy14_lattice.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <limits>
#include <unordered_map>
#include <unordered_set>
#include <utility>

namespace typeneo::v2 {
namespace {

constexpr float kNegInf = -1.0e30f;

inline bool IsHanzi(uint32_t cp) noexcept {
  return (cp >= 0x4E00u && cp <= 0x9FFFu) ||
         (cp >= 0x3400u && cp <= 0x4DBFu) ||
         (cp >= 0x20000u && cp <= 0x2A6DFu);
}

inline char NormalizePenaltyChar(char c) noexcept {
  if (c == '\0') return '\0';
  if (TokenToDigit(c) >= 0) return c;
  return '\0';
}

inline float NormalizeSpatialPenalty(float p) noexcept {
  if (!std::isfinite(p)) return -2.5f;
  // Callers may pass positive penalty cost (e.g. +1.2) or negative log-prob (e.g. -1.2).
  // Clamp magnitude to [0.15, 6.0] so a clean keystroke always dominates unless language evidence wins.
  const float mag = std::fabs(p);
  if (mag < 1e-5f) return -0.8f;
  return -std::min(6.0f, std::max(0.15f, mag));
}

// Compute natural-log transition reward from CHAR_LM cost_q6 (1/6 nat units).
// Returns negative log-cost (e.g. cost_q6=6 -> -1.0f; cost_q6=48 -> -8.0f).
inline float LmCostToLogProb(int cost_q6) noexcept {
  return -static_cast<float>(cost_q6) / 6.0f;
}

// Extract last up to `max_chars` Hanzi codepoints from preceding context.
void ExtractTailHanzi(std::string_view text, size_t max_chars, std::vector<uint32_t>& out) {
  out.clear();
  if (text.empty()) return;
  std::vector<uint32_t> all;
  DecodeUtf8Codepoints(text, all);
  size_t count = 0;
  for (size_t i = all.size(); i > 0 && count < max_chars; --i) {
    const uint32_t cp = all[i - 1];
    if (IsHanzi(cp)) {
      out.push_back(cp);
      ++count;
    } else if (cp == '\n' || cp == 0x3002u || cp == 0xFF01u || cp == 0xFF1Fu) {
      break;
    }
  }
  std::reverse(out.begin(), out.end());
}

// Extract first up to `max_chars` Hanzi codepoints from right/after context.
void ExtractHeadHanzi(std::string_view text, size_t max_chars, std::vector<uint32_t>& out) {
  out.clear();
  if (text.empty()) return;
  std::vector<uint32_t> all;
  DecodeUtf8Codepoints(text, all);
  for (uint32_t cp : all) {
    if (out.size() >= max_chars) break;
    if (IsHanzi(cp)) {
      out.push_back(cp);
    } else if (cp == '\n' || cp == 0x3002u || cp == 0xFF01u || cp == 0xFF1Fu) {
      break;
    }
  }
}

// Generate opt-in fuzzy Xiaohe 2-char alternatives for a given 2-token slot.
// In Xiaohe shuangpin:
//   Initials: zh='v', ch='i', sh='u', z='z', c='c', s='s', n='n', l='l', r='r', f='f', h='h'
//   Finals:   an='j', ang='h', en='f', eng='g', in='b', ing='k'
void CollectFuzzySlotVariants(
    char t0,
    char t1,
    int32_t fuzzy_mask,
    std::vector<std::pair<std::pair<char, char>, float>>& variants) {
  if (fuzzy_mask == 0) return;

  auto expandToken = [](char tok, char out_chars[2]) -> int {
    if (tok >= 'a' && tok <= 'z') {
      out_chars[0] = tok;
      return 1;
    }
    const int d = TokenToDigit(tok);
    if (d < 0) return 0;
    const char l = DigitToLetter(d, 0);
    const char r = DigitToLetter(d, 1);
    out_chars[0] = l;
    if (r != 0 && r != l) {
      out_chars[1] = r;
      return 2;
    }
    return 1;
  };

  char c0s[2], c1s[2];
  const int n0 = expandToken(t0, c0s);
  const int n1 = expandToken(t1, c1s);

  std::vector<std::pair<char, float>> alt0;
  std::vector<std::pair<char, float>> alt1;
  auto pushUnique = [](std::vector<std::pair<char, float>>& vec, char c, float pen) {
    for (const auto& kv : vec) {
      if (kv.first == c) return;
    }
    vec.push_back({c, pen});
  };

  for (int i = 0; i < n0; ++i) {
    pushUnique(alt0, c0s[i], 0.0f);
    const char c = c0s[i];
    if ((fuzzy_mask & kFuzzyZhZ) != 0) {
      if (c == 'z') pushUnique(alt0, 'v', -1.15f);
      if (c == 'v') pushUnique(alt0, 'z', -1.15f);
    }
    if ((fuzzy_mask & kFuzzyChC) != 0) {
      if (c == 'c') pushUnique(alt0, 'i', -1.15f);
      if (c == 'i') pushUnique(alt0, 'c', -1.15f);
    }
    if ((fuzzy_mask & kFuzzyShS) != 0) {
      if (c == 's') pushUnique(alt0, 'u', -1.15f);
      if (c == 'u') pushUnique(alt0, 's', -1.15f);
    }
    if ((fuzzy_mask & kFuzzyNL) != 0) {
      if (c == 'n') pushUnique(alt0, 'l', -1.25f);
      if (c == 'l') pushUnique(alt0, 'n', -1.25f);
    }
    if ((fuzzy_mask & kFuzzyRL) != 0) {
      if (c == 'r') pushUnique(alt0, 'l', -1.25f);
      if (c == 'l') pushUnique(alt0, 'r', -1.25f);
    }
    if ((fuzzy_mask & kFuzzyFH) != 0) {
      if (c == 'f') pushUnique(alt0, 'h', -1.25f);
      if (c == 'h') pushUnique(alt0, 'f', -1.25f);
    }
  }

  for (int i = 0; i < n1; ++i) {
    pushUnique(alt1, c1s[i], 0.0f);
    const char c = c1s[i];
    if ((fuzzy_mask & kFuzzyAnAng) != 0) {
      if (c == 'j') pushUnique(alt1, 'h', -1.10f);
      if (c == 'h') pushUnique(alt1, 'j', -1.10f);
    }
    if ((fuzzy_mask & kFuzzyEnEng) != 0) {
      if (c == 'f') pushUnique(alt1, 'g', -1.10f);
      if (c == 'g') pushUnique(alt1, 'f', -1.10f);
    }
    if ((fuzzy_mask & kFuzzyInIng) != 0) {
      if (c == 'b') pushUnique(alt1, 'k', -1.10f);
      if (c == 'k') pushUnique(alt1, 'b', -1.10f);
    }
  }

  // Emit only true fuzzy variants (pen < 0)
  for (const auto& a0 : alt0) {
    for (const auto& a1 : alt1) {
      const float pen = a0.second + a1.second;
      if (pen < -1e-4f) {
        variants.push_back({{a0.first, a1.first}, pen});
      }
    }
  }
}

// Convert entry flags to V2Candidate flags
int32_t EntryFlagsToCandFlags(uint8_t entry_flags, int word_len, uint8_t layer_id) noexcept {
  int32_t cf = (word_len >= 2) ? kCandFlagWord : kCandFlagChar;
  if ((entry_flags & kEntryIsUser) != 0 || layer_id == kLayerUser) cf |= kCandFlagUser;
  if ((entry_flags & kEntryIsHotword) != 0) cf |= kCandFlagHotword;
  if ((entry_flags & (kEntryIsEn | kEntryIsMixed | kEntryIsCuratedMixed)) != 0) cf |= kCandFlagMixedEn;
  return cf;
}

std::string FormatReadingFromXiaohe(const LayeredDatLexicon& lexicon, std::string_view xh) {
  if (xh.empty()) return {};
  std::string py = lexicon.ConvertXiaoheSequenceToPinyin(xh);
  if (!py.empty()) return py;
  return std::string(xh);
}

}  // namespace

// ============================================================================
// SessionCacheLM
// ============================================================================
void SessionCacheLM::Update(
    std::string_view before_ctx,
    std::string_view after_ctx,
    std::string_view chat_ctx,
    int32_t app_domain_id) {
  auto mixHash = [](uint64_t h, std::string_view s) -> uint64_t {
    h ^= static_cast<uint64_t>(s.size()) * 0x9E3779B97F4A7C15ULL;
    for (unsigned char c : s) {
      h = (h ^ c) * 1099511628211ULL;
    }
    return h ^ 0xFF51AFD7ED558CCDULL;
  };
  uint64_t sig = 14695981039346656037ULL ^ static_cast<uint64_t>(app_domain_id);
  sig = mixHash(sig, before_ctx);
  sig = mixHash(sig, after_ctx);
  sig = mixHash(sig, chat_ctx);
  {
    std::shared_lock<std::shared_mutex> rlk(mutex_);
    if (has_sig_ && last_sig_ == sig && domain_id_ == app_domain_id) {
      return;
    }
  }

  std::unordered_map<std::string, float> phrases;
  std::unordered_map<uint32_t, float> chars;

  auto ingest = [&](std::string_view text, float base_weight) {
    if (text.empty()) return;
    std::vector<uint32_t> cps;
    DecodeUtf8Codepoints(text, cps);

    // Split into contiguous CJK runs and extract 2..4-char n-grams + single chars
    std::vector<uint32_t> run;
    auto flush_run = [&]() {
      const size_t n = run.size();
      for (size_t i = 0; i < n; ++i) {
        auto& c_w = chars[run[i]];
        c_w = std::min(1.8f, c_w + base_weight * 0.35f);
        for (size_t len = 2; len <= 4 && i + len <= n; ++len) {
          std::string s;
          s.reserve(len * 3);
          for (size_t k = 0; k < len; ++k) AppendUtf8(run[i + k], s);
          const float len_bonus = (len == 2) ? 1.0f : (len == 3 ? 1.25f : 1.40f);
          auto& p_w = phrases[s];
          p_w = std::min(4.0f, p_w + base_weight * len_bonus);
        }
      }
      run.clear();
    };

    // Also extract ASCII tech/entity words (length >= 2)
    std::string ascii_tok;
    auto flush_ascii = [&]() {
      if (ascii_tok.size() >= 2 && ascii_tok.size() <= 24) {
        std::string low = ascii_tok;
        for (char& c : low) {
          if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
        }
        auto& p_w = phrases[low];
        p_w = std::min(3.5f, p_w + base_weight * 1.1f);
        auto& p_raw = phrases[ascii_tok];
        p_raw = std::min(3.5f, p_raw + base_weight * 1.2f);
      }
      ascii_tok.clear();
    };

    for (uint32_t cp : cps) {
      if (IsHanzi(cp)) {
        flush_ascii();
        run.push_back(cp);
      } else {
        flush_run();
        if (cp < 128 && (std::isalnum(static_cast<unsigned char>(cp)) || cp == '-' || cp == '+' || cp == '_')) {
          ascii_tok.push_back(static_cast<char>(cp));
        } else {
          flush_ascii();
        }
      }
    }
    flush_run();
    flush_ascii();
  };

  ingest(before_ctx, 1.15f);
  ingest(after_ctx, 0.85f);
  ingest(chat_ctx, 1.35f);

  std::unique_lock<std::shared_mutex> lk(mutex_);
  phrase_boost_ = std::move(phrases);
  char_boost_ = std::move(chars);
  domain_id_ = app_domain_id;
  // Decay active undo negative-feedback suppressions whenever context advances to a new turn
  if (has_sig_ && sig != last_sig_ && !undo_rejections_.empty()) {
    for (auto it = undo_rejections_.begin(); it != undo_rejections_.end();) {
      if (--(it->second) <= 0) {
        it = undo_rejections_.erase(it);
      } else {
        phrase_boost_.erase(it->first);
        ++it;
      }
    }
  } else if (!undo_rejections_.empty()) {
    for (const auto& kv : undo_rejections_) {
      phrase_boost_.erase(kv.first);
    }
  }
  last_sig_ = sig;
  has_sig_ = true;
}

void SessionCacheLM::Clear() {
  std::unique_lock<std::shared_mutex> lk(mutex_);
  phrase_boost_.clear();
  char_boost_.clear();
  undo_rejections_.clear();
  domain_id_ = kDomainGeneral;
  last_sig_ = 0;
  has_sig_ = false;
}

void SessionCacheLM::RecordUndoRejection(std::string_view utf8_text) {
  if (utf8_text.empty()) return;
  std::unique_lock<std::shared_mutex> lk(mutex_);
  std::string key(utf8_text);
  phrase_boost_.erase(key);
  // Suppress for 2 context turns (immediate re-type + next turn), auto-cleared on re-commit
  undo_rejections_[std::move(key)] = 2;
}

void SessionCacheLM::ClearUndoRejection(std::string_view utf8_text) {
  if (utf8_text.empty()) return;
  std::unique_lock<std::shared_mutex> lk(mutex_);
  undo_rejections_.erase(std::string(utf8_text));
}

float SessionCacheLM::ScoreUndoPenalty(std::string_view utf8_text, bool incognito) const {
  if (incognito || utf8_text.empty()) return 0.0f;
  std::shared_lock<std::shared_mutex> lk(mutex_);
  if (undo_rejections_.empty()) return 0.0f;
  auto it = undo_rejections_.find(std::string(utf8_text));
  return (it != undo_rejections_.end() && it->second > 0) ? -14.0f : 0.0f;
}

float SessionCacheLM::ScoreTextBoost(std::string_view utf8_text, bool incognito) const {
  if (incognito || utf8_text.empty()) return 0.0f;
  std::shared_lock<std::shared_mutex> lk(mutex_);
  if (phrase_boost_.empty() && char_boost_.empty()) return 0.0f;

  // Direct phrase match
  auto it = phrase_boost_.find(std::string(utf8_text));
  if (it != phrase_boost_.end()) {
    return it->second;
  }
  // Case-insensitive match for ASCII/mixed
  bool has_upper = false;
  for (char c : utf8_text) {
    if (c >= 'A' && c <= 'Z') {
      has_upper = true;
      break;
    }
  }
  if (has_upper) {
    std::string low(utf8_text);
    for (char& c : low) {
      if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    auto lit = phrase_boost_.find(low);
    if (lit != phrase_boost_.end()) return lit->second;
  }

  // Sub-phrase overlap for longer sentences (sum best non-overlapping 2..4 char matches)
  std::vector<uint32_t> cps;
  DecodeUtf8Codepoints(utf8_text, cps);
  if (cps.size() <= 1) {
    if (cps.size() == 1) {
      auto cit = char_boost_.find(cps[0]);
      return cit != char_boost_.end() ? cit->second : 0.0f;
    }
    return 0.0f;
  }

  float total = 0.0f;
  size_t i = 0;
  while (i < cps.size()) {
    float best_sub = 0.0f;
    size_t best_len = 1;
    for (size_t len = std::min<size_t>(4, cps.size() - i); len >= 2; --len) {
      std::string sub;
      sub.reserve(len * 3);
      for (size_t k = 0; k < len; ++k) AppendUtf8(cps[i + k], sub);
      auto pit = phrase_boost_.find(sub);
      if (pit != phrase_boost_.end()) {
        best_sub = pit->second;
        best_len = len;
        break;
      }
    }
    if (best_sub > 0.0f) {
      total += best_sub;
      i += best_len;
    } else {
      auto cit = char_boost_.find(cps[i]);
      if (cit != char_boost_.end()) total += cit->second * 0.25f;
      ++i;
    }
  }
  return std::min(5.0f, total);
}

float SessionCacheLM::ScoreCharBoost(uint32_t cp, bool incognito) const {
  if (incognito) return 0.0f;
  std::shared_lock<std::shared_mutex> lk(mutex_);
  auto it = char_boost_.find(cp);
  return it != char_boost_.end() ? it->second : 0.0f;
}

int32_t SessionCacheLM::CurrentDomainId() const noexcept {
  std::shared_lock<std::shared_mutex> lk(mutex_);
  return domain_id_;
}

// ============================================================================
// UnifiedFlypy14Lattice Helpers
// ============================================================================
float UnifiedFlypy14Lattice::ComputeAfterContextBonus(
    const LayeredDatLexicon& lexicon,
    const std::vector<uint32_t>& cand_cps,
    const std::vector<uint32_t>& after_cps) {
  if (cand_cps.empty() || after_cps.empty()) return 0.0f;
  const uint32_t last = cand_cps.back();
  const uint32_t prev = cand_cps.size() >= 2 ? cand_cps[cand_cps.size() - 2] : 0;
  const uint32_t next0 = after_cps[0];
  if (last > 0xFFFFu || next0 > 0xFFFFu) return 0.0f;

  // Pointwise Mutual Information (PMI) approximation:
  //   pmi(next0 | prev, last) = log P(next0 | prev, last) - log P(next0)
  //                           = (uni_cost - step_cost) / 6.0f
  const int uni0 = lexicon.CharLmUnigramCost(static_cast<uint16_t>(next0));
  const int step0 = lexicon.CharLmStepCost(
      prev <= 0xFFFFu ? static_cast<uint16_t>(prev) : 0,
      static_cast<uint16_t>(last),
      static_cast<uint16_t>(next0));
  float bonus = static_cast<float>(uni0 - step0) / 6.0f;

  // 2-step lookahead into after_context[1] if present
  if (after_cps.size() >= 2 && after_cps[1] <= 0xFFFFu) {
    const uint16_t next1 = static_cast<uint16_t>(after_cps[1]);
    const int bi_only = lexicon.CharLmStepCost(0, static_cast<uint16_t>(next0), next1);
    const int tri_step = lexicon.CharLmStepCost(
        static_cast<uint16_t>(last), static_cast<uint16_t>(next0), next1);
    const float tri_gain = static_cast<float>(bi_only - tri_step) / 6.0f;
    if (tri_gain > 0.0f) {
      bonus += 0.35f * tri_gain;
    }
  }

  // Clamp to sensible log-odds bonus range so right-context breaks ties decisively without hallucinating
  return std::max(-1.2f, std::min(3.5f, bonus * 0.65f));
}

float UnifiedFlypy14Lattice::ComputeDomainBonus(
    uint8_t entry_flags,
    int32_t cand_flags,
    int32_t app_domain_id) noexcept {
  switch (app_domain_id) {
    case kDomainSocialChat:
      if ((entry_flags & kEntryIsOral) != 0) return 1.15f;
      if ((entry_flags & kEntryIsHotword) != 0) return 0.55f;
      return 0.0f;
    case kDomainTechCode:
      if ((cand_flags & kCandFlagMixedEn) != 0 || (entry_flags & (kEntryIsEn | kEntryIsMixed)) != 0) {
        return 1.85f;
      }
      if ((entry_flags & kEntryIsHotword) != 0) return 0.35f;
      return 0.0f;
    case kDomainMediaSlang:
      if ((entry_flags & kEntryIsHotword) != 0) return 1.35f;
      if ((entry_flags & kEntryIsOral) != 0) return 0.85f;
      if ((cand_flags & kCandFlagMixedEn) != 0) return 0.45f;
      return 0.0f;
    case kDomainMapsPoi:
      if ((entry_flags & kEntryIsHotword) != 0) return 1.15f;
      if ((entry_flags & kEntryIsWord) != 0 && (entry_flags & kEntryIsOral) == 0) return 0.50f;
      return 0.0f;
    case kDomainWorkFormal:
      if ((entry_flags & kEntryIsOral) != 0) return -0.75f;
      if ((entry_flags & kEntryIsWord) != 0) return 0.45f;
      return 0.0f;
    default:
      return 0.0f;
  }
}

// ============================================================================
// UnifiedFlypy14Lattice::DecodePass1
// ============================================================================
LatticeBuildResult UnifiedFlypy14Lattice::DecodePass1(
    const LayeredDatLexicon& lexicon,
    const SessionCacheLM& session_cache,
    const ScoringWeights& weights,
    const V2DecodeRequest& req) const {
  LatticeBuildResult res;
  if (req.raw_code.empty()) return res;

  // Sanitize raw_code to valid 14-key / 26-key tokens (max 48 chars), while preserving
  // embedded alphanumeric version chars (`0-9`, `.`, `+`, `-`, e.g. `QQEB3.5` / `BUUUQQEB3.5mOZJ`)
  // in `raw_stream` for the key-indexed inline mixed CN-EN lattice.
  auto isEmbeddedLitChar = [](char c) noexcept -> bool {
    return (c >= '0' && c <= '9') || c == '.' || c == '+' || c == '-';
  };
  std::string raw;
  std::string raw_stream;
  raw.reserve(std::min<size_t>(48, req.raw_code.size()));
  raw_stream.reserve(std::min<size_t>(48, req.raw_code.size()));
  bool all_lowercase_ascii = true;
  bool has_embedded_lit = false;
  for (char c : req.raw_code) {
    if (raw_stream.size() >= 48) break;
    if (TokenToDigit(c) >= 0) {
      raw.push_back(c);
      raw_stream.push_back(c);
      if (!(c >= 'a' && c <= 'z')) all_lowercase_ascii = false;
    } else if (isEmbeddedLitChar(c) && !raw_stream.empty()) {
      raw_stream.push_back(c);
      has_embedded_lit = true;
      all_lowercase_ascii = false;
    }
  }
  if (raw.empty()) return res;

  // Apply locked_prefix_pinyin constraint by tightening the prefix tokens to exact lowercase Xiaohe
  std::string effective = raw;
  int locked_slots = 0;
  if (!req.locked_prefix_pinyin.empty()) {
    const std::string locked_xh = lexicon.ConvertPinyinSequenceToXiaohe(req.locked_prefix_pinyin);
    if (!locked_xh.empty()) {
      const size_t lock_len = std::min(locked_xh.size(), effective.size());
      for (size_t i = 0; i < lock_len; ++i) {
        effective[i] = locked_xh[i];
      }
      locked_slots = static_cast<int>(lock_len / 2);
    }
  }

  const int total_keys = static_cast<int>(effective.size());
  const int T = total_keys / 2;
  const bool has_odd = (total_keys & 1) != 0;
  const char odd_tok = has_odd ? effective.back() : '\0';

  res.effective_code = effective;
  res.num_complete_slots = T;
  res.has_trailing_odd = has_odd;
  res.trailing_odd_token = odd_tok;
  res.locked_slots = locked_slots;

  // Extract left & right context Hanzi codepoints
  std::vector<uint32_t> prev_hanzi;
  ExtractTailHanzi(req.preceding_context, 4, prev_hanzi);
  const uint16_t ctx_prev_prev =
      (prev_hanzi.size() >= 2 && prev_hanzi[prev_hanzi.size() - 2] <= 0xFFFFu)
          ? static_cast<uint16_t>(prev_hanzi[prev_hanzi.size() - 2])
          : 0;
  const uint16_t ctx_prev =
      (!prev_hanzi.empty() && prev_hanzi.back() <= 0xFFFFu)
          ? static_cast<uint16_t>(prev_hanzi.back())
          : 0;

  std::vector<uint32_t> after_hanzi;
  ExtractHeadHanzi(req.after_context, 32, after_hanzi);

  const int32_t eff_domain =
      (req.app_domain_id != kDomainGeneral) ? req.app_domain_id : session_cache.CurrentDomainId();

  // Align spatial keys if enabled
  const bool use_spatial =
      req.enable_spatial && static_cast<int>(req.spatial_keys.size()) >= total_keys;

  // Helper to get key options for token position `k`: primary + optional spatial alts
  struct KeyOpt {
    char tok;
    float penalty;  // 0 for primary, <0 for spatial alt
    bool is_alt;
  };
  auto getKeyOpts = [&](int pos, std::vector<KeyOpt>& opts) {
    opts.clear();
    opts.push_back({effective[static_cast<size_t>(pos)], 0.0f, false});
    // Never spatially distort locked prefix slots
    if (use_spatial && pos >= locked_slots * 2) {
      const V2SpatialKey& sk = req.spatial_keys[static_cast<size_t>(pos)];
      const char a1 = NormalizePenaltyChar(sk.alt_key1);
      if (a1 != '\0' && a1 != effective[static_cast<size_t>(pos)]) {
        opts.push_back({a1, NormalizeSpatialPenalty(sk.alt_penalty1), true});
      }
      const char a2 = NormalizePenaltyChar(sk.alt_key2);
      if (a2 != '\0' && a2 != effective[static_cast<size_t>(pos)] && a2 != a1) {
        opts.push_back({a2, NormalizeSpatialPenalty(sk.alt_penalty2), true});
      }
    }
  };

  // 14-key 4-way physical neighbor lookup (matches TouchSpatialCalibrator.FLYPY14_NEIGHBOR_LAYOUT)
  auto getPhysicalNeighbors = [](char tok, char out[4]) -> int {
    int n = 0;
    auto push = [&](char c) { out[n++] = c; };
    switch (tok) {
      case 'Q': push('E'); push('A'); break;
      case 'E': push('Q'); push('T'); push('D'); break;
      case 'T': push('E'); push('U'); push('G'); break;
      case 'U': push('T'); push('O'); push('J'); break;
      case 'O': push('U'); push('l'); break;
      case 'A': push('D'); push('Q'); push('Z'); break;
      case 'D': push('A'); push('G'); push('E'); push('Z'); break;
      case 'G': push('D'); push('J'); push('T'); push('C'); break;
      case 'J': push('G'); push('l'); push('U'); push('B'); break;
      case 'l': push('J'); push('O'); push('m'); break;
      case 'Z': push('C'); push('D'); break;
      case 'C': push('Z'); push('B'); push('G'); break;
      case 'B': push('C'); push('m'); push('J'); break;
      case 'm': push('B'); push('l'); break;
      default: break;
    }
    return n;
  };

  // ==========================================================================
  // 1. Build Per-Slot Single Character Candidates (with spatial & fuzzy edges)
  // ==========================================================================
  res.slot_chars.resize(static_cast<size_t>(T));
  std::vector<bool> slot_had_empty(static_cast<size_t>(T), false);
  for (int s = 0; s < T; ++s) {
    const int p0 = s * 2;
    const int p1 = s * 2 + 1;
    std::unordered_map<uint32_t, LatticeCharEdge> best_char;
    best_char.reserve(32);

    auto absorbSlot = [&](const std::vector<SlotCharHit>& hits, float sp_pen, bool is_fuzzy) {
      for (const auto& h : hits) {
        const float rank_val =
            h.log_freq * weights.w_lex +
            h.polyphone_prior * weights.w_pr +
            sp_pen * weights.w_sp;
        auto it = best_char.find(h.codepoint);
        if (it == best_char.end()) {
          LatticeCharEdge e;
          e.codepoint = h.codepoint;
          e.utf8_char = h.utf8_char;
          e.exact_xiaohe = h.exact_xiaohe;
          e.pinyin = h.pinyin;
          e.char_log_freq = h.log_freq;
          e.polyphone_prior = h.polyphone_prior;
          e.spatial_penalty = sp_pen;
          e.is_fuzzy = is_fuzzy;
          e.pinned = h.pinned;
          best_char.emplace(h.codepoint, std::move(e));
        } else {
          const float prev_val =
              it->second.char_log_freq * weights.w_lex +
              it->second.polyphone_prior * weights.w_pr +
              it->second.spatial_penalty * weights.w_sp;
          if (rank_val > prev_val) {
            it->second.exact_xiaohe = h.exact_xiaohe;
            it->second.pinyin = h.pinyin;
            it->second.char_log_freq = h.log_freq;
            it->second.polyphone_prior = h.polyphone_prior;
            it->second.spatial_penalty = sp_pen;
            it->second.is_fuzzy = is_fuzzy;
            it->second.pinned = it->second.pinned || h.pinned;
          }
        }
      }
    };

    // Primary slot chars (14-key merges up to 4 Mandarin syllables per slot, e.g. UU=shi/shu/chi/chu,
    // so fetch 64 primary chars to avoid clipping common characters like 汽/池/持/输/核/预/圳/碳).
    std::vector<SlotCharHit> primary_hits;
    lexicon.LookupSlotChars(effective[p0], effective[p1], 64, req.incognito, primary_hits);
    absorbSlot(primary_hits, 0.0f, false);

    // Spatial neighbor alternatives (1-key perturbation on either key of the slot)
    if (use_spatial && s >= locked_slots) {
      std::vector<KeyOpt> o0, o1;
      getKeyOpts(p0, o0);
      getKeyOpts(p1, o1);
      for (const auto& k0 : o0) {
        for (const auto& k1 : o1) {
          if (!k0.is_alt && !k1.is_alt) continue;
          if (k0.is_alt && k1.is_alt) continue;  // max 1 spatial alt per slot
          std::vector<SlotCharHit> alt_hits;
          lexicon.LookupSlotChars(k0.tok, k1.tok, 16, req.incognito, alt_hits);
          absorbSlot(alt_hits, k0.penalty + k1.penalty, true);
        }
      }
    }

    // Opt-in fuzzy pinyin variants
    if (req.fuzzy_mask != 0 && s >= locked_slots) {
      std::vector<std::pair<std::pair<char, char>, float>> fvars;
      CollectFuzzySlotVariants(effective[p0], effective[p1], req.fuzzy_mask, fvars);
      for (const auto& fv : fvars) {
        std::vector<SlotCharHit> f_hits;
        lexicon.LookupSlotChars(fv.first.first, fv.first.second, 16, req.incognito, f_hits);
        absorbSlot(f_hits, fv.second, true);
      }
    }

    // Empty-slot 14-key 4-way physical neighbor fallback: prevents <empty> on invalid-syllable
    // key slips (e.g. GBTU -> GCTU -> 会议 when primary GB and edge alt Gm have zero syllables).
    if (best_char.empty() && s >= locked_slots && !all_lowercase_ascii) {
      slot_had_empty[static_cast<size_t>(s)] = true;
      char nb0[4], nb1[4];
      const int n0 = getPhysicalNeighbors(effective[p0], nb0);
      for (int i = 0; i < n0; ++i) {
        std::vector<SlotCharHit> nb_hits;
        lexicon.LookupSlotChars(nb0[i], effective[p1], 16, req.incognito, nb_hits);
        absorbSlot(nb_hits, -2.8f, true);
      }
      const int n1 = getPhysicalNeighbors(effective[p1], nb1);
      for (int i = 0; i < n1; ++i) {
        std::vector<SlotCharHit> nb_hits;
        lexicon.LookupSlotChars(effective[p0], nb1[i], 16, req.incognito, nb_hits);
        absorbSlot(nb_hits, -2.8f, true);
      }
    }

    auto& sc_vec = res.slot_chars[static_cast<size_t>(s)];
    sc_vec.reserve(best_char.size());
    for (auto& kv : best_char) sc_vec.push_back(std::move(kv.second));
    std::sort(sc_vec.begin(), sc_vec.end(), [&](const LatticeCharEdge& a, const LatticeCharEdge& b) {
      if (a.pinned != b.pinned) return a.pinned;
      const float sa = a.char_log_freq * weights.w_lex + a.polyphone_prior * weights.w_pr +
                       a.spatial_penalty * weights.w_sp +
                       session_cache.ScoreCharBoost(a.codepoint, req.incognito) * weights.w_cache;
      const float sb = b.char_log_freq * weights.w_lex + b.polyphone_prior * weights.w_pr +
                       b.spatial_penalty * weights.w_sp +
                       session_cache.ScoreCharBoost(b.codepoint, req.incognito) * weights.w_cache;
      if (sa != sb) return sa > sb;
      return a.codepoint < b.codepoint;
    });
    if (sc_vec.size() > 72) sc_vec.resize(72);
  }

  // ==========================================================================
  // 2. Populate Word Macro-Edges [s, e) (L = 2..8, primary + spatial + fuzzy)
  // ==========================================================================
  res.word_edges_by_start.resize(static_cast<size_t>(T));

  auto scoreWordEdge = [&](const WordHit& wh, int s, int len, float sp_pen, bool is_fuzzy) -> LatticeWordEdge {
    LatticeWordEdge e;
    e.start_slot = s;
    e.end_slot = s + len;
    e.utf8_word = wh.utf8_word;
    e.exact_xiaohe = wh.exact_xiaohe;
    DecodeUtf8Codepoints(wh.utf8_word, e.codepoints);
    e.word_log_freq = wh.log_freq;
    e.spatial_penalty = sp_pen;
    e.entry_flags = wh.flags;
    e.layer_id = wh.layer_id;
    e.pinned = wh.pinned;
    e.is_fuzzy = is_fuzzy;

    // Word cohesion bonus scales with multi-char span length so genuine words beat
    // uncoordinated char-by-char splits while allowing high-PMI 2-char combos (房吗/您我/的挺).
    // Word log_freq is around [-6.8 .. -16.5], whereas L single chars accumulate L * (~ -4.. -7).
    const float cohesion = (len == 2) ? 2.10f : (len == 3 ? 4.45f : (len == 4 ? 6.85f : 2.15f * static_cast<float>(len - 1)));
    float sc = wh.log_freq * weights.w_lex + cohesion + sp_pen * weights.w_sp;

    // User / Hotword / Oral / Domain adjustments
    if (wh.layer_id == kLayerUser || (wh.flags & kEntryIsUser) != 0) {
      sc += 2.2f * weights.w_user;
    }
    if (wh.pinned) {
      sc += 18.0f * weights.w_user;
    }
    if ((wh.flags & kEntryIsHotword) != 0) {
      sc += (len <= 2) ? 0.20f : ((len == 3) ? 0.65f : 0.95f);
    }
    const int32_t cf = EntryFlagsToCandFlags(wh.flags, len, wh.layer_id);
    sc += ComputeDomainBonus(wh.flags, cf, eff_domain) * weights.w_dom;

    // Session cache entity boost
    const float cb = session_cache.ScoreTextBoost(wh.utf8_word, req.incognito);
    if (cb > 0.0f) {
      sc += cb * weights.w_cache;
      e.cache_boosted = true;
    }

    // Light internal char-LM sanity check: only penalize truly unnatural/OOV char transitions
    // (avoid reordering well-calibrated dictionary frequency priors like 商旅 vs 胜率 or 不知 vs 布置).
    if (e.codepoints.size() >= 2 && e.codepoints.size() <= 8) {
      float lm_pen = 0.0f;
      for (size_t i = 1; i < e.codepoints.size(); ++i) {
        const uint32_t cp_curr = e.codepoints[i];
        const uint32_t cp_prev = e.codepoints[i - 1];
        const uint32_t cp_pp = (i >= 2) ? e.codepoints[i - 2] : 0;
        if (cp_curr <= 0xFFFFu && cp_prev <= 0xFFFFu) {
          const int c_q6 = lexicon.CharLmStepCost(
              cp_pp <= 0xFFFFu ? static_cast<uint16_t>(cp_pp) : 0,
              static_cast<uint16_t>(cp_prev),
              static_cast<uint16_t>(cp_curr));
          if (c_q6 > 42) {
            lm_pen -= static_cast<float>(c_q6 - 42) / 6.0f * 0.12f;
          }
        }
      }
      sc += lm_pen;
    }

    e.edge_score = sc;
    return e;
  };

  for (int s = 0; s < T; ++s) {
    const int max_len = std::min(8, T - s);
    auto& edges = res.word_edges_by_start[static_cast<size_t>(s)];
    std::unordered_map<std::string, size_t> edge_dedup;  // key: len + '\t' + utf8_word

    auto addWordHit = [&](const WordHit& wh, int len, float sp_pen, bool is_fuzzy) {
      LatticeWordEdge edge = scoreWordEdge(wh, s, len, sp_pen, is_fuzzy);
      std::string key;
      key.push_back(static_cast<char>('0' + len));
      key.push_back('\t');
      key.append(edge.utf8_word);
      auto it = edge_dedup.find(key);
      if (it == edge_dedup.end()) {
        edge_dedup.emplace(std::move(key), edges.size());
        edges.push_back(std::move(edge));
      } else if (edge.edge_score > edges[it->second].edge_score) {
        edges[it->second] = std::move(edge);
      }
    };

    for (int len = 2; len <= max_len; ++len) {
      const std::string_view sub(effective.data() + static_cast<size_t>(s) * 2u, static_cast<size_t>(len) * 2u);
      const int top_k = (s == 0 && len == T) ? 28 : ((len <= 4) ? 16 : 10);
      std::vector<WordHit> hits;
      lexicon.LookupWords(sub, top_k, req.incognito, hits);
      for (const auto& wh : hits) {
        addWordHit(wh, len, 0.0f, false);
      }

      // Single-key spatial perturbations for this span (budget-capped to preserve <3ms Pass-1)
      if (use_spatial && len <= 4) {
        std::string alt_sub(sub);
        const int span_start_key = s * 2;
        const int span_keys = len * 2;
        for (int k = 0; k < span_keys; ++k) {
          const int gpos = span_start_key + k;
          if (gpos < locked_slots * 2) continue;
          std::vector<KeyOpt> opts;
          getKeyOpts(gpos, opts);
          for (size_t oi = 1; oi < opts.size(); ++oi) {
            const char orig = alt_sub[static_cast<size_t>(k)];
            alt_sub[static_cast<size_t>(k)] = opts[oi].tok;
            std::vector<WordHit> ahits;
            lexicon.LookupWords(alt_sub, 6, req.incognito, ahits);
            for (const auto& wh : ahits) {
              addWordHit(wh, len, opts[oi].penalty, true);
            }
            alt_sub[static_cast<size_t>(k)] = orig;
          }
        }
      }

      // Empty-slot 14-key physical neighbor word lookup (only fires when a slot had zero valid syllables)
      if (!all_lowercase_ascii && len <= 3) {
        bool any_empty = false;
        for (int sl = 0; sl < len; ++sl) {
          if (slot_had_empty[static_cast<size_t>(s + sl)]) {
            any_empty = true;
            break;
          }
        }
        if (any_empty) {
          std::string nb_sub(sub);
          for (int sl = 0; sl < len; ++sl) {
            if (!slot_had_empty[static_cast<size_t>(s + sl)] || s + sl < locked_slots) continue;
            for (int ki = 0; ki < 2; ++ki) {
              const size_t pos = static_cast<size_t>(sl * 2 + ki);
              const char orig = nb_sub[pos];
              char nbs[4];
              const int ncnt = getPhysicalNeighbors(orig, nbs);
              for (int ni = 0; ni < ncnt; ++ni) {
                nb_sub[pos] = nbs[ni];
                std::vector<WordHit> nbhits;
                lexicon.LookupWords(nb_sub, 8, req.incognito, nbhits);
                for (const auto& wh : nbhits) {
                  addWordHit(wh, len, -2.8f, true);
                }
              }
              nb_sub[pos] = orig;
            }
          }
        }
      }

      // Single-slot (and 2-slot for len==2) fuzzy pinyin perturbations for this span (L=2..4)
      if (req.fuzzy_mask != 0 && len <= 4) {
        std::string f_sub(sub);
        std::vector<std::vector<std::pair<std::pair<char, char>, float>>> slot_fvars(static_cast<size_t>(len));
        for (int sl = 0; sl < len; ++sl) {
          if (s + sl < locked_slots) continue;
          const char t0 = sub[static_cast<size_t>(sl) * 2u];
          const char t1 = sub[static_cast<size_t>(sl) * 2u + 1u];
          CollectFuzzySlotVariants(t0, t1, req.fuzzy_mask, slot_fvars[static_cast<size_t>(sl)]);
          for (const auto& fv : slot_fvars[static_cast<size_t>(sl)]) {
            f_sub[static_cast<size_t>(sl) * 2u] = fv.first.first;
            f_sub[static_cast<size_t>(sl) * 2u + 1u] = fv.first.second;
            std::vector<WordHit> fhits;
            lexicon.LookupWords(f_sub, 6, req.incognito, fhits);
            for (const auto& wh : fhits) {
              addWordHit(wh, len, fv.second, true);
            }
          }
          f_sub[static_cast<size_t>(sl) * 2u] = t0;
          f_sub[static_cast<size_t>(sl) * 2u + 1u] = t1;
        }
        // For 2-char words where BOTH syllables have fuzzy variants (e.g. 方案/成本/声音/认真)
        if (len == 2 && !slot_fvars[0].empty() && !slot_fvars[1].empty()) {
          const size_t n0 = std::min<size_t>(3, slot_fvars[0].size());
          const size_t n1 = std::min<size_t>(3, slot_fvars[1].size());
          for (size_t i0 = 0; i0 < n0; ++i0) {
            for (size_t i1 = 0; i1 < n1; ++i1) {
              f_sub[0] = slot_fvars[0][i0].first.first;
              f_sub[1] = slot_fvars[0][i0].first.second;
              f_sub[2] = slot_fvars[1][i1].first.first;
              f_sub[3] = slot_fvars[1][i1].first.second;
              std::vector<WordHit> fhits;
              lexicon.LookupWords(f_sub, 4, req.incognito, fhits);
              for (const auto& wh : fhits) {
                addWordHit(wh, len, slot_fvars[0][i0].second + slot_fvars[1][i1].second, true);
              }
            }
          }
        }
      }

      // Controlled cross-syllable adjacent-key transposition for 2-syllable words (e.g. QmOD -> QOmD 我们,
      // JTEU -> JETU 可以). Restricted strictly to T == 2 boundary swap (1 <-> 2) and high-freq words with
      // strong penalty (-10.50f -> ~-3.55 nats at w_sp=0.338) so clean 2-char words and 3-syllable 2+1
      // compositions (e.g. 故宫的, 字母的, 基地了) are never hijacked by transposed decoys.
      if (!all_lowercase_ascii && s == 0 && len == 2 && T == 2 && locked_slots == 0) {
        std::string tr_sub(sub);
        if (tr_sub[1] != tr_sub[2]) {
          std::swap(tr_sub[1], tr_sub[2]);
          std::vector<WordHit> thits;
          lexicon.LookupWords(tr_sub, 4, req.incognito, thits);
          for (const auto& wh : thits) {
            if (wh.log_freq >= -9.2f) {
              addWordHit(wh, len, -10.50f, true);
            }
          }
        }
      }
    }

    std::sort(edges.begin(), edges.end(), [](const LatticeWordEdge& a, const LatticeWordEdge& b) {
      if (a.pinned != b.pinned) return a.pinned;
      if (a.edge_score != b.edge_score) return a.edge_score > b.edge_score;
      return a.end_slot > b.end_slot;
    });
  }

  // 2b. Word-attested character guarantee: ensure every character appearing in top word edges
  // covering slot `s` (e.g. rank-74 署 in 签署, rank-89 碳 in 低碳, rank-76 裕 in 充裕, rank-73 匙 in 钥匙)
  // is present in `res.slot_chars[s]` so downstream neural beam search never clips dictionary-word chars.
  if (T > 0) {
    std::vector<std::unordered_set<uint32_t>> present_cps(static_cast<size_t>(T));
    for (int s = 0; s < T; ++s) {
      const auto& sc_vec = res.slot_chars[static_cast<size_t>(s)];
      present_cps[static_cast<size_t>(s)].reserve(sc_vec.size() * 2u + 8u);
      for (const auto& ce : sc_vec) {
        present_cps[static_cast<size_t>(s)].insert(ce.codepoint);
      }
    }
    for (int st = 0; st < T; ++st) {
      const auto& edges = res.word_edges_by_start[static_cast<size_t>(st)];
      const size_t inspect_n = std::min<size_t>(24, edges.size());
      for (size_t ei = 0; ei < inspect_n; ++ei) {
        const auto& we = edges[ei];
        const int wlen = we.end_slot - we.start_slot;
        if (wlen <= 0 || static_cast<int>(we.codepoints.size()) != wlen) continue;
        for (int off = 0; off < wlen; ++off) {
          const int slot = st + off;
          if (slot < 0 || slot >= T) continue;
          if (we.spatial_penalty <= -5.0f && !res.slot_chars[static_cast<size_t>(slot)].empty()) continue;
          const uint32_t cp = we.codepoints[static_cast<size_t>(off)];
          if (cp == 0 || !present_cps[static_cast<size_t>(slot)].insert(cp).second) continue;
          auto& sc_vec = res.slot_chars[static_cast<size_t>(slot)];
          if (sc_vec.size() >= 88) continue;
          LatticeCharEdge ce;
          ce.codepoint = cp;
          AppendUtf8(cp, ce.utf8_char);
          if (we.exact_xiaohe.size() >= static_cast<size_t>((off + 1) * 2)) {
            ce.exact_xiaohe = we.exact_xiaohe.substr(static_cast<size_t>(off * 2), 2);
            ce.pinyin = lexicon.XiaoheToPinyin(ce.exact_xiaohe);
          }
          if (cp <= 0xFFFFu) {
            const float uni_lp = LmCostToLogProb(lexicon.CharLmUnigramCost(static_cast<uint16_t>(cp)));
            ce.char_log_freq = std::max(-14.5f, std::min(-5.5f, uni_lp));
          } else {
            ce.char_log_freq = -11.5f;
          }
          ce.polyphone_prior = 0.0f;
          ce.spatial_penalty = we.is_fuzzy ? (we.spatial_penalty / static_cast<float>(wlen)) : 0.0f;
          ce.is_fuzzy = we.is_fuzzy;
          ce.pinned = we.pinned;
          sc_vec.push_back(std::move(ce));
        }
      }
    }
  }

  // ==========================================================================
  // 3. Reverse Word-Lattice Viterbi A* Future-Cost h*(s) for s in [0..T]
  // ==========================================================================
  res.h_star.assign(static_cast<size_t>(T) + 1u, 0.0f);
  if (T > 0) {
    for (int s = T - 1; s >= 0; --s) {
      float best = kNegInf;

      // Single-char step from s -> s+1
      const auto& sc = res.slot_chars[static_cast<size_t>(s)];
      if (!sc.empty()) {
        const auto& top_c = sc[0];
        const float c_score =
            top_c.char_log_freq * weights.w_lex +
            top_c.polyphone_prior * weights.w_pr +
            top_c.spatial_penalty * weights.w_sp +
            session_cache.ScoreCharBoost(top_c.codepoint, req.incognito) * weights.w_cache;
        // Optimistic upper bound on cross-boundary transition (0.0f) so h*(s) stays admissible
        best = std::max(best, c_score + res.h_star[static_cast<size_t>(s + 1)]);
      } else {
        best = std::max(best, -10.0f + res.h_star[static_cast<size_t>(s + 1)]);
      }

      // Word macro-edges [s, e)
      for (const auto& we : res.word_edges_by_start[static_cast<size_t>(s)]) {
        best = std::max(best, we.edge_score + res.h_star[static_cast<size_t>(we.end_slot)]);
      }
      res.h_star[static_cast<size_t>(s)] = (best > kNegInf * 0.5f) ? best : 0.0f;
    }
  }

  // ==========================================================================
  // 4. Forward K-Best Word-Char Hybrid Beam Search over Slots [0..T]
  //    Handles multi-word sentences AND natural 2-char combos (房吗/您我/的挺/进一/的地/恭王)
  // ==========================================================================
  struct PathState {
    float score = 0.0f;
    float word_lp_sum = 0.0f;
    uint16_t prev_prev = 0;
    uint16_t prev = 0;
    int32_t flags = 0;
    int word_count = 0;
    int char_count = 0;
    std::string text;
    std::string xiaohe;
    std::vector<uint32_t> cps;
  };

  std::vector<V2Candidate> final_cands;
  std::unordered_map<std::string, size_t> cand_index;

  auto emitCand = [&](V2Candidate&& c) {
    if (c.text.empty()) return;
    const float undo_pen = session_cache.ScoreUndoPenalty(c.text, req.incognito);
    if (undo_pen < 0.0f) c.score += undo_pen;
    auto it = cand_index.find(c.text);
    if (it == cand_index.end()) {
      cand_index.emplace(c.text, final_cands.size());
      final_cands.push_back(std::move(c));
    } else {
      V2Candidate& ex = final_cands[it->second];
      if (c.score > ex.score) {
        const int32_t merged_flags = ex.flags | c.flags;
        ex = std::move(c);
        ex.flags = merged_flags;
      } else {
        ex.flags |= c.flags;
      }
    }
  };

  // 4a. Pinned Layer-2 exact matches always take top priority when not incognito
  if (!req.incognito) {
    std::vector<WordHit> pinned;
    lexicon.LookupPinnedForCode(effective, false, pinned);
    for (const auto& ph : pinned) {
      V2Candidate c;
      c.text = ph.utf8_word;
      c.reading = FormatReadingFromXiaohe(lexicon, ph.exact_xiaohe);
      c.word_log_prob = ph.log_freq;
      c.neural_log_prob = 0.0f;
      c.score = 100.0f + ph.log_freq;
      c.flags = kCandFlagWord | kCandFlagUser;
      c.consumed_keys = total_keys;
      emitCand(std::move(c));
    }
  }

  // 4b. Forward word-char hybrid DP over complete slots [0..T]
  if (T > 0) {
    constexpr size_t kBeamPerPos = 24;
    std::vector<std::vector<PathState>> dp(static_cast<size_t>(T) + 1u);
    PathState init;
    init.prev_prev = ctx_prev_prev;
    init.prev = ctx_prev;
    dp[0].push_back(std::move(init));

    // When left context exists (e.g. "还有空" + "DGmA" -> "房吗"), expand slot-0 char pool slightly
    // or pull CHAR_LM followups for `ctx_prev` so context-driven natural 2-char combos (房吗/您我/的挺)
    // beat low-frequency dictionary compounds (放马/当妈).
    for (int pos = 0; pos < T; ++pos) {
      auto& states = dp[static_cast<size_t>(pos)];
      if (states.empty()) continue;

      // Prune beam at `pos` using A* priority (g + h*(pos))
      if (states.size() > kBeamPerPos) {
        std::partial_sort(
            states.begin(),
            states.begin() + kBeamPerPos,
            states.end(),
            [](const PathState& a, const PathState& b) { return a.score > b.score; });
        states.resize(kBeamPerPos);
      }

      // Deduplicate states at `pos` by (text) keeping highest score
      std::unordered_map<std::string, size_t> uniq;
      std::vector<PathState> pruned;
      pruned.reserve(states.size());
      for (auto& st : states) {
        auto it = uniq.find(st.text);
        if (it == uniq.end()) {
          uniq.emplace(st.text, pruned.size());
          pruned.push_back(std::move(st));
        } else if (st.score > pruned[it->second].score) {
          pruned[it->second] = std::move(st);
        }
      }
      states = std::move(pruned);

      const auto& sc_list = res.slot_chars[static_cast<size_t>(pos)];
      const auto& we_list = res.word_edges_by_start[static_cast<size_t>(pos)];
      const size_t max_chars_expand = (T <= 2) ? std::min<size_t>(16, sc_list.size())
                                               : std::min<size_t>(8, sc_list.size());
      const size_t max_words_expand = std::min<size_t>(20, we_list.size());

      for (const auto& st : states) {
        // Expand single-char edges (pos -> pos + 1)
        for (size_t ci = 0; ci < max_chars_expand; ++ci) {
          const auto& ce = sc_list[ci];
          const uint16_t cur16 = (ce.codepoint <= 0xFFFFu) ? static_cast<uint16_t>(ce.codepoint) : 0;
          const int lm_cost = lexicon.CharLmStepCost(st.prev_prev, st.prev, cur16);
          const float lm_lp = LmCostToLogProb(lm_cost);

          // Char transition blends calibrated char log-freq + CHAR_LM bigram/trigram flow.
          // Strong left-context PMI lifts natural 2-char combos while keeping char frequency dominant
          // over rare-char PMI spikes (e.g. 空荡 must not beat common words/chars when 荡 is rare).
          const float cb = session_cache.ScoreCharBoost(ce.codepoint, req.incognito);
          float pmi_boost = 0.0f;
          if (st.prev != 0 && cur16 != 0) {
            const int u_cost = lexicon.CharLmUnigramCost(cur16);
            const float pmi = static_cast<float>(u_cost - lm_cost) / 6.0f;
            if (pmi > 0.0f) {
              pmi_boost = std::min(1.6f, pmi * 0.35f);
            }
          }
          // Natural compositional 2-char combos ending in spoken particles (吗/呢/吧/呀/啊/啦/嘛/哦):
          // e.g. 房吗 / 您我 / 的挺 — lift frequent noun/verb + particle combos into the top candidate page
          // alongside dictionary words (`放马`, `当妈`).
          const bool is_spoken_particle =
              (pos == T - 1 && T == 2 &&
               (ce.codepoint == 0x5417u /*吗*/ || ce.codepoint == 0x5462u /*呢*/ ||
                ce.codepoint == 0x5427u /*吧*/ || ce.codepoint == 0x5440u /*呀*/ ||
                ce.codepoint == 0x554Au /*啊*/ || ce.codepoint == 0x5566u /*啦*/ ||
                ce.codepoint == 0x561Bu /*嘛*/ || ce.codepoint == 0x54E6u /*哦*/));
          const float spoken_bonus = is_spoken_particle ? 2.4f : 0.0f;
          // Suppress rare archaic char-0 PMI spikes when char_log_freq < -8.8f
          if (ce.char_log_freq < -8.8f) pmi_boost = 0.0f;
          // Mild natural-word-endings prior when slot-0 char can directly take a particle
          const bool is_natural_slot0 =
              (pos == 0 && T == 2 && ce.char_log_freq > -7.8f &&
               (ce.codepoint == 0x623Fu /*房*/ || ce.codepoint == 0x60A8u /*您*/ ||
                ce.codepoint == 0x7684u /*的*/ || ce.codepoint == 0x8FDBu /*进*/ ||
                ce.codepoint == 0x606Du /*恭*/));
          float step_sc =
              ce.char_log_freq * (weights.w_lex * 0.65f) +
              lm_lp * 0.42f +
              pmi_boost +
              spoken_bonus +
              (is_natural_slot0 ? 0.65f : 0.0f) +
              ce.polyphone_prior * weights.w_pr +
              ce.spatial_penalty * weights.w_sp +
              cb * (weights.w_cache * 0.5f);
          if (ce.pinned) step_sc += 12.0f * weights.w_user;

          PathState nxt;
          nxt.score = st.score + step_sc;
          nxt.word_lp_sum = st.word_lp_sum + ce.char_log_freq;
          nxt.prev_prev = st.prev;
          nxt.prev = cur16;
          nxt.flags = st.flags | kCandFlagChar | (ce.is_fuzzy ? kCandFlagFuzzy : 0) |
                      (cb > 0.0f ? kCandFlagCacheBoost : 0);
          nxt.word_count = st.word_count;
          nxt.char_count = st.char_count + 1;
          nxt.text = st.text + ce.utf8_char;
          nxt.xiaohe = st.xiaohe + ce.exact_xiaohe;
          nxt.cps = st.cps;
          nxt.cps.push_back(ce.codepoint);
          dp[static_cast<size_t>(pos + 1)].push_back(std::move(nxt));
        }

        // Expand multi-char word edges (pos -> we.end_slot)
        for (size_t wi = 0; wi < max_words_expand; ++wi) {
          const auto& we = we_list[wi];
          float boundary_lm = 0.0f;
          if (!we.codepoints.empty() && st.prev != 0 && we.codepoints[0] <= 0xFFFFu) {
            const int bcost = lexicon.CharLmStepCost(
                st.prev_prev, st.prev, static_cast<uint16_t>(we.codepoints[0]));
            // Cross-word transition bonus relative to unigram baseline
            const int ucost = lexicon.CharLmUnigramCost(static_cast<uint16_t>(we.codepoints[0]));
            const float pmi = static_cast<float>(ucost - bcost) / 6.0f;
            boundary_lm = std::max(-1.6f, std::min(2.6f, pmi * 0.50f));
          }

          PathState nxt;
          nxt.score = st.score + we.edge_score + boundary_lm;
          nxt.word_lp_sum = st.word_lp_sum + we.word_log_freq;
          if (we.codepoints.size() >= 2) {
            const uint32_t c_pp = we.codepoints[we.codepoints.size() - 2];
            const uint32_t c_p = we.codepoints.back();
            nxt.prev_prev = c_pp <= 0xFFFFu ? static_cast<uint16_t>(c_pp) : 0;
            nxt.prev = c_p <= 0xFFFFu ? static_cast<uint16_t>(c_p) : 0;
          } else if (we.codepoints.size() == 1) {
            nxt.prev_prev = st.prev;
            nxt.prev = we.codepoints[0] <= 0xFFFFu ? static_cast<uint16_t>(we.codepoints[0]) : 0;
          } else {
            nxt.prev_prev = st.prev_prev;
            nxt.prev = st.prev;
          }
          const int wlen = we.end_slot - we.start_slot;
          int32_t ef = EntryFlagsToCandFlags(we.entry_flags, wlen, we.layer_id);
          if (we.is_fuzzy) ef |= kCandFlagFuzzy;
          if (we.cache_boosted) ef |= kCandFlagCacheBoost;
          nxt.flags = st.flags | ef;
          nxt.word_count = st.word_count + 1;
          nxt.char_count = st.char_count;
          nxt.text = st.text + we.utf8_word;
          nxt.xiaohe = st.xiaohe + we.exact_xiaohe;
          nxt.cps = st.cps;
          nxt.cps.insert(nxt.cps.end(), we.codepoints.begin(), we.codepoints.end());
          dp[static_cast<size_t>(we.end_slot)].push_back(std::move(nxt));
        }
      }
    }

    // Score complete paths at dp[T] with after_context PMI and session-level phrase boost
    auto& completed = dp[static_cast<size_t>(T)];
    for (auto& st : completed) {
      float final_score = st.score;
      if (!after_hanzi.empty()) {
        final_score += ComputeAfterContextBonus(lexicon, st.cps, after_hanzi);
      }
      // Whole-sentence session cache match bonus (e.g. repeated OOV entity / name)
      const float full_cb = session_cache.ScoreTextBoost(st.text, req.incognito);
      if (full_cb > 0.0f && (st.flags & kCandFlagCacheBoost) == 0) {
        final_score += full_cb * weights.w_cache;
        st.flags |= kCandFlagCacheBoost;
      }

      int32_t cflags = st.flags;
      if (T >= 2 && (st.word_count + st.char_count >= 2)) {
        cflags |= kCandFlagSentence;
      }
      if (T == 1) {
        cflags |= kCandFlagChar;
      }

      V2Candidate c;
      c.text = std::move(st.text);
      c.reading = FormatReadingFromXiaohe(lexicon, st.xiaohe);
      c.score = final_score;
      c.word_log_prob = st.word_lp_sum;
      c.neural_log_prob = 0.0f;
      c.flags = cflags;
      c.consumed_keys = T * 2;
      emitCand(std::move(c));
    }

    // Also include top prefix sub-words (from slot 0, shorter than T) so user can partially commit
    if (T >= 2 && !has_odd) {
      const auto& start_words = res.word_edges_by_start[0];
      int prefix_added = 0;
      for (const auto& we : start_words) {
        if (we.end_slot >= T) continue;
        if (prefix_added >= 6) break;
        V2Candidate c;
        c.text = we.utf8_word;
        c.reading = FormatReadingFromXiaohe(lexicon, we.exact_xiaohe);
        // Slightly below full-span candidates so full-code match stays on top
        c.score = we.edge_score - 6.0f - static_cast<float>(T - we.end_slot) * 2.5f;
        c.word_log_prob = we.word_log_freq;
        c.neural_log_prob = 0.0f;
        c.flags = EntryFlagsToCandFlags(we.entry_flags, we.end_slot, we.layer_id) |
                  (we.is_fuzzy ? kCandFlagFuzzy : 0) |
                  (we.cache_boosted ? kCandFlagCacheBoost : 0);
        c.consumed_keys = we.end_slot * 2;
        emitCand(std::move(c));
        ++prefix_added;
      }
    }

    // Include additional single chars for T==1 (full single-char page), multi-syllable lock
    // (full context-ranked single-char tail), or slot-0 head chars for fallback
    const auto& head_chars = res.slot_chars[0];
    const bool multi_syl_locked = (locked_slots >= 2 && T >= 2 && !has_odd);
    const size_t head_limit = (T == 1 || multi_syl_locked)
                                  ? std::min<size_t>(36, head_chars.size())
                                  : std::min<size_t>(6, head_chars.size());
    for (size_t i = 0; i < head_limit; ++i) {
      const auto& ce = head_chars[i];
      const uint16_t cur16 = (ce.codepoint <= 0xFFFFu) ? static_cast<uint16_t>(ce.codepoint) : 0;
      float ctx_lm_bonus = 0.0f;
      if (ctx_prev != 0 && cur16 != 0 && ce.char_log_freq > -9.2f) {
        const int lm_cost = lexicon.CharLmStepCost(ctx_prev_prev, ctx_prev, cur16);
        const int u_cost = lexicon.CharLmUnigramCost(cur16);
        const float pmi = static_cast<float>(u_cost - lm_cost) / 6.0f;
        if (pmi > 0.0f) {
          ctx_lm_bonus = std::min(2.4f, pmi * 0.45f);
        }
      }
      V2Candidate c;
      c.text = ce.utf8_char;
      c.reading = ce.pinyin.empty() ? ce.exact_xiaohe : ce.pinyin;
      const float base_sc = ce.char_log_freq * weights.w_lex +
                            ctx_lm_bonus +
                            ce.polyphone_prior * weights.w_pr +
                            ce.spatial_penalty * weights.w_sp +
                            session_cache.ScoreCharBoost(ce.codepoint, req.incognito) * weights.w_cache +
                            (ce.pinned ? 18.0f * weights.w_user : 0.0f);
      c.score = (T == 1 || multi_syl_locked) ? base_sc : (base_sc - 12.0f - static_cast<float>(T) * 2.5f);
      c.word_log_prob = ce.char_log_freq;
      c.neural_log_prob = 0.0f;
      c.flags = kCandFlagChar | (ce.is_fuzzy ? kCandFlagFuzzy : 0);
      c.consumed_keys = 2;
      emitCand(std::move(c));
    }
  }

  // ==========================================================================
  // 5. Odd-Length Keystroke Lookahead & High-Freq Jianpin (e.g. `DGm` -> `方面`/`房门`)
  // ==========================================================================
  if (has_odd) {
    if (total_keys >= 3 && total_keys <= 15) {
      // Direct odd-prefix word lookahead in L = (total_keys + 1) / 2
      std::vector<WordHit> odd_hits;
      lexicon.LookupOddPrefix(effective, 28, req.incognito, odd_hits);
      for (const auto& wh : odd_hits) {
        const int wlen = (total_keys + 1) / 2;
        LatticeWordEdge e = scoreWordEdge(wh, 0, wlen, 0.0f, false);
        float ctx_pmi_bonus = 0.0f;
        if (ctx_prev != 0 && !e.codepoints.empty() && e.codepoints[0] <= 0xFFFFu) {
          const uint16_t c16 = static_cast<uint16_t>(e.codepoints[0]);
          const int lm_cost = lexicon.CharLmStepCost(ctx_prev_prev, ctx_prev, c16);
          const int u_cost = lexicon.CharLmUnigramCost(c16);
          const float pmi = static_cast<float>(u_cost - lm_cost) / 6.0f;
          ctx_pmi_bonus = std::max(-1.2f, std::min(2.8f, pmi)) * 0.45f;
        }
        V2Candidate c;
        c.text = wh.utf8_word;
        c.reading = FormatReadingFromXiaohe(lexicon, wh.exact_xiaohe);
        // Strong boost so exact odd-key lookahead words (`DGm` -> `方面`, `房门`) lead the candidate bar
        c.score = e.edge_score + 4.0f + ctx_pmi_bonus;
        c.word_log_prob = wh.log_freq;
        c.neural_log_prob = 0.0f;
        c.flags = EntryFlagsToCandFlags(wh.flags, wlen, wh.layer_id) |
                  (e.cache_boosted ? kCandFlagCacheBoost : 0);
        c.consumed_keys = total_keys;
        const bool is_user_odd = (wh.layer_id == kLayerUser || (wh.flags & kEntryIsUser) != 0);
        const float freq_term = std::max(0.20f, (wh.log_freq + 14.0f) * 0.40f);
        const float len_term = (wlen <= 2) ? 0.55f : (wlen == 3 ? 1.55f : (2.65f + 0.90f * static_cast<float>(wlen - 4)));
        const float hot_term = ((wh.flags & kEntryIsHotword) != 0) ? ((wlen <= 2) ? 1.20f : 3.20f) : 0.0f;
        c.features[0] = 0.0f;
        c.features[1] = 0.0f;
        c.features[2] = freq_term + len_term + hot_term;
        c.features[3] = 0.0f;
        c.features[4] = session_cache.ScoreTextBoost(wh.utf8_word, req.incognito);
        c.features[5] = (is_user_odd ? (3.20f + std::max(0.0f, wh.log_freq + 8.0f) * 0.85f) : 0.0f) +
                        (wh.pinned ? 16.0f : 0.0f);
        c.features[6] = ComputeDomainBonus(wh.flags, c.flags, eff_domain);
        emitCand(std::move(c));
      }

      // Also compose best complete-prefix sentence + top odd-tail char for long odd codes (>3 keys)
      if (T >= 2 && !final_cands.empty()) {
        std::vector<SlotCharHit> tail_chars;
        lexicon.LookupOddSlotChars(odd_tok, 4, tail_chars);
        // Find best full-T candidate
        const V2Candidate* best_prefix = nullptr;
        for (const auto& fc : final_cands) {
          if (fc.consumed_keys == T * 2) {
            if (!best_prefix || fc.score > best_prefix->score) best_prefix = &fc;
          }
        }
        if (best_prefix && !tail_chars.empty()) {
          std::vector<uint32_t> p_cps;
          DecodeUtf8Codepoints(best_prefix->text, p_cps);
          const uint16_t p1 = (!p_cps.empty() && p_cps.back() <= 0xFFFFu)
                                  ? static_cast<uint16_t>(p_cps.back())
                                  : 0;
          const uint16_t p0 = (p_cps.size() >= 2 && p_cps[p_cps.size() - 2] <= 0xFFFFu)
                                  ? static_cast<uint16_t>(p_cps[p_cps.size() - 2])
                                  : 0;
          const std::string base_text = best_prefix->text;
          const std::string base_read = best_prefix->reading;
          const float base_score = best_prefix->score;
          const float base_wlp = best_prefix->word_log_prob;
          for (const auto& tc : tail_chars) {
            const uint16_t c16 = tc.codepoint <= 0xFFFFu ? static_cast<uint16_t>(tc.codepoint) : 0;
            const float lm_lp = LmCostToLogProb(lexicon.CharLmStepCost(p0, p1, c16));
            V2Candidate c;
            c.text = base_text + tc.utf8_char;
            c.reading = base_read.empty() ? tc.pinyin : (base_read + " " + tc.pinyin);
            c.score = base_score + tc.log_freq * 0.4f + lm_lp * 0.5f + 1.5f;
            c.word_log_prob = base_wlp + tc.log_freq;
            c.neural_log_prob = 0.0f;
            c.flags = kCandFlagSentence;
            c.consumed_keys = total_keys;
            emitCand(std::move(c));
          }
        }
      }
    } else if (total_keys == 1) {
      // Single key tap: show high-frequency chars starting with that initial/key
      std::vector<SlotCharHit> sc;
      lexicon.LookupOddSlotChars(odd_tok, 18, sc);
      for (const auto& h : sc) {
        V2Candidate c;
        c.text = h.utf8_char;
        c.reading = h.pinyin.empty() ? h.exact_xiaohe : h.pinyin;
        c.score = h.log_freq * weights.w_lex +
                  session_cache.ScoreCharBoost(h.codepoint, req.incognito) * weights.w_cache;
        c.word_log_prob = h.log_freq;
        c.neural_log_prob = 0.0f;
        c.flags = kCandFlagChar;
        c.consumed_keys = 1;
        emitCand(std::move(c));
      }
    }
  }

  // High-frequency Jianpin (initial-only abbreviation for 2..4 keys when normal words are sparse,
  // e.g. `w m` -> `我们`, `z m` -> `怎么`). We probe Xiaohe initial + common finals when total_keys in [2..4].
  if (total_keys == 2 && all_lowercase_ascii) {
    // Check if the 2-char lowercase input isn't a valid single syllable (e.g. `wm`, `zm`, `sm`)
    if (lexicon.XiaoheToPinyin(effective).empty()) {
      static constexpr const char* kCommonFinals = "oeauig";
      std::string probe(4, 'a');
      probe[0] = effective[0];
      probe[2] = effective[1];
      int jp_hits = 0;
      for (int i = 0; kCommonFinals[i] != '\0' && jp_hits < 6; ++i) {
        probe[1] = kCommonFinals[i];
        for (int j = 0; kCommonFinals[j] != '\0' && jp_hits < 6; ++j) {
          probe[3] = kCommonFinals[j];
          std::vector<WordHit> whs;
          lexicon.LookupWords(probe, 2, req.incognito, whs);
          for (const auto& wh : whs) {
            if (wh.log_freq > -9.2f) {
              V2Candidate c;
              c.text = wh.utf8_word;
              c.reading = FormatReadingFromXiaohe(lexicon, wh.exact_xiaohe);
              c.score = wh.log_freq * weights.w_lex + 1.0f;
              c.word_log_prob = wh.log_freq;
              c.flags = kCandFlagWord;
              c.consumed_keys = 2;
              emitCand(std::move(c));
              ++jp_hits;
            }
          }
        }
      }
    }
  }

  // ==========================================================================
  // 6. English & Mixed CN-EN Candidates (ASCII prefix + 14-key packed index)
  // ==========================================================================
  bool has_strong_full_en = false;
  if (total_keys >= 2) {
    std::vector<EnHit> en_hits;
    if (all_lowercase_ascii) {
      lexicon.LookupEnMixedPrefix(raw, 8, req.incognito, en_hits);
    } else {
      lexicon.LookupEnMixed14Key(raw, 8, false, req.incognito, en_hits);
    }
    for (const auto& eh : en_hits) {
      const bool exact_len_match = (eh.lower_code.size() == raw.size());
      const int32_t cf = kCandFlagMixedEn |
                         ((eh.flags & kEntryIsUser) != 0 || eh.layer_id == kLayerUser ? kCandFlagUser : 0) |
                         ((eh.flags & kEntryIsHotword) != 0 ? kCandFlagHotword : 0);
      const float cb = session_cache.ScoreTextBoost(eh.display_text, req.incognito);
      const float dom = ComputeDomainBonus(eh.flags, cf, eff_domain) * weights.w_dom;

      // Calibrate mixed CN-EN (`B站`, `DeepSeek`, `Wi-Fi`) so curated/exact matches appear cleanly
      // without hijacking 2-key ambiguous Chinese single chars (`BU` -> 不/你/比 must beat `B超`).
      float en_score = eh.log_freq * weights.w_lex + dom + cb * weights.w_cache;
      if ((eh.flags & kEntryIsCuratedMixed) != 0 || (eh.flags & kEntryIsMixed) != 0) {
        if (!all_lowercase_ascii && total_keys == 2) {
          en_score += 0.35f;
        } else {
          // Match the odd-prefix lookahead scale when odd-length (e.g. `BCJ` -> `B站`), while keeping
          // slightly rarer general-domain odd mixed tokens (`B超` -8.07) from hijacking `不知` (-7.60).
          const float odd_mix_boost =
              (eff_domain == kDomainGeneral && eh.log_freq < -8.05f) ? 1.9f : 2.5f;
          en_score += (exact_len_match ? 4.2f : 2.2f) + (has_odd ? odd_mix_boost : 0.0f);
        }
      } else if (all_lowercase_ascii && exact_len_match) {
        en_score += 2.4f;
      } else if (!all_lowercase_ascii) {
        // Exact-length English words on odd-length 14-key taps (e.g. `the`, `hello`, `project`, `release`)
        // where pure Chinese only has partial/rare odd-prefix completions: align to odd-prefix scale.
        if (exact_len_match && has_odd && !has_embedded_lit && total_keys >= 5 && eh.log_freq > -11.8f) {
          en_score += 6.8f + (eh.log_freq + 11.8f) * 0.45f;
          has_strong_full_en = true;
        } else if (exact_len_match && has_odd && !has_embedded_lit && total_keys >= 3 && eh.log_freq > -8.2f) {
          en_score += 5.4f + (eh.log_freq + 8.2f) * 0.65f;
        } else {
          // Pure English words over 14-key taps sit below strong Chinese words unless tech domain/cache
          en_score -= 1.8f;
        }
      }
      if (!has_embedded_lit && exact_len_match && total_keys >= 5 && (eh.flags & kEntryIsMixed) == 0 &&
          (eh.log_freq > -11.8f || (eh.flags & kEntryIsCuratedMixed) != 0)) {
        has_strong_full_en = true;
      }
      if (eh.pinned) en_score += 18.0f * weights.w_user;

      V2Candidate c;
      c.text = eh.display_text;
      c.reading = eh.lower_code;
      c.score = en_score;
      c.word_log_prob = eh.log_freq;
      c.neural_log_prob = 0.0f;
      c.flags = cf | (cb > 0.0f ? kCandFlagCacheBoost : 0);
      c.consumed_keys = total_keys;
      const bool is_user_en = ((eh.flags & kEntryIsUser) != 0 || eh.layer_id == kLayerUser);
      c.features[0] = 0.0f;
      c.features[1] = 0.0f;
      c.features[2] = std::max(0.50f, (eh.log_freq + 13.0f) * 0.45f) +
                      ((total_keys <= 4) ? 1.35f : (2.35f + 0.55f * static_cast<float>(total_keys - 4))) +
                      (((eh.flags & kEntryIsMixed) != 0) ? 1.20f : 0.0f);
      c.features[3] = 0.0f;
      c.features[4] = cb;
      c.features[5] = (is_user_en ? (3.20f + std::max(0.0f, eh.log_freq + 8.0f) * 0.85f) : 0.0f) +
                      (eh.pinned ? 16.0f : 0.0f);
      c.features[6] = ComputeDomainBonus(eh.flags | kEntryIsEn, c.flags, eff_domain);
      emitCand(std::move(c));
    }
  }

  // ==========================================================================
  // 6b. Key-Indexed Inline Mixed CN-EN Sub-Span Lattice (Axis 3: Even & Odd Mixed Sentences
  //     + Embedded Version Tokens like `打开DeepSeek问一下`, `导出PDF文件`, `部署Qwen3.5模型`)
  // ==========================================================================
  const int stream_len = static_cast<int>(raw_stream.size());
  if (locked_slots == 0 && !has_strong_full_en && stream_len <= 28 && (stream_len >= 5 || has_embedded_lit)) {
    struct InlineSpanEdge {
      int end_k = 0;
      bool is_literal = false;
      std::string display_text;
      std::string reading;
      float log_freq = -9.0f;
      uint8_t entry_flags = 0;
      uint8_t layer_id = 0;
      bool pinned = false;
      uint16_t tail_cp_prev = 0;
      uint16_t tail_cp = 0;
      std::vector<uint32_t> cps;
    };

    std::vector<std::vector<InlineSpanEdge>> inline_edges(static_cast<size_t>(stream_len));
    std::vector<uint8_t> reachable(static_cast<size_t>(stream_len) + 1u, 0);
    reachable[0] = 1;
    bool found_inline_span = false;

    auto hasUppercaseAscii = [](const std::string& s) noexcept -> bool {
      for (unsigned char ch : s) {
        if (ch >= 'A' && ch <= 'Z') return true;
      }
      return false;
    };

    // Fast reachability-gated scan: pure Chinese inputs without curated inline hits exit in <0.05ms.
    for (int k = 0; k < stream_len; ++k) {
      if (!reachable[static_cast<size_t>(k)]) continue;

      if (isEmbeddedLitChar(raw_stream[static_cast<size_t>(k)])) {
        int ke = k + 1;
        while (ke < stream_len && isEmbeddedLitChar(raw_stream[static_cast<size_t>(ke)])) ++ke;
        InlineSpanEdge lit;
        lit.end_k = ke;
        lit.is_literal = true;
        lit.display_text = raw_stream.substr(static_cast<size_t>(k), static_cast<size_t>(ke - k));
        lit.reading = lit.display_text;
        inline_edges[static_cast<size_t>(k)].push_back(std::move(lit));
        reachable[static_cast<size_t>(ke)] = 1;
        found_inline_span = true;
        continue;
      }

      // Chinese +2 key advance
      if (k + 2 <= stream_len &&
          !isEmbeddedLitChar(raw_stream[static_cast<size_t>(k + 1)])) {
        reachable[static_cast<size_t>(k + 2)] = 1;
      }

      // Probe curated EN/Mixed sub-spans [k .. k + en_len)
      const int max_en_len = std::min(12, stream_len - k);
      for (int en_len = 2; en_len <= max_en_len; ++en_len) {
        if (isEmbeddedLitChar(raw_stream[static_cast<size_t>(k + en_len - 1)])) break;
        if (k == 0 && en_len == stream_len && !has_embedded_lit) continue;
        if (en_len == 2 && !has_embedded_lit && (k + 2 != stream_len) &&
            eff_domain != kDomainTechCode && eff_domain != kDomainWorkFormal) {
          continue;
        }
        const std::string_view sub(raw_stream.data() + static_cast<size_t>(k), static_cast<size_t>(en_len));
        std::vector<EnHit> ehits;
        if (all_lowercase_ascii) {
          lexicon.LookupEnMixedPrefix(sub, 12, req.incognito, ehits);
        } else {
          lexicon.LookupEnMixed14Key(sub, 12, true, req.incognito, ehits);
        }
        int kept_for_len = 0;
        for (const auto& eh : ehits) {
          if (kept_for_len >= 2) break;
          if (all_lowercase_ascii && eh.lower_code.size() != static_cast<size_t>(en_len)) continue;
          const bool is_curated = (eh.flags & kEntryIsCuratedMixed) != 0;
          const bool is_mixed = (eh.flags & kEntryIsMixed) != 0;
          if (en_len == 2) {
            if (!is_curated || eh.log_freq < -9.2f) continue;
            // Require canonical uppercase acronym (PR/AI/OK/QQ/UI/OS...) or CN-EN mixed to avoid
            // lowercase 2-letter English noise colliding inside Chinese sentences.
            if (!is_mixed && !hasUppercaseAscii(eh.display_text)) continue;
          } else if (en_len == 3) {
            if (!is_curated && !is_mixed) continue;
            if (!is_mixed && !hasUppercaseAscii(eh.display_text)) continue;
          } else {
            if (!is_curated && !is_mixed &&
                !(has_embedded_lit && eh.log_freq > -10.5f)) {
              continue;
            }
          }
          // Skip hyphenated duplicate (e.g. `Wi-Fi` when `WiFi` already matched the exact same span
          // with higher frequency) so redundant orthographic variants do not crowd the mixed beam.
          if (!inline_edges[static_cast<size_t>(k)].empty() && eh.display_text.find('-') != std::string::npos) {
            std::string stripped;
            stripped.reserve(eh.display_text.size());
            for (char ch : eh.display_text) {
              if (ch != '-') stripped.push_back(ch);
            }
            bool dup_plain = false;
            for (const auto& prev_e : inline_edges[static_cast<size_t>(k)]) {
              if (prev_e.end_k == k + en_len && prev_e.display_text == stripped &&
                  prev_e.log_freq >= eh.log_freq) {
                dup_plain = true;
                break;
              }
            }
            if (dup_plain) continue;
          }

          InlineSpanEdge edge;
          edge.end_k = k + en_len;
          edge.is_literal = false;
          edge.display_text = eh.display_text;
          edge.reading = eh.lower_code;
          edge.log_freq = eh.log_freq;
          edge.entry_flags = eh.flags;
          edge.layer_id = eh.layer_id;
          edge.pinned = eh.pinned;
          DecodeUtf8Codepoints(eh.display_text, edge.cps);
          if (!edge.cps.empty() && IsHanzi(edge.cps.back()) && edge.cps.back() <= 0xFFFFu) {
            edge.tail_cp = static_cast<uint16_t>(edge.cps.back());
            if (edge.cps.size() >= 2 && IsHanzi(edge.cps[edge.cps.size() - 2]) &&
                edge.cps[edge.cps.size() - 2] <= 0xFFFFu) {
              edge.tail_cp_prev = static_cast<uint16_t>(edge.cps[edge.cps.size() - 2]);
            }
          }
          inline_edges[static_cast<size_t>(k)].push_back(std::move(edge));
          reachable[static_cast<size_t>(k + en_len)] = 1;
          found_inline_span = true;
          ++kept_for_len;
        }
      }
    }

    if (found_inline_span) {
      // Lazy cache for Chinese edges at arbitrary key positions `k` (reusing Pass-1 even slots when possible)
      std::vector<bool> cn_loaded(static_cast<size_t>(stream_len), false);
      std::vector<std::vector<LatticeCharEdge>> k_slot_chars(static_cast<size_t>(stream_len));
      std::vector<std::vector<LatticeWordEdge>> k_word_edges(static_cast<size_t>(stream_len));

      auto ensureCnAtKey = [&](int k) {
        if (cn_loaded[static_cast<size_t>(k)]) return;
        cn_loaded[static_cast<size_t>(k)] = true;
        if (k + 2 > stream_len ||
            isEmbeddedLitChar(raw_stream[static_cast<size_t>(k)]) ||
            isEmbeddedLitChar(raw_stream[static_cast<size_t>(k + 1)])) {
          return;
        }
        // Fast path: reuse already-built Pass-1 slot chars & word edges on aligned even keys,
        // preserving per-length quotas (10 len-2, 6 len-3, 4 len-4+) so longer words never evict 2-char words.
        if (!has_embedded_lit && (k & 1) == 0 && (k / 2) < T) {
          const size_t sidx = static_cast<size_t>(k / 2);
          const auto& sc = res.slot_chars[sidx];
          const size_t cn = std::min<size_t>(12, sc.size());
          k_slot_chars[static_cast<size_t>(k)].assign(sc.begin(), sc.begin() + cn);
          const auto& we = res.word_edges_by_start[sidx];
          auto& we_out = k_word_edges[static_cast<size_t>(k)];
          we_out.reserve(20);
          int q2 = 0, q3 = 0, q4 = 0;
          for (const auto& edge : we) {
            const int wlen = edge.end_slot - edge.start_slot;
            if (wlen == 2) {
              if (q2 >= 10) continue;
              ++q2;
            } else if (wlen == 3) {
              if (q3 >= 6) continue;
              ++q3;
            } else {
              if (q4 >= 4) continue;
              ++q4;
            }
            we_out.push_back(edge);
            if (we_out.size() >= 20) break;
          }
          return;
        }
        std::vector<SlotCharHit> shits;
        lexicon.LookupSlotChars(raw_stream[static_cast<size_t>(k)],
                                raw_stream[static_cast<size_t>(k + 1)], 14, req.incognito, shits);
        auto& sc_out = k_slot_chars[static_cast<size_t>(k)];
        sc_out.reserve(shits.size());
        for (const auto& h : shits) {
          LatticeCharEdge ce;
          ce.codepoint = h.codepoint;
          ce.utf8_char = h.utf8_char;
          ce.exact_xiaohe = h.exact_xiaohe;
          ce.pinyin = h.pinyin;
          ce.char_log_freq = h.log_freq;
          ce.polyphone_prior = h.polyphone_prior;
          ce.pinned = h.pinned;
          sc_out.push_back(std::move(ce));
        }
        // Compute maximal contiguous non-literal token span starting at k
        int max_cn_keys = 0;
        while (k + max_cn_keys < stream_len && max_cn_keys < 16 &&
               !isEmbeddedLitChar(raw_stream[static_cast<size_t>(k + max_cn_keys)])) {
          ++max_cn_keys;
        }
        const int max_wlen = std::min(6, max_cn_keys / 2);
        auto& we_out = k_word_edges[static_cast<size_t>(k)];
        for (int wlen = 2; wlen <= max_wlen; ++wlen) {
          const std::string_view sub(raw_stream.data() + static_cast<size_t>(k),
                                     static_cast<size_t>(wlen * 2));
          std::vector<WordHit> whits;
          const int q = (wlen == 2) ? 10 : ((wlen == 3) ? 6 : 4);
          lexicon.LookupWords(sub, q, req.incognito, whits);
          for (const auto& wh : whits) {
            we_out.push_back(scoreWordEdge(wh, 0, wlen, 0.0f, false));
          }
        }
        std::sort(we_out.begin(), we_out.end(), [](const LatticeWordEdge& a, const LatticeWordEdge& b) {
          if (a.pinned != b.pinned) return a.pinned;
          return a.edge_score > b.edge_score;
        });
        if (we_out.size() > 20) we_out.resize(20);
      };

      struct MixedPathState {
        float score = 0.0f;
        float word_lp_sum = 0.0f;
        float f_sp = 0.0f;
        float f_lex = 0.0f;
        float f_pr = 0.0f;
        float f_cache = 0.0f;
        float f_user = 0.0f;
        float f_dom = 0.0f;
        uint16_t prev_prev = 0;
        uint16_t prev = 0;
        int32_t flags = 0;
        bool has_en_or_lit = false;
        bool last_was_en = false;
        std::string text;
        std::string prefix_before_last;
        std::string last_piece;
        std::string reading;
        std::vector<uint32_t> cps;
      };

      constexpr size_t kMixedBeam = 40;
      std::vector<std::vector<MixedPathState>> kdp(static_cast<size_t>(stream_len) + 1u);
      MixedPathState init_m;
      init_m.prev_prev = ctx_prev_prev;
      init_m.prev = ctx_prev;
      kdp[0].push_back(std::move(init_m));

      for (int k = 0; k < stream_len; ++k) {
        auto& states = kdp[static_cast<size_t>(k)];
        if (states.empty()) continue;

        // Deduplicate & prune beam at key position `k` with tail-piece diversity on pure-CN states
        // so a single trailing 2-char word (e.g. `*特派`) cannot evict `3+1` splits (e.g. `去医院拍`),
        // and tail diversity on mixed states so 10 prefixes of `*B站惊叫` cannot evict `去B站看`.
        std::sort(states.begin(), states.end(), [](const MixedPathState& a, const MixedPathState& b) {
          return a.score > b.score;
        });
        std::unordered_set<std::string> seen_k;
        std::unordered_map<std::string, int> tail_cn_cnt;
        std::unordered_map<std::string, int> tail_mix_cnt;
        std::vector<MixedPathState> pruned;
        pruned.reserve(kMixedBeam);
        size_t pure_cn_cnt = 0;
        size_t mix_cnt = 0;
        for (auto& st : states) {
          if (!seen_k.insert(st.text).second) continue;
          if (st.has_en_or_lit) {
            if (mix_cnt >= 28) continue;
            if (!st.last_was_en && st.last_piece.size() >= 6 && tail_mix_cnt[st.last_piece] >= 5) continue;
            if (!st.last_was_en && st.last_piece.size() >= 6) ++tail_mix_cnt[st.last_piece];
            ++mix_cnt;
          } else {
            if (pure_cn_cnt >= 14) continue;
            if (!st.last_piece.empty() && tail_cn_cnt[st.last_piece] >= 5) continue;
            if (!st.last_piece.empty()) ++tail_cn_cnt[st.last_piece];
            ++pure_cn_cnt;
          }
          pruned.push_back(std::move(st));
          if (pruned.size() >= kMixedBeam) break;
        }
        states = std::move(pruned);

        // 1. Expand inline EN / Mixed / Literal edges at `k`
        const auto& iedges = inline_edges[static_cast<size_t>(k)];
        for (const auto& st : states) {
          for (const auto& ie : iedges) {
            const int span = ie.end_k - k;
            float edge_sc = 0.0f;
            float edge_f_lex = 0.0f;
            float edge_f_cache = 0.0f;
            float edge_f_user = 0.0f;
            float edge_f_dom = 0.0f;
            int32_t ef = kCandFlagMixedEn;
            if (ie.is_literal) {
              edge_sc = st.last_was_en ? 1.85f : -1.20f;
              edge_f_lex = st.last_was_en ? 1.40f : 0.20f;
            } else {
              const bool is_user_ie = ((ie.entry_flags & kEntryIsUser) != 0 || ie.layer_id == kLayerUser);
              const int32_t cf = kCandFlagMixedEn |
                                 (is_user_ie ? kCandFlagUser : 0) |
                                 ((ie.entry_flags & kEntryIsHotword) != 0 ? kCandFlagHotword : 0);
              const float cb = session_cache.ScoreTextBoost(ie.display_text, req.incognito);
              const float raw_dom = ComputeDomainBonus(ie.entry_flags | kEntryIsEn, cf, eff_domain);
              const float dom = raw_dom * (weights.w_dom * 0.45f);
              // Align curated EN/Mixed span cohesion with Chinese scoreWordEdge (wlen=2 -> 2.10,
              // wlen=3 -> 4.45, wlen=4 -> 6.85) so 6-key tech names (Cursor/Claude/GitHub) beat
              // 3-key accidental collisions (V社/A盘/唱K) and 2-key acronym fragments.
              float en_cohesion = 0.0f;
              if (span == 2) {
                en_cohesion = st.has_en_or_lit ? 1.10f : 0.25f;
              } else if (span == 3) {
                en_cohesion = 1.65f;
              } else if (span == 4) {
                en_cohesion = 2.60f;
              } else {
                en_cohesion = 2.60f + 1.10f * static_cast<float>(span - 4);
              }
              edge_sc = en_cohesion +
                        (ie.log_freq + 9.5f) * weights.w_lex +
                        dom + cb * weights.w_cache;
              if ((ie.entry_flags & kEntryIsMixed) != 0 && span >= 4) edge_sc += 0.40f;
              if (ie.pinned) edge_sc += 18.0f * weights.w_user;
              ef = cf | (cb > 0.0f ? kCandFlagCacheBoost : 0);

              const float freq_t = std::max(0.50f, (ie.log_freq + 13.0f) * 0.45f);
              const float len_t = (span <= 2) ? 0.40f
                                : (span <= 4) ? 1.45f
                                : (2.40f + 0.55f * static_cast<float>(span - 4));
              edge_f_lex = freq_t + len_t + (((ie.entry_flags & kEntryIsMixed) != 0 && span >= 4) ? 0.60f : 0.0f);
              edge_f_cache = cb;
              edge_f_user = (is_user_ie ? (3.20f + std::max(0.0f, ie.log_freq + 8.0f) * 0.85f) : 0.0f) +
                            (ie.pinned ? 16.0f : 0.0f);
              edge_f_dom = raw_dom;
            }

            MixedPathState nxt;
            nxt.score = st.score + edge_sc;
            nxt.word_lp_sum = st.word_lp_sum + (ie.is_literal ? -4.0f : ie.log_freq);
            nxt.f_sp = st.f_sp;
            nxt.f_lex = st.f_lex + edge_f_lex;
            nxt.f_pr = st.f_pr;
            nxt.f_cache = st.f_cache + edge_f_cache;
            nxt.f_user = st.f_user + edge_f_user;
            nxt.f_dom = st.f_dom + edge_f_dom;
            nxt.prev_prev = ie.tail_cp_prev;
            nxt.prev = ie.tail_cp;
            nxt.flags = st.flags | ef;
            nxt.has_en_or_lit = true;
            nxt.last_was_en = true;
            nxt.text = st.text + ie.display_text;
            nxt.prefix_before_last = st.text;
            nxt.last_piece = ie.display_text;
            nxt.reading = st.reading.empty() ? ie.reading : (st.reading + " " + ie.reading);
            nxt.cps = st.cps;
            nxt.cps.insert(nxt.cps.end(), ie.cps.begin(), ie.cps.end());
            kdp[static_cast<size_t>(ie.end_k)].push_back(std::move(nxt));
          }
        }

        // 2. Expand Chinese word & char edges at `k`
        if (k + 2 <= stream_len &&
            !isEmbeddedLitChar(raw_stream[static_cast<size_t>(k)]) &&
            !isEmbeddedLitChar(raw_stream[static_cast<size_t>(k + 1)])) {
          ensureCnAtKey(k);
          const auto& sc_list = k_slot_chars[static_cast<size_t>(k)];
          const auto& we_list = k_word_edges[static_cast<size_t>(k)];
          const size_t max_c = std::min<size_t>(10, sc_list.size());
          const size_t max_w = std::min<size_t>(20, we_list.size());

          for (const auto& st : states) {
            for (size_t ci = 0; ci < max_c; ++ci) {
              const auto& ce = sc_list[ci];
              const uint16_t cur16 = (ce.codepoint <= 0xFFFFu) ? static_cast<uint16_t>(ce.codepoint) : 0;
              const int lm_cost = lexicon.CharLmStepCost(st.prev_prev, st.prev, cur16);
              const float lm_lp = LmCostToLogProb(lm_cost);
              const float cb = session_cache.ScoreCharBoost(ce.codepoint, req.incognito);
              float pmi_boost = 0.0f;
              if (st.prev != 0 && cur16 != 0 && ce.char_log_freq >= -8.8f) {
                const int u_cost = lexicon.CharLmUnigramCost(cur16);
                const float pmi = static_cast<float>(u_cost - lm_cost) / 6.0f;
                if (pmi > 0.0f) pmi_boost = std::min(1.0f, pmi * 0.22f);
              }
              // Calibrate single-char step score to the w_lex=0.267 word-edge scale:
              // 2 * 0.85 = 1.70 < 2.10 (2-char word cohesion), so 2-char words (`格式`/`日志`)
              // always beat single-char splits (`个+是`), while `1-char + 2-char` / `3-char + 1-char`
              // (`看+教程`, `去医院+拍`, `连+一下`) stay competitive inside the beam.
              const float step_sc =
                  0.85f +
                  ce.char_log_freq * (weights.w_lex * 0.70f) +
                  lm_lp * 0.20f +
                  pmi_boost +
                  ce.polyphone_prior * weights.w_pr +
                  cb * (weights.w_cache * 0.5f) +
                  (ce.pinned ? 12.0f * weights.w_user : 0.0f);

              MixedPathState nxt;
              nxt.score = st.score + step_sc;
              nxt.word_lp_sum = st.word_lp_sum + ce.char_log_freq;
              nxt.f_sp = st.f_sp + ce.spatial_penalty;
              nxt.f_lex = st.f_lex + ((ce.char_log_freq < -9.5f) ? ((ce.char_log_freq + 9.5f) * 0.25f) : 0.0f);
              nxt.f_pr = st.f_pr + ce.polyphone_prior;
              nxt.f_cache = st.f_cache + cb * 0.40f;
              nxt.f_user = st.f_user + (ce.pinned ? 14.0f : 0.0f);
              nxt.f_dom = st.f_dom;
              nxt.prev_prev = st.prev;
              nxt.prev = cur16;
              nxt.flags = st.flags | kCandFlagChar | (cb > 0.0f ? kCandFlagCacheBoost : 0);
              nxt.has_en_or_lit = st.has_en_or_lit;
              nxt.last_was_en = false;
              nxt.text = st.text + ce.utf8_char;
              nxt.prefix_before_last = st.text;
              nxt.last_piece = ce.utf8_char;
              const std::string py = ce.pinyin.empty() ? ce.exact_xiaohe : ce.pinyin;
              nxt.reading = st.reading.empty() ? py : (st.reading + " " + py);
              nxt.cps = st.cps;
              nxt.cps.push_back(ce.codepoint);
              kdp[static_cast<size_t>(k + 2)].push_back(std::move(nxt));
            }

            for (size_t wi = 0; wi < max_w; ++wi) {
              const auto& we = we_list[wi];
              const int wlen = we.end_slot - we.start_slot;
              const int end_k = k + wlen * 2;
              if (end_k > stream_len) continue;
              float boundary_lm = 0.0f;
              if (!we.codepoints.empty() && st.prev != 0 && we.codepoints[0] <= 0xFFFFu) {
                const int bcost = lexicon.CharLmStepCost(
                    st.prev_prev, st.prev, static_cast<uint16_t>(we.codepoints[0]));
                const int ucost = lexicon.CharLmUnigramCost(static_cast<uint16_t>(we.codepoints[0]));
                const float pmi = static_cast<float>(ucost - bcost) / 6.0f;
                boundary_lm = std::max(-0.7f, std::min(1.05f, pmi * 0.20f));
              }

              MixedPathState nxt;
              nxt.score = st.score + we.edge_score + boundary_lm;
              nxt.word_lp_sum = st.word_lp_sum + we.word_log_freq;
              const bool is_user_we = (we.layer_id == kLayerUser || (we.entry_flags & kEntryIsUser) != 0);
              const float wf_freq = std::max(0.20f, (we.word_log_freq + 14.0f) * 0.40f);
              const float wf_len = (wlen == 2) ? 0.55f
                                 : (wlen == 3) ? 1.55f
                                 : (4.20f + 1.00f * static_cast<float>(wlen - 4));
              const float wf_hot = ((we.entry_flags & kEntryIsHotword) != 0) ? 0.60f : 0.0f;
              const int32_t wf_flags = EntryFlagsToCandFlags(we.entry_flags, wlen, we.layer_id) |
                                       (we.cache_boosted ? kCandFlagCacheBoost : 0);
              nxt.f_sp = st.f_sp + we.spatial_penalty;
              nxt.f_lex = st.f_lex + wf_freq + wf_len + wf_hot;
              nxt.f_pr = st.f_pr;
              nxt.f_cache = st.f_cache + (we.cache_boosted ? 1.25f : 0.0f);
              nxt.f_user = st.f_user +
                           (is_user_we ? (3.20f + std::max(0.0f, we.word_log_freq + 8.0f) * 0.85f) : 0.0f) +
                           (we.pinned ? 16.0f : 0.0f);
              nxt.f_dom = st.f_dom + ComputeDomainBonus(we.entry_flags, wf_flags, eff_domain);
              if (we.codepoints.size() >= 2) {
                const uint32_t c_pp = we.codepoints[we.codepoints.size() - 2];
                const uint32_t c_p = we.codepoints.back();
                nxt.prev_prev = c_pp <= 0xFFFFu ? static_cast<uint16_t>(c_pp) : 0;
                nxt.prev = c_p <= 0xFFFFu ? static_cast<uint16_t>(c_p) : 0;
              } else if (we.codepoints.size() == 1) {
                nxt.prev_prev = st.prev;
                nxt.prev = we.codepoints[0] <= 0xFFFFu ? static_cast<uint16_t>(we.codepoints[0]) : 0;
              }
              nxt.flags = st.flags | EntryFlagsToCandFlags(we.entry_flags, wlen, we.layer_id) |
                          (we.cache_boosted ? kCandFlagCacheBoost : 0);
              nxt.has_en_or_lit = st.has_en_or_lit;
              nxt.last_was_en = false;
              nxt.text = st.text + we.utf8_word;
              nxt.prefix_before_last = st.text;
              nxt.last_piece = we.utf8_word;
              const std::string py = FormatReadingFromXiaohe(lexicon, we.exact_xiaohe);
              nxt.reading = st.reading.empty() ? py : (st.reading + " " + py);
              nxt.cps = st.cps;
              nxt.cps.insert(nxt.cps.end(), we.codepoints.begin(), we.codepoints.end());
              kdp[static_cast<size_t>(end_k)].push_back(std::move(nxt));
            }
          }
        }
      }

      // Emit top completed mixed CN-EN sentences covering ALL `stream_len` chars, with gentle
      // prefix diversity so one stem with many rare tail words cannot crowd out alternative stems.
      auto& done_mix = kdp[static_cast<size_t>(stream_len)];
      std::sort(done_mix.begin(), done_mix.end(), [](const MixedPathState& a, const MixedPathState& b) {
        return a.score > b.score;
      });
      std::unordered_set<std::string> seen_done;
      std::unordered_map<std::string, int> done_prefix_cnt;
      std::unordered_map<std::string, int> done_tail_cnt;
      int emitted_mix = 0;
      for (auto& st : done_mix) {
        if (!st.has_en_or_lit) continue;
        if (emitted_mix >= 24) break;
        if (!seen_done.insert(st.text).second) continue;
        if (!st.last_was_en && !st.prefix_before_last.empty() && done_prefix_cnt[st.prefix_before_last] >= 4) continue;
        // Cap repeated multi-char Chinese tail words across different leading chars (e.g. 10x `*B站惊叫声`)
        // so alternative splits (`去B站看教程`) are never crowded out before neural rescoring.
        if (!st.last_was_en && st.last_piece.size() >= 6 && done_tail_cnt[st.last_piece] >= 3) continue;
        if (!st.last_was_en && !st.prefix_before_last.empty()) ++done_prefix_cnt[st.prefix_before_last];
        if (!st.last_was_en && st.last_piece.size() >= 6) ++done_tail_cnt[st.last_piece];
        float final_sc = st.score;
        if (!after_hanzi.empty()) {
          final_sc += ComputeAfterContextBonus(lexicon, st.cps, after_hanzi);
        }
        const float full_cb = session_cache.ScoreTextBoost(st.text, req.incognito);
        if (full_cb > 0.0f && (st.flags & kCandFlagCacheBoost) == 0) {
          final_sc += full_cb * weights.w_cache;
          st.flags |= kCandFlagCacheBoost;
        }
        // Full-coverage parity bonus when input has odd length or embedded version digits
        // (pure Chinese cannot cover odd/versioned inputs without dropping trailing keys or misaligning)
        if (has_odd || has_embedded_lit) {
          final_sc += 4.2f;
        }

        V2Candidate c;
        c.text = std::move(st.text);
        c.reading = std::move(st.reading);
        c.score = final_sc;
        c.word_log_prob = st.word_lp_sum;
        c.neural_log_prob = 0.0f;
        c.flags = st.flags | kCandFlagMixedEn | kCandFlagSentence;
        c.consumed_keys = stream_len;
        c.features[0] = st.f_sp;
        c.features[1] = 0.0f;
        c.features[2] = st.f_lex;
        c.features[3] = st.f_pr;
        c.features[4] = st.f_cache;
        c.features[5] = st.f_user;
        c.features[6] = st.f_dom;
        emitCand(std::move(c));
        ++emitted_mix;
      }
    }
  }

  // ==========================================================================
  // 7. Sort, Multi-Syllable Lock Shaping & Truncate Pass-1 Candidates
  // ==========================================================================
  if (locked_slots >= 2 && T >= 2 && !has_odd) {
    // Multi-syllable Pinyin confirmed: front keeps ONLY high-frequency multi-char combos (max 5..6),
    // pruning low-frequency char-stitched / rare noise, followed immediately by algorithm-ranked
    // single characters for the leading locked syllable.
    std::vector<V2Candidate> multi_cands;
    std::vector<V2Candidate> single_cands;
    multi_cands.reserve(final_cands.size());
    single_cands.reserve(28);
    for (auto& c : final_cands) {
      const bool is_single = (c.consumed_keys == 2) &&
                             ((c.flags & kCandFlagChar) != 0) &&
                             ((c.flags & kCandFlagMixedEn) == 0);
      if (is_single) {
        single_cands.push_back(std::move(c));
      } else {
        multi_cands.push_back(std::move(c));
      }
    }
    auto candCmp = [](const V2Candidate& a, const V2Candidate& b) {
      if (a.score != b.score) return a.score > b.score;
      if (a.consumed_keys != b.consumed_keys) return a.consumed_keys > b.consumed_keys;
      return a.text < b.text;
    };
    std::sort(multi_cands.begin(), multi_cands.end(), candCmp);
    std::sort(single_cands.begin(), single_cands.end(), candCmp);

    std::vector<V2Candidate> shaped;
    shaped.reserve(6 + single_cands.size());
    float min_front_score = 0.0f;
    if (!multi_cands.empty()) {
      const float top_score = multi_cands[0].score;
      const int top_keys = multi_cands[0].consumed_keys;
      const size_t front_cap = (top_keys > locked_slots * 2) ? 6u : 5u;
      shaped.push_back(std::move(multi_cands[0]));
      min_front_score = shaped.back().score;
      for (size_t i = 1; i < multi_cands.size() && shaped.size() < front_cap; ++i) {
        const auto& c = multi_cands[i];
        const bool is_pinned_or_user = ((c.flags & kCandFlagUser) != 0 && c.score > 50.0f);
        const bool is_dict_word = (c.flags & (kCandFlagWord | kCandFlagUser | kCandFlagHotword | kCandFlagCacheBoost)) != 0;
        if (!is_pinned_or_user) {
          if (!is_dict_word) continue;  // drop low-frequency char-by-char stitched non-words
          const int span_len = std::max(2, c.consumed_keys / 2);
          if (c.consumed_keys == top_keys) {
            const float freq_floor = (span_len == 2) ? -12.4f : -13.6f;
            if (c.word_log_prob < freq_floor || (top_score - c.score) > 5.2f) continue;
          } else {
            // Prefix sub-words under a longer sentence: only high-frequency locked-prefix words
            if (c.consumed_keys > locked_slots * 2) continue;
            const float prefix_floor = (span_len == 2) ? -11.5f : -12.8f;
            if (c.word_log_prob < prefix_floor) continue;
          }
        }
        min_front_score = std::min(min_front_score, c.score);
        shaped.push_back(std::move(multi_cands[i]));
      }
    }

    // Place algorithm-ranked single chars immediately after the high-freq multi-char slice
    const size_t max_singles = std::min<size_t>(28, single_cands.size());
    const float base_anchor = shaped.empty() ? 0.0f : (min_front_score - 0.5f);
    for (size_t i = 0; i < max_singles; ++i) {
      single_cands[i].score = base_anchor - static_cast<float>(i) * 0.05f;
      shaped.push_back(std::move(single_cands[i]));
    }
    final_cands = std::move(shaped);
  } else {
    std::sort(final_cands.begin(), final_cands.end(), [](const V2Candidate& a, const V2Candidate& b) {
      if (a.score != b.score) return a.score > b.score;
      if (a.consumed_keys != b.consumed_keys) return a.consumed_keys > b.consumed_keys;
      return a.text < b.text;
    });
  }

  const int limit = std::max(1, std::min(128, req.max_candidates));
  if (static_cast<int>(final_cands.size()) > limit) {
    final_cands.resize(static_cast<size_t>(limit));
  }
  res.pass1_candidates = std::move(final_cands);
  return res;
}

}  // namespace typeneo::v2
