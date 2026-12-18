// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "native_opencc.h"

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <string>
#include <string_view>
#include <vector>

#include "layered_dat_lexicon.h"

namespace typeneo::v2 {
namespace {

#include "native_opencc_tables.inc"

uint32_t LookupCharTable(const OpenCcCharEntry* table, size_t count, uint32_t cp) noexcept {
  size_t lo = 0;
  size_t hi = count;
  while (lo < hi) {
    const size_t mid = (lo + hi) >> 1;
    const uint32_t key = table[mid].src;
    if (key == cp) return table[mid].dst;
    if (key < cp) lo = mid + 1;
    else hi = mid;
  }
  return cp;
}

bool LookupPhraseTable(
    const OpenCcPhraseEntry* table,
    size_t count,
    std::string_view key,
    std::string_view* out_val) noexcept {
  if (count == 0 || key.empty()) return false;
  size_t lo = 0;
  size_t hi = count;
  while (lo < hi) {
    const size_t mid = (lo + hi) >> 1;
    const auto& ent = table[mid];
    const std::string_view cand(
        reinterpret_cast<const char*>(kOpenCcStringBlob + ent.src_off),
        ent.src_len);
    const int cmp = cand.compare(key);
    if (cmp == 0) {
      if (out_val) {
        *out_val = std::string_view(
            reinterpret_cast<const char*>(kOpenCcStringBlob + ent.dst_off),
            ent.dst_len);
      }
      return true;
    }
    if (cmp < 0) lo = mid + 1;
    else hi = mid;
  }
  return false;
}

size_t NextUtf8Offset(std::string_view s, size_t pos) noexcept {
  if (pos >= s.size()) return s.size();
  const uint8_t b = static_cast<uint8_t>(s[pos]);
  size_t len = 1;
  if ((b & 0x80u) == 0u) len = 1;
  else if ((b & 0xE0u) == 0xC0u) len = 2;
  else if ((b & 0xF0u) == 0xE0u) len = 3;
  else if ((b & 0xF8u) == 0xF0u) len = 4;
  return std::min(s.size(), pos + len);
}

uint32_t DecodeSingleUtf8(std::string_view s, size_t pos, size_t* next_pos) noexcept {
  if (pos >= s.size()) {
    if (next_pos) *next_pos = s.size();
    return 0;
  }
  const uint8_t b0 = static_cast<uint8_t>(s[pos]);
  if (b0 < 0x80u) {
    if (next_pos) *next_pos = pos + 1;
    return b0;
  }
  if ((b0 & 0xE0u) == 0xC0u && pos + 1 < s.size()) {
    const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
    if ((b1 & 0xC0u) == 0x80u) {
      if (next_pos) *next_pos = pos + 2;
      return ((static_cast<uint32_t>(b0 & 0x1Fu) << 6) | static_cast<uint32_t>(b1 & 0x3Fu));
    }
  } else if ((b0 & 0xF0u) == 0xE0u && pos + 2 < s.size()) {
    const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
    const uint8_t b2 = static_cast<uint8_t>(s[pos + 2]);
    if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u) {
      if (next_pos) *next_pos = pos + 3;
      return ((static_cast<uint32_t>(b0 & 0x0Fu) << 12) |
              (static_cast<uint32_t>(b1 & 0x3Fu) << 6) |
              static_cast<uint32_t>(b2 & 0x3Fu));
    }
  } else if ((b0 & 0xF8u) == 0xF0u && pos + 3 < s.size()) {
    const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
    const uint8_t b2 = static_cast<uint8_t>(s[pos + 2]);
    const uint8_t b3 = static_cast<uint8_t>(s[pos + 3]);
    if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u && (b3 & 0xC0u) == 0x80u) {
      if (next_pos) *next_pos = pos + 4;
      return ((static_cast<uint32_t>(b0 & 0x07u) << 18) |
              (static_cast<uint32_t>(b1 & 0x3Fu) << 12) |
              (static_cast<uint32_t>(b2 & 0x3Fu) << 6) |
              static_cast<uint32_t>(b3 & 0x3Fu));
    }
  }
  if (next_pos) *next_pos = pos + 1;
  return b0;
}

