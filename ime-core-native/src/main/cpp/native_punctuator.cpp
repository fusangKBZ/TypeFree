// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "native_punctuator.h"

namespace typeneo::v2 {

void NativePunctuator::ResetQuoteState() noexcept {
  double_quote_open_.store(false, std::memory_order_relaxed);
  single_quote_open_.store(false, std::memory_order_relaxed);
}

std::string NativePunctuator::Map(int ascii_code, bool full_shape) {
  if (ascii_code <= 0 || ascii_code > 127) {
    return {};
  }
  const char ch = static_cast<char>(ascii_code);
  if (!full_shape) {
    return std::string(1, ch);
  }
  switch (ch) {
    case ',': return "\xEF\xBC\x8C";          // ，
    case '.': return "\xE3\x80\x82";          // 。
    case '?': return "\xEF\xBC\x9F";          // ？
    case '!': return "\xEF\xBC\x81";          // ！
    case ':': return "\xEF\xBC\x9A";          // ：
    case ';': return "\xEF\xBC\x9B";          // ；
    case '(': return "\xEF\xBC\x88";          // （
    case ')': return "\xEF\xBC\x89";          // ）
    case '[': return "\xE3\x80\x90";          // 【
    case ']': return "\xE3\x80\x91";          // 】
    case '<': return "\xE3\x80\x8A";          // 《
    case '>': return "\xE3\x80\x8B";          // 》
    case '\\': return "\xE3\x80\x81";         // 、
    case '^': return "\xE2\x80\xA6\xE2\x80\xA6";  // ……
    case '_': return "\xE2\x80\x94\xE2\x80\x94";  // ——
    case '~': return "\xEF\xBD\x9E";          // ～
    case '`': return "\xC2\xB7";              // ·
    case '$': return "\xEF\xBF\xA5";          // ￥
    case '"': {
      const bool was_open = double_quote_open_.exchange(
          !double_quote_open_.load(std::memory_order_relaxed), std::memory_order_relaxed);
      return was_open ? "\xE2\x80\x9D" : "\xE2\x80\x9C";  // ” : “
    }
    case '\'': {
      const bool was_open = single_quote_open_.exchange(
          !single_quote_open_.load(std::memory_order_relaxed), std::memory_order_relaxed);
      return was_open ? "\xE2\x80\x99" : "\xE2\x80\x98";  // ’ : ‘
    }
    default:
      return std::string(1, ch);
  }
}

}  // namespace typeneo::v2
