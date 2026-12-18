// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>

namespace typeneo::v2 {

// Zero-librime Simplified -> Traditional converter supporting:
//   mode 0: off (pass-through)
//   mode 1: s2t (OpenCC standard Traditional)
//   mode 2: s2tw (Taiwan Traditional + regional phrases)
//   mode 3: s2hk (Hong Kong Traditional + regional phrases)
//
// Uses compact relocation-free built-in OpenCC tables (STCharacters, disambiguating STPhrases,
// TWVariants, TWVariantsPhrases, TWPhrases, HKVariants, HKVariantsPhrases/HKPhrases) with
// optional runtime override loading from plain `.txt` dictionaries inside `opencc_dir`.
class NativeOpenCC {
 public:
  NativeOpenCC() = default;

  std::string Convert(std::string_view text, std::string_view opencc_dir, int mode) const;

 private:
  struct CustomDictSet {
    bool loaded = false;
    std::unordered_map<std::string, std::string> st_phrases;
    std::unordered_map<uint32_t, uint32_t> st_chars;
    std::unordered_map<std::string, std::string> tw_phrases;
    std::unordered_map<uint32_t, uint32_t> tw_chars;
    std::unordered_map<std::string, std::string> hk_phrases;
    std::unordered_map<uint32_t, uint32_t> hk_chars;
  };

  const CustomDictSet* MaybeLoadDir(std::string_view opencc_dir) const;

  mutable std::mutex cache_mutex_;
  mutable std::string cached_dir_;
  mutable CustomDictSet cached_custom_;
};

}  // namespace typeneo::v2