// Greedy forward maximum-match conversion pass:
// tries longest phrase (up to 6 codepoints), then falls back to char-level mapping.
template <typename PhraseLookupFn, typename CharLookupFn>
std::string RunConversionPass(
    std::string_view input,
    PhraseLookupFn&& phrase_lookup,
    CharLookupFn&& char_lookup) {
  if (input.empty()) return {};

  std::vector<size_t> offsets;
  offsets.reserve(input.size() / 2 + 2);
  size_t p = 0;
  while (p < input.size()) {
    offsets.push_back(p);
    p = NextUtf8Offset(input, p);
  }
  offsets.push_back(input.size());
  const size_t n_cp = offsets.size() - 1;

  std::string out;
  out.reserve(input.size() + 8);
  size_t i = 0;
  while (i < n_cp) {
    bool matched = false;
    const size_t max_len = std::min<size_t>(6, n_cp - i);
    for (size_t len = max_len; len >= 2; --len) {
      const size_t byte_start = offsets[i];
      const size_t byte_end = offsets[i + len];
      std::string_view slice(input.data() + byte_start, byte_end - byte_start);
      std::string_view mapped;
      if (phrase_lookup(slice, &mapped)) {
        out.append(mapped.data(), mapped.size());
        i += len;
        matched = true;
        break;
      }
    }
    if (!matched) {
      size_t next_pos = 0;
      const uint32_t cp = DecodeSingleUtf8(input, offsets[i], &next_pos);
      const uint32_t mapped_cp = char_lookup(cp);
      if (mapped_cp == cp) {
        out.append(input.data() + offsets[i], offsets[i + 1] - offsets[i]);
      } else {
        AppendUtf8(mapped_cp, out);
      }
      ++i;
    }
  }
  return out;
}

bool LoadOpenCcTxtFile(
    const std::string& path,
    std::unordered_map<std::string, std::string>& phrases,
    std::unordered_map<uint32_t, uint32_t>& chars) {
  std::ifstream ifs(path, std::ios::binary);
  if (!ifs.is_open()) return false;
  std::string line;
  bool any = false;
  while (std::getline(ifs, line)) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    if (line.empty() || line[0] == '#') continue;
    const size_t tab = line.find('\t');
    if (tab == std::string::npos || tab == 0) continue;
    std::string key = line.substr(0, tab);
    std::string rhs = line.substr(tab + 1);
    const size_t sp = rhs.find(' ');
    if (sp != std::string::npos) rhs.resize(sp);
    if (rhs.empty()) continue;

    std::vector<uint32_t> k_cps;
    std::vector<uint32_t> v_cps;
    if (DecodeUtf8Codepoints(key, k_cps) && DecodeUtf8Codepoints(rhs, v_cps) &&
        k_cps.size() == 1 && v_cps.size() == 1) {
      chars[k_cps[0]] = v_cps[0];
    } else {
      phrases[std::move(key)] = std::move(rhs);
    }
    any = true;
  }
  return any;
}

}  // namespace

const NativeOpenCC::CustomDictSet* NativeOpenCC::MaybeLoadDir(std::string_view opencc_dir) const {
  if (opencc_dir.empty()) return nullptr;
  std::lock_guard<std::mutex> lk(cache_mutex_);
  if (cached_custom_.loaded && cached_dir_ == opencc_dir) {
    return &cached_custom_;
  }
  std::string dir(opencc_dir);
  while (!dir.empty() && (dir.back() == '/' || dir.back() == '\\')) dir.pop_back();
  if (dir.empty()) return nullptr;

  CustomDictSet set;
  bool ok = false;
  ok |= LoadOpenCcTxtFile(dir + "/STCharacters.txt", set.st_phrases, set.st_chars);
  ok |= LoadOpenCcTxtFile(dir + "/STPhrases.txt", set.st_phrases, set.st_chars);
  ok |= LoadOpenCcTxtFile(dir + "/TWVariants.txt", set.tw_phrases, set.tw_chars);
  ok |= LoadOpenCcTxtFile(dir + "/TWVariantsPhrases.txt", set.tw_phrases, set.tw_chars);
  ok |= LoadOpenCcTxtFile(dir + "/TWPhrases.txt", set.tw_phrases, set.tw_chars);
  ok |= LoadOpenCcTxtFile(dir + "/HKVariants.txt", set.hk_phrases, set.hk_chars);
  ok |= LoadOpenCcTxtFile(dir + "/HKVariantsPhrases.txt", set.hk_phrases, set.hk_chars);
  ok |= LoadOpenCcTxtFile(dir + "/HKPhrases.txt", set.hk_phrases, set.hk_chars);

  cached_dir_ = std::string(opencc_dir);
  set.loaded = ok;
  cached_custom_ = std::move(set);
  return cached_custom_.loaded ? &cached_custom_ : nullptr;
}

