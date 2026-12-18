// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <atomic>
#include <string>

namespace typeneo::v2 {

// Zero-Rime Chinese / ASCII punctuation mapper with stateful paired-quote alternation.
class NativePunctuator {
 public:
  NativePunctuator() = default;

  std::string Map(int ascii_code, bool full_shape);
  void ResetQuoteState() noexcept;

 private:
  std::atomic<bool> double_quote_open_{false};
  std::atomic<bool> single_quote_open_{false};
};

}  // namespace typeneo::v2