std::string NativeOpenCC::Convert(
    std::string_view text,
    std::string_view opencc_dir,
    int mode) const {
  if (text.empty() || mode <= 0) {
    return std::string(text);
  }
  const CustomDictSet* custom = MaybeLoadDir(opencc_dir);

  // Stage 1: Simplified -> OpenCC Traditional (STPhrases + STCharacters)
  std::string stage1 = RunConversionPass(
      text,
      [&](std::string_view key, std::string_view* out_val) -> bool {
        if (custom && !custom->st_phrases.empty()) {
          auto it = custom->st_phrases.find(std::string(key));
          if (it != custom->st_phrases.end()) {
            *out_val = it->second;
            return true;
          }
        }
        return LookupPhraseTable(kStPhraseTable, kStPhraseTableCount, key, out_val);
      },
      [&](uint32_t cp) -> uint32_t {
        if (custom && !custom->st_chars.empty()) {
          auto it = custom->st_chars.find(cp);
          if (it != custom->st_chars.end()) return it->second;
        }
        return LookupCharTable(kStCharTable, kStCharTableCount, cp);
      });

  if (mode == 1) {
    return stage1;
  }

  if (mode == 2) {
    // Stage 2 (s2tw / s2twp): Taiwan regional phrases, then TWVariantsPhrases + TWVariants
    std::string stage2a = RunConversionPass(
        stage1,
        [&](std::string_view key, std::string_view* out_val) -> bool {
          if (custom && !custom->tw_phrases.empty()) {
            auto it = custom->tw_phrases.find(std::string(key));
            if (it != custom->tw_phrases.end()) {
              *out_val = it->second;
              return true;
            }
          }
          return LookupPhraseTable(kTwPhraseTable, kTwPhraseTableCount, key, out_val);
        },
        [](uint32_t cp) -> uint32_t { return cp; });

    return RunConversionPass(
        stage2a,
        [&](std::string_view key, std::string_view* out_val) -> bool {
          return LookupPhraseTable(kTwVarPhraseTable, kTwVarPhraseTableCount, key, out_val);
        },
        [&](uint32_t cp) -> uint32_t {
          if (custom && !custom->tw_chars.empty()) {
            auto it = custom->tw_chars.find(cp);
            if (it != custom->tw_chars.end()) return it->second;
          }
          return LookupCharTable(kTwCharTable, kTwCharTableCount, cp);
        });
  }

  if (mode == 3) {
    // Stage 2 (s2hk): HKVariantsPhrases + HKPhrases + HKVariants
    return RunConversionPass(
        stage1,
        [&](std::string_view key, std::string_view* out_val) -> bool {
          if (custom && !custom->hk_phrases.empty()) {
            auto it = custom->hk_phrases.find(std::string(key));
            if (it != custom->hk_phrases.end()) {
              *out_val = it->second;
              return true;
            }
          }
          return LookupPhraseTable(kHkVarPhraseTable, kHkVarPhraseTableCount, key, out_val);
        },
        [&](uint32_t cp) -> uint32_t {
          if (custom && !custom->hk_chars.empty()) {
            auto it = custom->hk_chars.find(cp);
            if (it != custom->hk_chars.end()) return it->second;
          }
          return LookupCharTable(kHkCharTable, kHkCharTableCount, cp);
        });
  }

  return stage1;
}

}  // namespace typeneo::v2
