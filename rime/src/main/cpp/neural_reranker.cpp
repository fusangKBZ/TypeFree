// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "neural_reranker.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <fstream>
#include <limits>
#include <map>
#include <numeric>
#include <thread>
#include <type_traits>

#if defined(__aarch64__)
#include <arm_neon.h>
#if defined(__ANDROID__) || defined(__linux__)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1UL << 20)
#endif
#endif
#endif

#if defined(_MSC_VER) && (defined(_M_X64) || defined(_M_IX86))
#include <immintrin.h>
#endif

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace typeneo {

namespace {

inline void cpuRelax() noexcept {
#if defined(__aarch64__)
  asm volatile("yield" ::: "memory");
#elif defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
#if defined(_MSC_VER)
  _mm_pause();
#else
  asm volatile("pause" ::: "memory");
#endif
#else
  std::this_thread::yield();
#endif
}

int defaultPoolThreads() noexcept {
  const unsigned int hw = std::thread::hardware_concurrency();
  if (hw <= 1) return 1;
#if defined(__ANDROID__)
  // Cap to 2 threads on Android big.LITTLE SoCs to avoid slow-core barrier stalls and UI starvation.
  return 2;
#else
  return static_cast<int>(std::min<unsigned int>(4u, hw));
#endif
}

#if defined(__aarch64__)
bool cpuSupportsDotProd() noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
  return true;
#elif defined(__ANDROID__) || defined(__linux__)
  static const bool supported = []() noexcept -> bool {
    const unsigned long hwcap = getauxval(AT_HWCAP);
    return (hwcap & HWCAP_ASIMDDP) != 0;
  }();
  return supported;
#else
  return false;
#endif
}
#endif

template <typename Vec>
void clearAndShrink(Vec& v) {
  Vec().swap(v);
}

// ============================================================================
// IEEE-754 FP16 -> FP32 helper
// ============================================================================
inline float fp16ToFp32(uint16_t h) {
  uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
  uint32_t exp = (h >> 10) & 0x1Fu;
  uint32_t mant = h & 0x03FFu;
  uint32_t bits = 0;
  if (exp == 0) {
    if (mant == 0) {
      bits = sign;
    } else {
      exp = 1;
      while ((mant & 0x0400u) == 0) {
        mant <<= 1;
        --exp;
      }
      mant &= 0x03FFu;
      bits = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
    }
  } else if (exp == 31) {
    bits = sign | 0x7F800000u | (mant << 13);
  } else {
    bits = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
  }
  float out = 0.0f;
  std::memcpy(&out, &bits, sizeof(out));
  return out;
}

// ============================================================================
// UTF-8 decoding & encoding utilities (strict continuation/overlong/surrogate validation)
// ============================================================================
inline bool isUtf8Cont(uint8_t b) noexcept {
  return (b & 0xC0u) == 0x80u;
}

void appendUtf8Codepoint(uint32_t cp, std::string& out) {
  if (cp <= 0x7Fu) {
    out.push_back(static_cast<char>(cp));
  } else if (cp <= 0x7FFu) {
    out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  } else if (cp <= 0xFFFFu) {
    out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  } else if (cp <= 0x10FFFFu) {
    out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  }
}

bool decodeSingleUtf8Codepoint(const std::string& s, uint32_t* out_cp) {
  if (s.empty()) return false;
  const auto* p = reinterpret_cast<const uint8_t*>(s.data());
  const size_t len = s.size();
  uint32_t cp = 0;
  size_t consumed = 0;
  if (p[0] < 0x80u) {
    cp = p[0];
    consumed = 1;
  } else if ((p[0] & 0xE0u) == 0xC0u && len == 2 && isUtf8Cont(p[1])) {
    cp = ((p[0] & 0x1Fu) << 6) | (p[1] & 0x3Fu);
    if (cp < 0x80u) return false;
    consumed = 2;
  } else if ((p[0] & 0xF0u) == 0xE0u && len == 3 && isUtf8Cont(p[1]) && isUtf8Cont(p[2])) {
    cp = ((p[0] & 0x0Fu) << 12) | ((p[1] & 0x3Fu) << 6) | (p[2] & 0x3Fu);
    if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) return false;
    consumed = 3;
  } else if ((p[0] & 0xF8u) == 0xF0u && len == 4 &&
             isUtf8Cont(p[1]) && isUtf8Cont(p[2]) && isUtf8Cont(p[3])) {
    cp = ((p[0] & 0x07u) << 18) | ((p[1] & 0x3Fu) << 12) |
         ((p[2] & 0x3Fu) << 6) | (p[3] & 0x3Fu);
    if (cp < 0x10000u || cp > 0x10FFFFu) return false;
    consumed = 4;
  } else {
    return false;
  }
  if (consumed != len) return false;
  *out_cp = cp;
  return true;
}

// ============================================================================
// Minimal zero-dependency RFC-8259 JSON parser (sufficient for safetensors)
// ============================================================================
struct JsonValue {
  enum class Type { kNull, kBool, kNumber, kString, kArray, kObject };
  Type type = Type::kNull;
  bool bool_val = false;
  double num_val = 0.0;
  int64_t int_val = 0;
  std::string str_val;
  std::vector<JsonValue> arr_val;
  std::map<std::string, JsonValue> obj_val;

  const JsonValue* get(const std::string& key) const {
    if (type != Type::kObject) return nullptr;
    auto it = obj_val.find(key);
    return it == obj_val.end() ? nullptr : &it->second;
  }
};

class JsonParser {
 public:
  JsonParser(const char* data, size_t size) : data_(data), size_(size) {}

  bool parse(JsonValue& out) {
    skipWs();
    if (!parseValue(out, 0)) return false;
    skipWs();
    return pos_ == size_;
  }

 private:
  static constexpr int kMaxDepth = 32;

  void skipWs() {
    while (pos_ < size_) {
      char c = data_[pos_];
      if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
        ++pos_;
      } else {
        break;
      }
    }
  }

  bool parseHex4(uint32_t& out) {
    if (pos_ + 4 > size_) return false;
    uint32_t v = 0;
    for (int i = 0; i < 4; ++i) {
      char c = data_[pos_++];
      v <<= 4;
      if (c >= '0' && c <= '9') v |= static_cast<uint32_t>(c - '0');
      else if (c >= 'a' && c <= 'f') v |= static_cast<uint32_t>(10 + c - 'a');
      else if (c >= 'A' && c <= 'F') v |= static_cast<uint32_t>(10 + c - 'A');
      else return false;
    }
    out = v;
    return true;
  }

  bool parseString(std::string& out) {
    if (pos_ >= size_ || data_[pos_] != '"') return false;
    ++pos_;
    out.clear();
    while (pos_ < size_) {
      char c = data_[pos_++];
      if (c == '"') return true;
      if (c == '\\') {
        if (pos_ >= size_) return false;
        char esc = data_[pos_++];
        switch (esc) {
          case '"': out.push_back('"'); break;
          case '\\': out.push_back('\\'); break;
          case '/': out.push_back('/'); break;
          case 'b': out.push_back('\b'); break;
          case 'f': out.push_back('\f'); break;
          case 'n': out.push_back('\n'); break;
          case 'r': out.push_back('\r'); break;
          case 't': out.push_back('\t'); break;
          case 'u': {
            uint32_t u1 = 0;
            if (!parseHex4(u1)) return false;
            if (u1 >= 0xD800u && u1 <= 0xDBFFu && pos_ + 6 <= size_ &&
                data_[pos_] == '\\' && data_[pos_ + 1] == 'u') {
              pos_ += 2;
              uint32_t u2 = 0;
              if (!parseHex4(u2)) return false;
              if (u2 >= 0xDC00u && u2 <= 0xDFFFu) {
                uint32_t cp = 0x10000u + (((u1 - 0xD800u) << 10) | (u2 - 0xDC00u));
                appendUtf8Codepoint(cp, out);
              } else {
                appendUtf8Codepoint(u1, out);
                appendUtf8Codepoint(u2, out);
              }
            } else {
              appendUtf8Codepoint(u1, out);
            }
            break;
          }
          default:
            return false;
        }
      } else {
        out.push_back(c);
      }
    }
    return false;
  }

  bool parseNumber(JsonValue& out) {
    size_t start = pos_;
    if (pos_ < size_ && data_[pos_] == '-') ++pos_;
    if (pos_ >= size_) return false;
    bool is_float = false;
    while (pos_ < size_) {
      char c = data_[pos_];
      if (c >= '0' && c <= '9') {
        ++pos_;
      } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
        is_float = true;
        ++pos_;
      } else {
        break;
      }
    }
    if (pos_ == start) return false;
    std::string token(data_ + start, pos_ - start);
    out.type = JsonValue::Type::kNumber;
    try {
      out.num_val = std::stod(token);
      out.int_val = is_float ? static_cast<int64_t>(out.num_val) : std::stoll(token);
    } catch (...) {
      return false;
    }
    return true;
  }

  bool parseValue(JsonValue& out, int depth) {
    if (depth > kMaxDepth) return false;
    skipWs();
    if (pos_ >= size_) return false;
    char c = data_[pos_];
    if (c == '"') {
      out.type = JsonValue::Type::kString;
      return parseString(out.str_val);
    }
    if (c == '{') {
      ++pos_;
      out.type = JsonValue::Type::kObject;
      out.obj_val.clear();
      skipWs();
      if (pos_ < size_ && data_[pos_] == '}') {
        ++pos_;
        return true;
      }
      while (pos_ < size_) {
        skipWs();
        std::string key;
        if (!parseString(key)) return false;
        skipWs();
        if (pos_ >= size_ || data_[pos_] != ':') return false;
        ++pos_;
        JsonValue val;
        if (!parseValue(val, depth + 1)) return false;
        out.obj_val.emplace(std::move(key), std::move(val));
        skipWs();
        if (pos_ < size_ && data_[pos_] == ',') {
          ++pos_;
          continue;
        }
        if (pos_ < size_ && data_[pos_] == '}') {
          ++pos_;
          return true;
        }
        return false;
      }
      return false;
    }
    if (c == '[') {
      ++pos_;
      out.type = JsonValue::Type::kArray;
      out.arr_val.clear();
      skipWs();
      if (pos_ < size_ && data_[pos_] == ']') {
        ++pos_;
        return true;
      }
      while (pos_ < size_) {
        JsonValue elem;
        if (!parseValue(elem, depth + 1)) return false;
        out.arr_val.push_back(std::move(elem));
        skipWs();
        if (pos_ < size_ && data_[pos_] == ',') {
          ++pos_;
          continue;
        }
        if (pos_ < size_ && data_[pos_] == ']') {
          ++pos_;
          return true;
        }
        return false;
      }
      return false;
    }
    if (c == 't' && pos_ + 4 <= size_ && std::memcmp(data_ + pos_, "true", 4) == 0) {
      pos_ += 4;
      out.type = JsonValue::Type::kBool;
      out.bool_val = true;
      return true;
    }
    if (c == 'f' && pos_ + 5 <= size_ && std::memcmp(data_ + pos_, "false", 5) == 0) {
      pos_ += 5;
      out.type = JsonValue::Type::kBool;
      out.bool_val = false;
      return true;
    }
    if (c == 'n' && pos_ + 4 <= size_ && std::memcmp(data_ + pos_, "null", 4) == 0) {
      pos_ += 4;
      out.type = JsonValue::Type::kNull;
      return true;
    }
    return parseNumber(out);
  }

  const char* data_;
  size_t size_;
  size_t pos_ = 0;
};

// ============================================================================
// Fast SIMD / multi-accumulator dot product & elementwise kernels
// ============================================================================
inline float dotI8F32(const int8_t* w, const float* x, size_t n) {
  size_t i = 0;
#if defined(__aarch64__)
  float32x4_t acc0 = vdupq_n_f32(0.0f);
  float32x4_t acc1 = vdupq_n_f32(0.0f);
  float32x4_t acc2 = vdupq_n_f32(0.0f);
  float32x4_t acc3 = vdupq_n_f32(0.0f);
  for (; i + 16 <= n; i += 16) {
    int8x16_t w8 = vld1q_s8(w + i);
    int16x8_t w16_lo = vmovl_s8(vget_low_s8(w8));
    int16x8_t w16_hi = vmovl_s8(vget_high_s8(w8));
    float32x4_t wf0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_lo)));
    float32x4_t wf1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_lo)));
    float32x4_t wf2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_hi)));
    float32x4_t wf3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_hi)));
    acc0 = vfmaq_f32(acc0, wf0, vld1q_f32(x + i));
    acc1 = vfmaq_f32(acc1, wf1, vld1q_f32(x + i + 4));
    acc2 = vfmaq_f32(acc2, wf2, vld1q_f32(x + i + 8));
    acc3 = vfmaq_f32(acc3, wf3, vld1q_f32(x + i + 12));
  }
  float32x4_t sum4 = vaddq_f32(vaddq_f32(acc0, acc1), vaddq_f32(acc2, acc3));
  float sum = vaddvq_f32(sum4);
  for (; i < n; ++i) {
    sum += static_cast<float>(w[i]) * x[i];
  }
  return sum;
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  float s4 = 0.0f, s5 = 0.0f, s6 = 0.0f, s7 = 0.0f;
  for (; i + 8 <= n; i += 8) {
    s0 += static_cast<float>(w[i + 0]) * x[i + 0];
    s1 += static_cast<float>(w[i + 1]) * x[i + 1];
    s2 += static_cast<float>(w[i + 2]) * x[i + 2];
    s3 += static_cast<float>(w[i + 3]) * x[i + 3];
    s4 += static_cast<float>(w[i + 4]) * x[i + 4];
    s5 += static_cast<float>(w[i + 5]) * x[i + 5];
    s6 += static_cast<float>(w[i + 6]) * x[i + 6];
    s7 += static_cast<float>(w[i + 7]) * x[i + 7];
  }
  float sum = ((s0 + s1) + (s2 + s3)) + ((s4 + s5) + (s6 + s7));
  for (; i < n; ++i) {
    sum += static_cast<float>(w[i]) * x[i];
  }
  return sum;
#endif
}

inline float dotF32(const float* a, const float* b, size_t n) {
  size_t i = 0;
#if defined(__aarch64__)
  float32x4_t acc0 = vdupq_n_f32(0.0f);
  float32x4_t acc1 = vdupq_n_f32(0.0f);
  for (; i + 8 <= n; i += 8) {
    acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
    acc1 = vfmaq_f32(acc1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
  }
  if (i + 4 <= n) {
    acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
    i += 4;
  }
  float sum = vaddvq_f32(vaddq_f32(acc0, acc1));
  for (; i < n; ++i) sum += a[i] * b[i];
  return sum;
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  for (; i + 4 <= n; i += 4) {
    s0 += a[i + 0] * b[i + 0];
    s1 += a[i + 1] * b[i + 1];
    s2 += a[i + 2] * b[i + 2];
    s3 += a[i + 3] * b[i + 3];
  }
  float sum = (s0 + s1) + (s2 + s3);
  for (; i < n; ++i) sum += a[i] * b[i];
  return sum;
#endif
}

inline float dotF16F32(const uint16_t* w, const float* x, size_t n) {
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  size_t i = 0;
  for (; i + 4 <= n; i += 4) {
    s0 += fp16ToFp32(w[i + 0]) * x[i + 0];
    s1 += fp16ToFp32(w[i + 1]) * x[i + 1];
    s2 += fp16ToFp32(w[i + 2]) * x[i + 2];
    s3 += fp16ToFp32(w[i + 3]) * x[i + 3];
  }
  float sum = (s0 + s1) + (s2 + s3);
  for (; i < n; ++i) sum += fp16ToFp32(w[i]) * x[i];
  return sum;
}

inline void dotI8F32x4(
    const int8_t* w,
    const float* x0,
    const float* x1,
    const float* x2,
    const float* x3,
    size_t n,
    float& out0,
    float& out1,
    float& out2,
    float& out3) {
  size_t i = 0;
#if defined(__aarch64__)
  float32x4_t a0 = vdupq_n_f32(0.0f);
  float32x4_t a1 = vdupq_n_f32(0.0f);
  float32x4_t a2 = vdupq_n_f32(0.0f);
  float32x4_t a3 = vdupq_n_f32(0.0f);
  float32x4_t b0 = vdupq_n_f32(0.0f);
  float32x4_t b1 = vdupq_n_f32(0.0f);
  float32x4_t b2 = vdupq_n_f32(0.0f);
  float32x4_t b3 = vdupq_n_f32(0.0f);
  for (; i + 16 <= n; i += 16) {
    int8x16_t w8 = vld1q_s8(w + i);
    int16x8_t w16_lo = vmovl_s8(vget_low_s8(w8));
    int16x8_t w16_hi = vmovl_s8(vget_high_s8(w8));
    float32x4_t wf0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_lo)));
    float32x4_t wf1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_lo)));
    float32x4_t wf2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_hi)));
    float32x4_t wf3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_hi)));

    a0 = vfmaq_f32(a0, wf0, vld1q_f32(x0 + i));
    b0 = vfmaq_f32(b0, wf1, vld1q_f32(x0 + i + 4));
    a0 = vfmaq_f32(a0, wf2, vld1q_f32(x0 + i + 8));
    b0 = vfmaq_f32(b0, wf3, vld1q_f32(x0 + i + 12));

    a1 = vfmaq_f32(a1, wf0, vld1q_f32(x1 + i));
    b1 = vfmaq_f32(b1, wf1, vld1q_f32(x1 + i + 4));
    a1 = vfmaq_f32(a1, wf2, vld1q_f32(x1 + i + 8));
    b1 = vfmaq_f32(b1, wf3, vld1q_f32(x1 + i + 12));

    a2 = vfmaq_f32(a2, wf0, vld1q_f32(x2 + i));
    b2 = vfmaq_f32(b2, wf1, vld1q_f32(x2 + i + 4));
    a2 = vfmaq_f32(a2, wf2, vld1q_f32(x2 + i + 8));
    b2 = vfmaq_f32(b2, wf3, vld1q_f32(x2 + i + 12));

    a3 = vfmaq_f32(a3, wf0, vld1q_f32(x3 + i));
    b3 = vfmaq_f32(b3, wf1, vld1q_f32(x3 + i + 4));
    a3 = vfmaq_f32(a3, wf2, vld1q_f32(x3 + i + 8));
    b3 = vfmaq_f32(b3, wf3, vld1q_f32(x3 + i + 12));
  }
  float s0 = vaddvq_f32(vaddq_f32(a0, b0));
  float s1 = vaddvq_f32(vaddq_f32(a1, b1));
  float s2 = vaddvq_f32(vaddq_f32(a2, b2));
  float s3 = vaddvq_f32(vaddq_f32(a3, b3));
  for (; i < n; ++i) {
    float wf = static_cast<float>(w[i]);
    s0 += wf * x0[i];
    s1 += wf * x1[i];
    s2 += wf * x2[i];
    s3 += wf * x3[i];
  }
  out0 = s0;
  out1 = s1;
  out2 = s2;
  out3 = s3;
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  float t0 = 0.0f, t1 = 0.0f, t2 = 0.0f, t3 = 0.0f;
  for (; i + 4 <= n; i += 4) {
    float w0 = static_cast<float>(w[i + 0]);
    float w1 = static_cast<float>(w[i + 1]);
    float w2 = static_cast<float>(w[i + 2]);
    float w3 = static_cast<float>(w[i + 3]);
    s0 += w0 * x0[i + 0] + w1 * x0[i + 1];
    t0 += w2 * x0[i + 2] + w3 * x0[i + 3];
    s1 += w0 * x1[i + 0] + w1 * x1[i + 1];
    t1 += w2 * x1[i + 2] + w3 * x1[i + 3];
    s2 += w0 * x2[i + 0] + w1 * x2[i + 1];
    t2 += w2 * x2[i + 2] + w3 * x2[i + 3];
    s3 += w0 * x3[i + 0] + w1 * x3[i + 1];
    t3 += w2 * x3[i + 2] + w3 * x3[i + 3];
  }
  s0 += t0;
  s1 += t1;
  s2 += t2;
  s3 += t3;
  for (; i < n; ++i) {
    float wf = static_cast<float>(w[i]);
    s0 += wf * x0[i];
    s1 += wf * x1[i];
    s2 += wf * x2[i];
    s3 += wf * x3[i];
  }
  out0 = s0;
  out1 = s1;
  out2 = s2;
  out3 = s3;
#endif
}

inline void dotF32x4(
    const float* w,
    const float* x0,
    const float* x1,
    const float* x2,
    const float* x3,
    size_t n,
    float& out0,
    float& out1,
    float& out2,
    float& out3) {
  size_t i = 0;
#if defined(__aarch64__)
  float32x4_t a0 = vdupq_n_f32(0.0f);
  float32x4_t a1 = vdupq_n_f32(0.0f);
  float32x4_t a2 = vdupq_n_f32(0.0f);
  float32x4_t a3 = vdupq_n_f32(0.0f);
  for (; i + 4 <= n; i += 4) {
    float32x4_t wv = vld1q_f32(w + i);
    a0 = vfmaq_f32(a0, wv, vld1q_f32(x0 + i));
    a1 = vfmaq_f32(a1, wv, vld1q_f32(x1 + i));
    a2 = vfmaq_f32(a2, wv, vld1q_f32(x2 + i));
    a3 = vfmaq_f32(a3, wv, vld1q_f32(x3 + i));
  }
  float s0 = vaddvq_f32(a0);
  float s1 = vaddvq_f32(a1);
  float s2 = vaddvq_f32(a2);
  float s3 = vaddvq_f32(a3);
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
#endif
  for (; i < n; ++i) {
    float wf = w[i];
    s0 += wf * x0[i];
    s1 += wf * x1[i];
    s2 += wf * x2[i];
    s3 += wf * x3[i];
  }
  out0 = s0;
  out1 = s1;
  out2 = s2;
  out3 = s3;
}

inline void dotF16F32x4(
    const uint16_t* w,
    const float* x0,
    const float* x1,
    const float* x2,
    const float* x3,
    size_t n,
    float& out0,
    float& out1,
    float& out2,
    float& out3) {
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  for (size_t i = 0; i < n; ++i) {
    float wf = fp16ToFp32(w[i]);
    s0 += wf * x0[i];
    s1 += wf * x1[i];
    s2 += wf * x2[i];
    s3 += wf * x3[i];
  }
  out0 = s0;
  out1 = s1;
  out2 = s2;
  out3 = s3;
}

// ============================================================================
// Dynamic Dual-Q8 (15-bit) activation quantization + ARMv8.2 SDOT matmul kernels
// Achieves <= 5e-4 logit parity vs reference FP32 NEON even across 8 layers with outliers,
// while eliminating per-block inner-loop reductions and reading W only once.
// ============================================================================
#if defined(__aarch64__)
inline void quantizeF32ToDualQ8(
    const float* x,
    size_t cols,
    int8_t* q_hi,
    int8_t* q_lo,
    float& out_s_hi,
    float& out_s_lo) {
  const size_t n16 = cols & ~size_t(15u);
  float32x4_t m0 = vdupq_n_f32(0.0f);
  float32x4_t m1 = vdupq_n_f32(0.0f);
  float32x4_t m2 = vdupq_n_f32(0.0f);
  float32x4_t m3 = vdupq_n_f32(0.0f);
  for (size_t i = 0; i < n16; i += 16) {
    m0 = vmaxq_f32(m0, vabsq_f32(vld1q_f32(x + i + 0)));
    m1 = vmaxq_f32(m1, vabsq_f32(vld1q_f32(x + i + 4)));
    m2 = vmaxq_f32(m2, vabsq_f32(vld1q_f32(x + i + 8)));
    m3 = vmaxq_f32(m3, vabsq_f32(vld1q_f32(x + i + 12)));
  }
  const float max_abs = vmaxvq_f32(vmaxq_f32(vmaxq_f32(m0, m1), vmaxq_f32(m2, m3)));
  if (!(max_abs > 1e-30f) || !std::isfinite(max_abs)) {
    out_s_hi = 0.0f;
    out_s_lo = 0.0f;
    if (n16 > 0) {
      std::memset(q_hi, 0, n16);
      std::memset(q_lo, 0, n16);
    }
    return;
  }
  const float s_hi = max_abs * (1.0f / 127.0f);
  const float inv_hi = 127.0f / max_abs;
  const float s_lo = s_hi * (1.0f / 254.0f);
  const float inv_lo = (s_lo > 0.0f) ? (254.0f / s_hi) : 0.0f;
  out_s_hi = s_hi;
  out_s_lo = (inv_lo > 0.0f) ? s_lo : 0.0f;

  const int32x4_t v_min127 = vdupq_n_s32(-127);
  const int32x4_t v_max127 = vdupq_n_s32(127);
  const float32x4_t v_s_hi = vdupq_n_f32(s_hi);
  const float32x4_t v_inv_hi = vdupq_n_f32(inv_hi);
  const float32x4_t v_inv_lo = vdupq_n_f32(inv_lo);

  auto quant4 = [&](float32x4_t v, int16x4_t& hi_out, int16x4_t& lo_out) {
    int32x4_t qh32 = vcvtnq_s32_f32(vmulq_f32(v, v_inv_hi));
    qh32 = vminq_s32(vmaxq_s32(qh32, v_min127), v_max127);
    float32x4_t rem = vfmsq_f32(v, vcvtq_f32_s32(qh32), v_s_hi);
    int32x4_t ql32 = vcvtnq_s32_f32(vmulq_f32(rem, v_inv_lo));
    ql32 = vminq_s32(vmaxq_s32(ql32, v_min127), v_max127);
    hi_out = vqmovn_s32(qh32);
    lo_out = vqmovn_s32(ql32);
  };

  for (size_t i = 0; i < n16; i += 16) {
    int16x4_t h0, h1, h2, h3, l0, l1, l2, l3;
    quant4(vld1q_f32(x + i + 0), h0, l0);
    quant4(vld1q_f32(x + i + 4), h1, l1);
    quant4(vld1q_f32(x + i + 8), h2, l2);
    quant4(vld1q_f32(x + i + 12), h3, l3);
    vst1q_s8(q_hi + i, vcombine_s8(vqmovn_s16(vcombine_s16(h0, h1)),
                                   vqmovn_s16(vcombine_s16(h2, h3))));
    vst1q_s8(q_lo + i, vcombine_s8(vqmovn_s16(vcombine_s16(l0, l1)),
                                   vqmovn_s16(vcombine_s16(l2, l3))));
  }
}

__attribute__((target("dotprod"), noinline))
static void gemvI8DualQ8SdotRange(
    const int8_t* w_base,
    const float* w_scale,
    const float* bias,
    const float* x_f32,
    const int8_t* xq_hi,
    const int8_t* xq_lo,
    float s_hi,
    float s_lo,
    size_t cols,
    size_t r_begin,
    size_t r_end,
    float* output) {
  const size_t n16 = cols & ~size_t(15u);
  size_t r = r_begin;
  for (; r + 4 <= r_end; r += 4) {
    const int8_t* w0 = w_base + (r + 0) * cols;
    const int8_t* w1 = w_base + (r + 1) * cols;
    const int8_t* w2 = w_base + (r + 2) * cols;
    const int8_t* w3 = w_base + (r + 3) * cols;

    int32x4_t h0 = vdupq_n_s32(0), h1 = vdupq_n_s32(0), h2 = vdupq_n_s32(0), h3 = vdupq_n_s32(0);
    int32x4_t l0 = vdupq_n_s32(0), l1 = vdupq_n_s32(0), l2 = vdupq_n_s32(0), l3 = vdupq_n_s32(0);
    for (size_t i = 0; i < n16; i += 16) {
      const int8x16_t xh = vld1q_s8(xq_hi + i);
      const int8x16_t xl = vld1q_s8(xq_lo + i);
      const int8x16_t wv0 = vld1q_s8(w0 + i);
      const int8x16_t wv1 = vld1q_s8(w1 + i);
      const int8x16_t wv2 = vld1q_s8(w2 + i);
      const int8x16_t wv3 = vld1q_s8(w3 + i);
      h0 = vdotq_s32(h0, wv0, xh);
      l0 = vdotq_s32(l0, wv0, xl);
      h1 = vdotq_s32(h1, wv1, xh);
      l1 = vdotq_s32(l1, wv1, xl);
      h2 = vdotq_s32(h2, wv2, xh);
      l2 = vdotq_s32(l2, wv2, xl);
      h3 = vdotq_s32(h3, wv3, xh);
      l3 = vdotq_s32(l3, wv3, xl);
    }
    const int32x4_t sh = vpaddq_s32(vpaddq_s32(h0, h1), vpaddq_s32(h2, h3));
    const int32x4_t sl = vpaddq_s32(vpaddq_s32(l0, l1), vpaddq_s32(l2, l3));
    float32x4_t fsum = vfmaq_n_f32(vmulq_n_f32(vcvtq_f32_s32(sh), s_hi), vcvtq_f32_s32(sl), s_lo);
    if (n16 < cols) {
      float t[4] = {0.0f, 0.0f, 0.0f, 0.0f};
      for (size_t i = n16; i < cols; ++i) {
        const float xi = x_f32[i];
        t[0] += static_cast<float>(w0[i]) * xi;
        t[1] += static_cast<float>(w1[i]) * xi;
        t[2] += static_cast<float>(w2[i]) * xi;
        t[3] += static_cast<float>(w3[i]) * xi;
      }
      fsum = vaddq_f32(fsum, vld1q_f32(t));
    }
    fsum = vmulq_f32(fsum, vld1q_f32(w_scale + r));
    if (bias) {
      fsum = vaddq_f32(fsum, vld1q_f32(bias + r));
    }
    vst1q_f32(output + r, fsum);
  }

  for (; r < r_end; ++r) {
    const int8_t* wr = w_base + r * cols;
    int32x4_t ah = vdupq_n_s32(0);
    int32x4_t al = vdupq_n_s32(0);
    for (size_t i = 0; i < n16; i += 16) {
      const int8x16_t wv = vld1q_s8(wr + i);
      ah = vdotq_s32(ah, wv, vld1q_s8(xq_hi + i));
      al = vdotq_s32(al, wv, vld1q_s8(xq_lo + i));
    }
    float sum = static_cast<float>(vaddvq_s32(ah)) * s_hi +
                static_cast<float>(vaddvq_s32(al)) * s_lo;
    for (size_t i = n16; i < cols; ++i) {
      sum += static_cast<float>(wr[i]) * x_f32[i];
    }
    float val = sum * w_scale[r];
    if (bias) val += bias[r];
    output[r] = val;
  }
}

template <int kBatch>
__attribute__((target("dotprod"), noinline))
static void gemmI8DualQ8x4SdotRange(
    const int8_t* w_base,
    const float* w_scale,
    const float* bias,
    const float* x0_f32,
    const float* x1_f32,
    const float* x2_f32,
    const float* x3_f32,
    const int8_t* xh0,
    const int8_t* xh1,
    const int8_t* xh2,
    const int8_t* xh3,
    const int8_t* xl0,
    const int8_t* xl1,
    const int8_t* xl2,
    const int8_t* xl3,
    const float s_hi[4],
    const float s_lo[4],
    size_t cols,
    size_t r_begin,
    size_t r_end,
    float* y0,
    float* y1,
    float* y2,
    float* y3) {
  const size_t n16 = cols & ~size_t(15u);
  const float32x4_t vs_hi = vld1q_f32(s_hi);
  const float32x4_t vs_lo = vld1q_f32(s_lo);

  for (size_t r = r_begin; r < r_end; ++r) {
    const int8_t* wr = w_base + r * cols;
    int32x4_t h0 = vdupq_n_s32(0), h1 = vdupq_n_s32(0), h2 = vdupq_n_s32(0), h3 = vdupq_n_s32(0);
    int32x4_t l0 = vdupq_n_s32(0), l1 = vdupq_n_s32(0), l2 = vdupq_n_s32(0), l3 = vdupq_n_s32(0);
    for (size_t i = 0; i < n16; i += 16) {
      const int8x16_t wv = vld1q_s8(wr + i);
      h0 = vdotq_s32(h0, wv, vld1q_s8(xh0 + i));
      l0 = vdotq_s32(l0, wv, vld1q_s8(xl0 + i));
      h1 = vdotq_s32(h1, wv, vld1q_s8(xh1 + i));
      l1 = vdotq_s32(l1, wv, vld1q_s8(xl1 + i));
      h2 = vdotq_s32(h2, wv, vld1q_s8(xh2 + i));
      l2 = vdotq_s32(l2, wv, vld1q_s8(xl2 + i));
      h3 = vdotq_s32(h3, wv, vld1q_s8(xh3 + i));
      l3 = vdotq_s32(l3, wv, vld1q_s8(xl3 + i));
    }
    const int32x4_t sh = vpaddq_s32(vpaddq_s32(h0, h1), vpaddq_s32(h2, h3));
    const int32x4_t sl = vpaddq_s32(vpaddq_s32(l0, l1), vpaddq_s32(l2, l3));
    float32x4_t fsum = vfmaq_f32(vmulq_f32(vcvtq_f32_s32(sh), vs_hi), vcvtq_f32_s32(sl), vs_lo);
    if (n16 < cols) {
      float t[4] = {0.0f, 0.0f, 0.0f, 0.0f};
      for (size_t i = n16; i < cols; ++i) {
        const float wf = static_cast<float>(wr[i]);
        t[0] += wf * x0_f32[i];
        t[1] += wf * x1_f32[i];
        t[2] += wf * x2_f32[i];
        t[3] += wf * x3_f32[i];
      }
      fsum = vaddq_f32(fsum, vld1q_f32(t));
    }
    const float b_val = bias ? bias[r] : 0.0f;
    fsum = vfmaq_n_f32(vdupq_n_f32(b_val), fsum, w_scale[r]);
    y0[r] = vgetq_lane_f32(fsum, 0);
    y1[r] = vgetq_lane_f32(fsum, 1);
    if constexpr (kBatch >= 3) y2[r] = vgetq_lane_f32(fsum, 2);
    if constexpr (kBatch >= 4) y3[r] = vgetq_lane_f32(fsum, 3);
  }
}
#endif

// ============================================================================
// Vectorized NEON math: exp4, LayerNorm, GELU, Softmax, Attention V-accum
// ============================================================================
#if defined(__aarch64__)
inline float32x4_t fastExp4(float32x4_t x) {
  const float32x4_t v_min = vdupq_n_f32(-87.33654475f);
  const float32x4_t v_max = vdupq_n_f32(88.37626266f);
  const uint32x4_t underflow = vcleq_f32(x, v_min);
  x = vminq_f32(vmaxq_f32(x, v_min), v_max);

  const float32x4_t v_log2e = vdupq_n_f32(1.44269504088896341f);
  const float32x4_t v_ln2_hi = vdupq_n_f32(0.693359375f);
  const float32x4_t v_ln2_lo = vdupq_n_f32(-2.12194440e-4f);

  float32x4_t n = vrndnq_f32(vmulq_f32(x, v_log2e));
  float32x4_t r = vfmsq_f32(x, n, v_ln2_hi);
  r = vfmsq_f32(r, n, v_ln2_lo);

  float32x4_t p = vdupq_n_f32(1.3888889e-3f);
  p = vfmaq_f32(vdupq_n_f32(8.3333338e-3f), p, r);
  p = vfmaq_f32(vdupq_n_f32(4.1666668e-2f), p, r);
  p = vfmaq_f32(vdupq_n_f32(1.6666667e-1f), p, r);
  p = vfmaq_f32(vdupq_n_f32(5.0000000e-1f), p, r);
  p = vfmaq_f32(vdupq_n_f32(1.0000000e+0f), p, r);
  p = vfmaq_f32(vdupq_n_f32(1.0000000e+0f), p, r);

  int32x4_t ni = vcvtq_s32_f32(n);
  ni = vminq_s32(vmaxq_s32(ni, vdupq_n_s32(-126)), vdupq_n_s32(127));
  float32x4_t pow2n = vreinterpretq_f32_s32(vshlq_n_s32(vaddq_s32(ni, vdupq_n_s32(127)), 23));
  float32x4_t res = vmulq_f32(p, pow2n);
  return vbslq_f32(underflow, vdupq_n_f32(0.0f), res);
}
#endif

inline void addVecF32(float* dst, const float* src, int n) {
  int i = 0;
#if defined(__aarch64__)
  for (; i + 16 <= n; i += 16) {
    vst1q_f32(dst + i + 0, vaddq_f32(vld1q_f32(dst + i + 0), vld1q_f32(src + i + 0)));
    vst1q_f32(dst + i + 4, vaddq_f32(vld1q_f32(dst + i + 4), vld1q_f32(src + i + 4)));
    vst1q_f32(dst + i + 8, vaddq_f32(vld1q_f32(dst + i + 8), vld1q_f32(src + i + 8)));
    vst1q_f32(dst + i + 12, vaddq_f32(vld1q_f32(dst + i + 12), vld1q_f32(src + i + 12)));
  }
  for (; i + 4 <= n; i += 4) {
    vst1q_f32(dst + i, vaddq_f32(vld1q_f32(dst + i), vld1q_f32(src + i)));
  }
#endif
  for (; i < n; ++i) {
    dst[i] += src[i];
  }
}

inline void accumScaledF32(float* out, const float* v, float weight, int n) {
  int d = 0;
#if defined(__aarch64__)
  const float32x4_t wv = vdupq_n_f32(weight);
  for (; d + 16 <= n; d += 16) {
    vst1q_f32(out + d + 0, vfmaq_f32(vld1q_f32(out + d + 0), vld1q_f32(v + d + 0), wv));
    vst1q_f32(out + d + 4, vfmaq_f32(vld1q_f32(out + d + 4), vld1q_f32(v + d + 4), wv));
    vst1q_f32(out + d + 8, vfmaq_f32(vld1q_f32(out + d + 8), vld1q_f32(v + d + 8), wv));
    vst1q_f32(out + d + 12, vfmaq_f32(vld1q_f32(out + d + 12), vld1q_f32(v + d + 12), wv));
  }
  for (; d + 4 <= n; d += 4) {
    vst1q_f32(out + d, vfmaq_f32(vld1q_f32(out + d), vld1q_f32(v + d), wv));
  }
#endif
  for (; d < n; ++d) {
    out[d] += weight * v[d];
  }
}

inline void layerNorm(const float* x, const float* w, const float* b, float* out, int n) {
#if defined(__aarch64__)
  int i = 0;
  float32x4_t s0 = vdupq_n_f32(0.0f);
  float32x4_t s1 = vdupq_n_f32(0.0f);
  float32x4_t s2 = vdupq_n_f32(0.0f);
  float32x4_t s3 = vdupq_n_f32(0.0f);
  for (; i + 16 <= n; i += 16) {
    s0 = vaddq_f32(s0, vld1q_f32(x + i + 0));
    s1 = vaddq_f32(s1, vld1q_f32(x + i + 4));
    s2 = vaddq_f32(s2, vld1q_f32(x + i + 8));
    s3 = vaddq_f32(s3, vld1q_f32(x + i + 12));
  }
  for (; i + 4 <= n; i += 4) {
    s0 = vaddq_f32(s0, vld1q_f32(x + i));
  }
  float sum = vaddvq_f32(vaddq_f32(vaddq_f32(s0, s1), vaddq_f32(s2, s3)));
  for (; i < n; ++i) sum += x[i];
  const float inv_n = 1.0f / static_cast<float>(n);
  const float mean = sum * inv_n;

  const float32x4_t vmean = vdupq_n_f32(mean);
  float32x4_t v0 = vdupq_n_f32(0.0f);
  float32x4_t v1 = vdupq_n_f32(0.0f);
  float32x4_t v2 = vdupq_n_f32(0.0f);
  float32x4_t v3 = vdupq_n_f32(0.0f);
  i = 0;
  for (; i + 16 <= n; i += 16) {
    float32x4_t d0 = vsubq_f32(vld1q_f32(x + i + 0), vmean);
    float32x4_t d1 = vsubq_f32(vld1q_f32(x + i + 4), vmean);
    float32x4_t d2 = vsubq_f32(vld1q_f32(x + i + 8), vmean);
    float32x4_t d3 = vsubq_f32(vld1q_f32(x + i + 12), vmean);
    v0 = vfmaq_f32(v0, d0, d0);
    v1 = vfmaq_f32(v1, d1, d1);
    v2 = vfmaq_f32(v2, d2, d2);
    v3 = vfmaq_f32(v3, d3, d3);
  }
  for (; i + 4 <= n; i += 4) {
    float32x4_t d0 = vsubq_f32(vld1q_f32(x + i), vmean);
    v0 = vfmaq_f32(v0, d0, d0);
  }
  float var_sum = vaddvq_f32(vaddq_f32(vaddq_f32(v0, v1), vaddq_f32(v2, v3)));
  for (; i < n; ++i) {
    const float d = x[i] - mean;
    var_sum += d * d;
  }
  const float inv_std = 1.0f / std::sqrt(var_sum * inv_n + 1e-5f);
  const float32x4_t vinv = vdupq_n_f32(inv_std);

  i = 0;
  for (; i + 16 <= n; i += 16) {
    float32x4_t n0 = vmulq_f32(vsubq_f32(vld1q_f32(x + i + 0), vmean), vinv);
    float32x4_t n1 = vmulq_f32(vsubq_f32(vld1q_f32(x + i + 4), vmean), vinv);
    float32x4_t n2 = vmulq_f32(vsubq_f32(vld1q_f32(x + i + 8), vmean), vinv);
    float32x4_t n3 = vmulq_f32(vsubq_f32(vld1q_f32(x + i + 12), vmean), vinv);
    vst1q_f32(out + i + 0, vfmaq_f32(vld1q_f32(b + i + 0), n0, vld1q_f32(w + i + 0)));
    vst1q_f32(out + i + 4, vfmaq_f32(vld1q_f32(b + i + 4), n1, vld1q_f32(w + i + 4)));
    vst1q_f32(out + i + 8, vfmaq_f32(vld1q_f32(b + i + 8), n2, vld1q_f32(w + i + 8)));
    vst1q_f32(out + i + 12, vfmaq_f32(vld1q_f32(b + i + 12), n3, vld1q_f32(w + i + 12)));
  }
  for (; i + 4 <= n; i += 4) {
    float32x4_t n0 = vmulq_f32(vsubq_f32(vld1q_f32(x + i), vmean), vinv);
    vst1q_f32(out + i, vfmaq_f32(vld1q_f32(b + i), n0, vld1q_f32(w + i)));
  }
  for (; i < n; ++i) {
    out[i] = (x[i] - mean) * inv_std * w[i] + b[i];
  }
#else
  double sum = 0.0;
  for (int i = 0; i < n; ++i) sum += static_cast<double>(x[i]);
  float mean = static_cast<float>(sum / static_cast<double>(n));
  double var_sum = 0.0;
  for (int i = 0; i < n; ++i) {
    float d = x[i] - mean;
    var_sum += static_cast<double>(d) * static_cast<double>(d);
  }
  float inv_std = 1.0f / std::sqrt(static_cast<float>(var_sum / static_cast<double>(n)) + 1e-5f);
  for (int i = 0; i < n; ++i) {
    out[i] = (x[i] - mean) * inv_std * w[i] + b[i];
  }
#endif
}

inline float geluScalar(float x, bool use_tanh) {
  if (use_tanh) {
    constexpr float kSqrt2OverPi = 0.7978845608028654f;
    float inner = kSqrt2OverPi * (x + 0.044715f * x * x * x);
    return 0.5f * x * (1.0f + std::tanh(inner));
  }
  constexpr float kInvSqrt2 = 0.7071067811865475f;
  return 0.5f * x * (1.0f + std::erff(x * kInvSqrt2));
}

inline void geluInplace(float* data, int n, bool use_tanh) {
  int i = 0;
#if defined(__aarch64__)
  const float32x4_t v_zero = vdupq_n_f32(0.0f);
  const float32x4_t v_one = vdupq_n_f32(1.0f);
  if (use_tanh) {
    const float32x4_t v_c = vdupq_n_f32(0.044715f);
    const float32x4_t v_s2p = vdupq_n_f32(0.7978845608028654f);
    const float32x4_t v_neg2 = vdupq_n_f32(-2.0f);
    for (; i + 4 <= n; i += 4) {
      float32x4_t x = vld1q_f32(data + i);
      float32x4_t x2 = vmulq_f32(x, x);
      float32x4_t inner = vmulq_f32(v_s2p, vfmaq_f32(x, v_c, vmulq_f32(x2, x)));
      float32x4_t t = fastExp4(vmulq_f32(vabsq_f32(inner), v_neg2));
      float32x4_t num = vbslq_f32(vcgeq_f32(inner, v_zero), v_one, t);
      float32x4_t sig = vdivq_f32(num, vaddq_f32(v_one, t));
      vst1q_f32(data + i, vmulq_f32(x, sig));
    }
  } else {
    const float32x4_t v_inv_sqrt2 = vdupq_n_f32(0.7071067811865475f);
    const float32x4_t v_half = vdupq_n_f32(0.5f);
    const float32x4_t v_p = vdupq_n_f32(0.3275911f);
    const float32x4_t v_a1 = vdupq_n_f32(0.254829592f);
    const float32x4_t v_a2 = vdupq_n_f32(-0.284496736f);
    const float32x4_t v_a3 = vdupq_n_f32(1.421413741f);
    const float32x4_t v_a4 = vdupq_n_f32(-1.453152027f);
    const float32x4_t v_a5 = vdupq_n_f32(1.061405429f);
    for (; i + 4 <= n; i += 4) {
      float32x4_t x = vld1q_f32(data + i);
      float32x4_t a = vmulq_f32(vabsq_f32(x), v_inv_sqrt2);
      float32x4_t t = vdivq_f32(v_one, vfmaq_f32(v_one, v_p, a));
      float32x4_t poly = vfmaq_f32(v_a4, v_a5, t);
      poly = vfmaq_f32(v_a3, poly, t);
      poly = vfmaq_f32(v_a2, poly, t);
      poly = vfmaq_f32(v_a1, poly, t);
      poly = vmulq_f32(poly, t);
      float32x4_t erfc_a = vmulq_f32(poly, fastExp4(vnegq_f32(vmulq_f32(a, a))));
      float32x4_t half_erfc = vmulq_f32(v_half, erfc_a);
      float32x4_t prob = vbslq_f32(vcgeq_f32(x, v_zero), vsubq_f32(v_one, half_erfc), half_erfc);
      vst1q_f32(data + i, vmulq_f32(x, prob));
    }
  }
#endif
  for (; i < n; ++i) {
    data[i] = geluScalar(data[i], use_tanh);
  }
}

inline float maxF32(const float* data, int n) {
  int i = 0;
  float max_v = -std::numeric_limits<float>::infinity();
#if defined(__aarch64__)
  if (n >= 4) {
    float32x4_t vm0 = vld1q_f32(data);
    i = 4;
    for (; i + 8 <= n; i += 8) {
      vm0 = vmaxq_f32(vm0, vmaxq_f32(vld1q_f32(data + i), vld1q_f32(data + i + 4)));
    }
    for (; i + 4 <= n; i += 4) {
      vm0 = vmaxq_f32(vm0, vld1q_f32(data + i));
    }
    max_v = vmaxvq_f32(vm0);
  }
#endif
  for (; i < n; ++i) {
    if (data[i] > max_v) max_v = data[i];
  }
  return max_v;
}

inline float sumExpShifted(const float* logits, int n, float max_val) {
  int i = 0;
  float sum = 0.0f;
#if defined(__aarch64__)
  const float32x4_t vmax = vdupq_n_f32(max_val);
  float32x4_t acc0 = vdupq_n_f32(0.0f);
  float32x4_t acc1 = vdupq_n_f32(0.0f);
  for (; i + 8 <= n; i += 8) {
    acc0 = vaddq_f32(acc0, fastExp4(vsubq_f32(vld1q_f32(logits + i), vmax)));
    acc1 = vaddq_f32(acc1, fastExp4(vsubq_f32(vld1q_f32(logits + i + 4), vmax)));
  }
  for (; i + 4 <= n; i += 4) {
    acc0 = vaddq_f32(acc0, fastExp4(vsubq_f32(vld1q_f32(logits + i), vmax)));
  }
  sum = vaddvq_f32(vaddq_f32(acc0, acc1));
#endif
  for (; i < n; ++i) {
    sum += std::exp(logits[i] - max_val);
  }
  return sum;
}

inline void softmaxInplace(float* scores, int n) {
  if (n <= 0) return;
  const float max_score = maxF32(scores, n);
  int i = 0;
  float sum_exp = 0.0f;
#if defined(__aarch64__)
  const float32x4_t vmax = vdupq_n_f32(max_score);
  float32x4_t acc0 = vdupq_n_f32(0.0f);
  for (; i + 4 <= n; i += 4) {
    float32x4_t e = fastExp4(vsubq_f32(vld1q_f32(scores + i), vmax));
    vst1q_f32(scores + i, e);
    acc0 = vaddq_f32(acc0, e);
  }
  sum_exp = vaddvq_f32(acc0);
#endif
  for (; i < n; ++i) {
    const float e = std::exp(scores[i] - max_score);
    scores[i] = e;
    sum_exp += e;
  }
  const float inv_sum = (sum_exp > 0.0f) ? (1.0f / sum_exp) : 0.0f;
  i = 0;
#if defined(__aarch64__)
  const float32x4_t vinv = vdupq_n_f32(inv_sum);
  for (; i + 4 <= n; i += 4) {
    vst1q_f32(scores + i, vmulq_f32(vld1q_f32(scores + i), vinv));
  }
#endif
  for (; i < n; ++i) {
    scores[i] *= inv_sum;
  }
}

bool parseTensorView(
    const JsonValue& hdr,
    const std::string& name,
    const uint8_t* data_base,
    size_t data_region_size,
    TensorView& out) {
  const JsonValue* entry = hdr.get(name);
  if (!entry || entry->type != JsonValue::Type::kObject) return false;
  const JsonValue* dtype_v = entry->get("dtype");
  const JsonValue* shape_v = entry->get("shape");
  const JsonValue* offsets_v = entry->get("data_offsets");
  if (!dtype_v || dtype_v->type != JsonValue::Type::kString ||
      !shape_v || shape_v->type != JsonValue::Type::kArray ||
      !offsets_v || offsets_v->type != JsonValue::Type::kArray ||
      offsets_v->arr_val.size() != 2) {
    return false;
  }

  size_t elem_bytes = 0;
  if (dtype_v->str_val == "F32") {
    out.dtype = TensorDType::kF32;
    elem_bytes = 4;
  } else if (dtype_v->str_val == "F16") {
    out.dtype = TensorDType::kF16;
    elem_bytes = 2;
  } else if (dtype_v->str_val == "I8") {
    out.dtype = TensorDType::kI8;
    elem_bytes = 1;
  } else {
    return false;
  }

  size_t rows = 1;
  size_t cols = 1;
  if (shape_v->arr_val.size() == 1) {
    rows = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[0].int_val));
    cols = 1;
  } else if (shape_v->arr_val.size() == 2) {
    rows = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[0].int_val));
    cols = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[1].int_val));
  } else {
    return false;
  }

  int64_t start_i = offsets_v->arr_val[0].int_val;
  int64_t end_i = offsets_v->arr_val[1].int_val;
  if (start_i < 0 || end_i < start_i) return false;
  size_t start = static_cast<size_t>(start_i);
  size_t end = static_cast<size_t>(end_i);
  if (end > data_region_size) return false;
  size_t expected_bytes = rows * cols * elem_bytes;
  if (end - start != expected_bytes) return false;

  out.data = data_base + start;
  out.rows = rows;
  out.cols = cols;
  out.byte_size = expected_bytes;
  return true;
}

bool parseF32Vector(
    const JsonValue& hdr,
    const std::string& name,
    const uint8_t* data_base,
    size_t data_region_size,
    size_t expected_len,
    const float*& out_ptr) {
  TensorView tv;
  if (!parseTensorView(hdr, name, data_base, data_region_size, tv)) return false;
  if (tv.dtype != TensorDType::kF32 || tv.rows * tv.cols != expected_len) return false;
  out_ptr = reinterpret_cast<const float*>(tv.data);
  return true;
}

bool parseLinearLayer(
    const JsonValue& hdr,
    const std::string& prefix,
    const uint8_t* data_base,
    size_t data_region_size,
    size_t expected_rows,
    size_t expected_cols,
    LinearLayer& out) {
  if (!parseTensorView(hdr, prefix + ".weight", data_base, data_region_size, out.weight)) {
    return false;
  }
  if (out.weight.rows != expected_rows || out.weight.cols != expected_cols) {
    return false;
  }
  out.scale = nullptr;
  if (out.weight.dtype == TensorDType::kI8) {
    if (!parseF32Vector(hdr, prefix + ".weight.scale", data_base, data_region_size,
                        expected_rows, out.scale)) {
      return false;
    }
  }
  out.bias = nullptr;
  if (hdr.get(prefix + ".bias") != nullptr) {
    if (!parseF32Vector(hdr, prefix + ".bias", data_base, data_region_size,
                        expected_rows, out.bias)) {
      return false;
    }
  }
  return true;
}

}  // namespace

// ============================================================================
// Lightweight zero-allocation persistent thread pool (2-4 threads, spin -> wait)
// ============================================================================
class NeuralReranker::MiniThreadPool {
 public:
  MiniThreadPool() = default;
  ~MiniThreadPool() { Shutdown(); }

  void EnsureStarted(int desired_total_threads) {
    std::lock_guard<std::mutex> lock(init_mutex_);
    if (started_) return;
    const int total = std::max(1, std::min(4, desired_total_threads));
    total_threads_ = total;
    const int num_workers = total - 1;
    if (num_workers > 0) {
      stop_.store(false, std::memory_order_release);
      sleeping_workers_.store(0, std::memory_order_release);
      active_threads_.store(1, std::memory_order_release);
      remaining_workers_.store(0, std::memory_order_release);
      current_fn_ = nullptr;
      current_fn_ctx_ = nullptr;
      const uint64_t initial_gen = generation_.load(std::memory_order_acquire);
      workers_.reserve(static_cast<size_t>(num_workers));
      for (int w = 0; w < num_workers; ++w) {
        workers_.emplace_back([this, w, initial_gen]() { WorkerLoop(w + 1, initial_gen); });
      }
    }
    started_ = true;
  }

  void Shutdown() {
    std::lock_guard<std::mutex> lock(init_mutex_);
    if (!started_) return;
    {
      std::lock_guard<std::mutex> lk(wait_mutex_);
      stop_.store(true, std::memory_order_release);
      generation_.fetch_add(1, std::memory_order_seq_cst);
    }
    cv_.notify_all();
    for (auto& t : workers_) {
      if (t.joinable()) t.join();
    }
    workers_.clear();
    stop_.store(false, std::memory_order_release);
    generation_.store(0, std::memory_order_release);
    sleeping_workers_.store(0, std::memory_order_release);
    active_threads_.store(1, std::memory_order_release);
    remaining_workers_.store(0, std::memory_order_release);
    current_fn_ = nullptr;
    current_fn_ctx_ = nullptr;
    started_ = false;
    total_threads_ = 1;
  }

  int TotalThreads() const noexcept { return total_threads_; }

  // Zero-allocation synchronous parallel dispatch (caller participates as tid=0).
  // Every worker completes each generation before ParallelFor returns, preventing generation skew.
  template <typename Fn>
  void ParallelFor(int max_tasks, Fn&& fn) {
    const int n_threads = std::min(total_threads_, max_tasks);
    if (n_threads <= 1 || workers_.empty()) {
      fn(0, 1);
      return;
    }
    using FnType = std::remove_reference_t<Fn>;
    current_fn_ctx_ = static_cast<void*>(&fn);
    current_fn_ = [](void* ctx, int tid, int nt) {
      (*static_cast<FnType*>(ctx))(tid, nt);
    };
    active_threads_.store(n_threads, std::memory_order_relaxed);
    remaining_workers_.store(static_cast<int>(workers_.size()), std::memory_order_release);

    const uint64_t next_gen = generation_.load(std::memory_order_relaxed) + 1;
    // Dekker seq_cst pair with WorkerLoop's sleeping_workers_ increment + generation_ check
    generation_.store(next_gen, std::memory_order_seq_cst);
    if (sleeping_workers_.load(std::memory_order_seq_cst) > 0) {
      std::lock_guard<std::mutex> lk(wait_mutex_);
      cv_.notify_all();
    }

    fn(0, n_threads);

    while (remaining_workers_.load(std::memory_order_acquire) > 0) {
      cpuRelax();
    }
    current_fn_ = nullptr;
    current_fn_ctx_ = nullptr;
  }

 private:
  void WorkerLoop(int tid, uint64_t initial_gen) {
    uint64_t seen_gen = initial_gen;
    for (;;) {
      uint64_t cur_gen = generation_.load(std::memory_order_acquire);
      if (cur_gen == seen_gen && !stop_.load(std::memory_order_acquire)) {
        const auto spin_deadline =
            std::chrono::steady_clock::now() + std::chrono::microseconds(20);
        int iter = 0;
        while ((cur_gen = generation_.load(std::memory_order_acquire)) == seen_gen &&
               !stop_.load(std::memory_order_acquire)) {
          cpuRelax();
          if ((++iter & 63) == 0 &&
              std::chrono::steady_clock::now() >= spin_deadline) {
            break;
          }
        }
      }
      if (cur_gen == seen_gen && !stop_.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> lk(wait_mutex_);
        sleeping_workers_.fetch_add(1, std::memory_order_seq_cst);
        cv_.wait(lk, [&]() {
          return generation_.load(std::memory_order_seq_cst) != seen_gen ||
                 stop_.load(std::memory_order_acquire);
        });
        sleeping_workers_.fetch_sub(1, std::memory_order_acq_rel);
        cur_gen = generation_.load(std::memory_order_acquire);
      }
      if (stop_.load(std::memory_order_acquire)) {
        return;
      }
      seen_gen = cur_gen;
      const int n_threads = active_threads_.load(std::memory_order_acquire);
      if (tid < n_threads && current_fn_ != nullptr) {
        current_fn_(current_fn_ctx_, tid, n_threads);
      }
      remaining_workers_.fetch_sub(1, std::memory_order_release);
    }
  }

  std::mutex init_mutex_;
  bool started_ = false;
  int total_threads_ = 1;
  std::vector<std::thread> workers_;

  std::mutex wait_mutex_;
  std::condition_variable cv_;
  std::atomic<bool> stop_{false};
  std::atomic<uint64_t> generation_{0};
  std::atomic<int> sleeping_workers_{0};
  std::atomic<int> active_threads_{1};
  std::atomic<int> remaining_workers_{0};
  void (*current_fn_)(void*, int, int) = nullptr;
  void* current_fn_ctx_ = nullptr;
};

NeuralReranker::NeuralReranker() : thread_pool_(std::make_unique<MiniThreadPool>()) {}

NeuralReranker::~NeuralReranker() {
  Unload();
}

bool NeuralReranker::IsLoaded() const {
  return loaded_.load(std::memory_order_acquire);
}

std::vector<uint8_t> NeuralReranker::CopyBmpVocabMask() const {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!loaded_.load(std::memory_order_acquire) ||
      bmp_vocab_mask_.size() != kBmpVocabMaskBytes) {
    return {};
  }
  return bmp_vocab_mask_;
}

void NeuralReranker::CancelPending(bool clear_prefix) noexcept {
  if (clear_prefix) {
    session_gen_.fetch_add(1, std::memory_order_acq_rel);
  }
  cancel_gen_.fetch_add(1, std::memory_order_acq_rel);
}

void NeuralReranker::SetPrefixReuseEnabled(bool enabled) noexcept {
  const bool prev = prefix_reuse_enabled_.exchange(enabled, std::memory_order_acq_rel);
  if (prev != enabled) {
    session_gen_.fetch_add(1, std::memory_order_acq_rel);
  }
}

bool NeuralReranker::IsPrefixReuseEnabled() const noexcept {
  return prefix_reuse_enabled_.load(std::memory_order_acquire);
}

void NeuralReranker::SetStepExactLogZEnabled(bool enabled) noexcept {
  step_exact_logz_enabled_.store(enabled, std::memory_order_release);
}

bool NeuralReranker::IsStepExactLogZEnabled() const noexcept {
  return step_exact_logz_enabled_.load(std::memory_order_acquire);
}

NeuralReranker::RequestSnapshot NeuralReranker::CaptureRequestSnapshot() const noexcept {
  RequestSnapshot snap;
  // Load cancel_gen_ before session_gen_ to pair with CancelPending's write order
  // (session_gen_ then cancel_gen_), ensuring any observed cancel_gen_ sees its session_gen_.
  snap.cancel_gen = cancel_gen_.load(std::memory_order_acquire);
  snap.session_gen = session_gen_.load(std::memory_order_acquire);
  return snap;
}

bool NeuralReranker::IsRequestStale(const RequestSnapshot& snap) const noexcept {
  return cancel_gen_.load(std::memory_order_acquire) != snap.cancel_gen ||
         session_gen_.load(std::memory_order_acquire) != snap.session_gen;
}

bool NeuralReranker::IsRequestStale(const RequestSnapshot* snap) const noexcept {
  return snap != nullptr && IsRequestStale(*snap);
}

void NeuralReranker::InvalidateCandidateCacheLocked() {
  cand_trie_prefix_ids_.clear();
  cand_trie_levels_.clear();
  cand_trie_node_count_ = 0;
}

void NeuralReranker::InvalidateDependentCachesLocked() {
  InvalidateCandidateCacheLocked();
  cached_prefix_log_z_valid_ = false;
  cached_prefix_log_z_ = 0.0f;
  beam_cache_prefix_ids_.clear();
  beam_levels_.clear();
}

void NeuralReranker::InvalidateAllCachesLocked() {
  cached_prefix_ids_.clear();
  InvalidateDependentCachesLocked();
}

void NeuralReranker::SyncSessionLocked() {
  const uint64_t cur_session = session_gen_.load(std::memory_order_acquire);
  if (cur_session != applied_session_gen_) {
    InvalidateAllCachesLocked();
    applied_session_gen_ = cur_session;
  }
}

void NeuralReranker::Unload() {
  CancelPending(true);
  std::lock_guard<std::mutex> lock(mutex_);
  UnloadLocked();
  if (thread_pool_) {
    thread_pool_->Shutdown();
  }
}

void NeuralReranker::UnloadLocked() {
  loaded_.store(false, std::memory_order_release);
  applied_session_gen_ = session_gen_.load(std::memory_order_acquire);
  loaded_path_.clear();
  cfg_ = NeuralModelConfig{};
  head_dim_ = 0;
  ffn_dim_ = 0;
  bos_id_ = 2;
  unk_id_ = 1;
  cp_to_id_.clear();
  clearAndShrink(id_to_utf8_);
  clearAndShrink(bmp_vocab_mask_);
  clearAndShrink(blocks_);
  clearAndShrink(k_cache_);
  clearAndShrink(v_cache_);
  clearAndShrink(cached_prefix_ids_);
  clearAndShrink(cached_prefix_hidden_);
  cached_prefix_log_z_valid_ = false;
  cached_prefix_log_z_ = 0.0f;
  clearAndShrink(cand_trie_prefix_ids_);
  clearAndShrink(cand_trie_levels_);
  cand_trie_node_count_ = 0;
  clearAndShrink(beam_cache_prefix_ids_);
  clearAndShrink(beam_levels_);

  clearAndShrink(scratch_x_);
  clearAndShrink(scratch_y_);
  clearAndShrink(scratch_qkv_);
  clearAndShrink(scratch_attn_);
  clearAndShrink(scratch_att_scores_);
  clearAndShrink(scratch_ffn_);
  clearAndShrink(scratch_tok_row_);
  for (int b = 0; b < 4; ++b) {
    clearAndShrink(batch_x_[b]);
    clearAndShrink(batch_y_[b]);
    clearAndShrink(batch_qkv_[b]);
    clearAndShrink(batch_attn_[b]);
    clearAndShrink(batch_ffn_[b]);
    clearAndShrink(q8_hi_[b]);
    clearAndShrink(q8_lo_[b]);
  }

  tok_w_ = TensorView{};
  tok_scale_ = nullptr;
  pos_w_ = TensorView{};
  ln_f_w_ = nullptr;
  ln_f_b_ = nullptr;

#if !defined(_WIN32)
  if (mapped_ptr_ != nullptr && mapped_size_ > 0) {
    munmap(const_cast<uint8_t*>(mapped_ptr_), mapped_size_);
  }
  if (mapped_fd_ >= 0) {
    close(mapped_fd_);
  }
#endif
  mapped_ptr_ = nullptr;
  mapped_size_ = 0;
  mapped_fd_ = -1;
  clearAndShrink(fallback_buf_);
}

bool NeuralReranker::Load(const std::string& file_path, std::string* error_out) {
  CancelPending(true);
  std::lock_guard<std::mutex> lock(mutex_);
  if (loaded_.load(std::memory_order_relaxed) && loaded_path_ == file_path) {
    SyncSessionLocked();
    return true;
  }
  UnloadLocked();

  auto fail = [&](const std::string& msg) {
    UnloadLocked();
    if (error_out) *error_out = msg;
    return false;
  };

#if !defined(_WIN32)
  int fd = open(file_path.c_str(), O_RDONLY);
  if (fd < 0) return fail("Cannot open model file: " + file_path);
  struct stat st{};
  if (fstat(fd, &st) != 0 || st.st_size < 16) {
    close(fd);
    return fail("Invalid model file size");
  }
  size_t file_size = static_cast<size_t>(st.st_size);
  void* ptr = mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
  if (ptr == MAP_FAILED) {
    close(fd);
    return fail("mmap failed for model file");
  }
  mapped_fd_ = fd;
  mapped_ptr_ = static_cast<const uint8_t*>(ptr);
  mapped_size_ = file_size;
#else
  std::ifstream ifs(file_path, std::ios::binary | std::ios::ate);
  if (!ifs.is_open()) return fail("Cannot open model file: " + file_path);
  std::streamsize sz = ifs.tellg();
  if (sz < 16) return fail("Invalid model file size");
  ifs.seekg(0, std::ios::beg);
  fallback_buf_.resize(static_cast<size_t>(sz));
  if (!ifs.read(reinterpret_cast<char*>(fallback_buf_.data()), sz)) {
    return fail("Failed reading model file");
  }
  mapped_ptr_ = fallback_buf_.data();
  mapped_size_ = fallback_buf_.size();
#endif

  uint64_t hdr_len = 0;
  std::memcpy(&hdr_len, mapped_ptr_, sizeof(hdr_len));
  if (hdr_len < 2 || hdr_len > 32ULL * 1024ULL * 1024ULL || 8ULL + hdr_len >= mapped_size_) {
    return fail("Corrupt safetensors header length");
  }

  JsonValue hdr;
  {
    JsonParser parser(reinterpret_cast<const char*>(mapped_ptr_ + 8), static_cast<size_t>(hdr_len));
    if (!parser.parse(hdr) || hdr.type != JsonValue::Type::kObject) {
      return fail("Failed to parse safetensors header JSON");
    }
  }

  const JsonValue* meta = hdr.get("__metadata__");
  if (!meta || meta->type != JsonValue::Type::kObject) {
    return fail("Missing safetensors __metadata__");
  }
  const JsonValue* format_v = meta->get("format");
  if (!format_v || format_v->type != JsonValue::Type::kString ||
      format_v->str_val != "chinese-ime-lm") {
    return fail("Unsupported safetensors format (expected chinese-ime-lm)");
  }

  const JsonValue* config_str = meta->get("config");
  const JsonValue* vocab_str = meta->get("vocab");
  if (!config_str || config_str->type != JsonValue::Type::kString ||
      !vocab_str || vocab_str->type != JsonValue::Type::kString) {
    return fail("Missing config or vocab in __metadata__");
  }

  JsonValue cfg_json;
  {
    JsonParser p(config_str->str_val.data(), config_str->str_val.size());
    if (!p.parse(cfg_json) || cfg_json.type != JsonValue::Type::kObject) {
      return fail("Invalid config JSON in __metadata__");
    }
  }
  auto readInt = [&](const char* k, int def_val) -> int {
    const JsonValue* v = cfg_json.get(k);
    return (v && v->type == JsonValue::Type::kNumber) ? static_cast<int>(v->int_val) : def_val;
  };
  auto readBool = [&](const char* k, bool def_val) -> bool {
    const JsonValue* v = cfg_json.get(k);
    return (v && v->type == JsonValue::Type::kBool) ? v->bool_val : def_val;
  };

  cfg_.vocab = readInt("vocab", 0);
  cfg_.n_layer = readInt("n_layer", 0);
  cfg_.n_head = readInt("n_head", 0);
  cfg_.n_embd = readInt("n_embd", 0);
  cfg_.context = readInt("context", 256);
  cfg_.context_chars = readInt("context_chars", 64);
  cfg_.gelu_tanh = readBool("gelu_tanh", true);
  cfg_.self_normalized = readBool("self_normalized", true);

  if (cfg_.vocab <= 4 || cfg_.n_layer <= 0 || cfg_.n_layer > 32 ||
      cfg_.n_head <= 0 || cfg_.n_embd <= 0 || (cfg_.n_embd % cfg_.n_head) != 0 ||
      cfg_.context <= 8 || cfg_.context > 1024) {
    return fail("Unsupported model architecture hyperparameters");
  }
  head_dim_ = cfg_.n_embd / cfg_.n_head;
  ffn_dim_ = cfg_.n_embd * 4;

  // Parse vocab array
  JsonValue vocab_json;
  {
    JsonParser p(vocab_str->str_val.data(), vocab_str->str_val.size());
    if (!p.parse(vocab_json) || vocab_json.type != JsonValue::Type::kArray ||
        static_cast<int>(vocab_json.arr_val.size()) != cfg_.vocab) {
      return fail("Invalid vocab JSON in __metadata__");
    }
  }
  cp_to_id_.reserve(static_cast<size_t>(cfg_.vocab) * 2);
  id_to_utf8_.assign(static_cast<size_t>(cfg_.vocab), "");
  bos_id_ = 2;
  unk_id_ = 1;
  for (int i = 0; i < cfg_.vocab; ++i) {
    const auto& elem = vocab_json.arr_val[i];
    if (elem.type != JsonValue::Type::kString) continue;
    const std::string& tok = elem.str_val;
    id_to_utf8_[static_cast<size_t>(i)] = tok;
    if (tok == "<bos>") {
      bos_id_ = i;
    } else if (tok == "<unk>") {
      unk_id_ = i;
    } else {
      uint32_t cp = 0;
      if (decodeSingleUtf8Codepoint(tok, &cp)) {
        cp_to_id_.emplace(cp, i);
      }
    }
  }

  const uint8_t* data_base = mapped_ptr_ + 8 + static_cast<size_t>(hdr_len);
  const size_t data_region = mapped_size_ - (8 + static_cast<size_t>(hdr_len));

  // Resolve top-level tensors
  if (!parseTensorView(hdr, "tok.weight", data_base, data_region, tok_w_) ||
      tok_w_.rows != static_cast<size_t>(cfg_.vocab) ||
      tok_w_.cols != static_cast<size_t>(cfg_.n_embd)) {
    return fail("Invalid tok.weight tensor");
  }
  if (tok_w_.dtype == TensorDType::kI8) {
    if (!parseF32Vector(hdr, "tok.weight.scale", data_base, data_region,
                        static_cast<size_t>(cfg_.vocab), tok_scale_)) {
      return fail("Missing tok.weight.scale for int8 tok.weight");
    }
  }
  if (!parseTensorView(hdr, "pos.weight", data_base, data_region, pos_w_) ||
      pos_w_.rows != static_cast<size_t>(cfg_.context) ||
      pos_w_.cols != static_cast<size_t>(cfg_.n_embd)) {
    return fail("Invalid pos.weight tensor");
  }
  if (pos_w_.dtype == TensorDType::kI8) {
    return fail("Unsupported I8 dtype for pos.weight");
  }
  if (!parseF32Vector(hdr, "ln_f.weight", data_base, data_region,
                      static_cast<size_t>(cfg_.n_embd), ln_f_w_) ||
      !parseF32Vector(hdr, "ln_f.bias", data_base, data_region,
                      static_cast<size_t>(cfg_.n_embd), ln_f_b_)) {
    return fail("Invalid ln_f tensors");
  }

  // Resolve transformer blocks
  blocks_.resize(static_cast<size_t>(cfg_.n_layer));
  for (int l = 0; l < cfg_.n_layer; ++l) {
    std::string prefix = "blocks." + std::to_string(l);
    auto& blk = blocks_[static_cast<size_t>(l)];
    if (!parseF32Vector(hdr, prefix + ".ln1.weight", data_base, data_region,
                        static_cast<size_t>(cfg_.n_embd), blk.ln1_w) ||
        !parseF32Vector(hdr, prefix + ".ln1.bias", data_base, data_region,
                        static_cast<size_t>(cfg_.n_embd), blk.ln1_b) ||
        !parseLinearLayer(hdr, prefix + ".qkv", data_base, data_region,
                          static_cast<size_t>(cfg_.n_embd * 3), static_cast<size_t>(cfg_.n_embd), blk.qkv) ||
        !parseLinearLayer(hdr, prefix + ".proj", data_base, data_region,
                          static_cast<size_t>(cfg_.n_embd), static_cast<size_t>(cfg_.n_embd), blk.proj) ||
        !parseF32Vector(hdr, prefix + ".ln2.weight", data_base, data_region,
                        static_cast<size_t>(cfg_.n_embd), blk.ln2_w) ||
        !parseF32Vector(hdr, prefix + ".ln2.bias", data_base, data_region,
                        static_cast<size_t>(cfg_.n_embd), blk.ln2_b) ||
        !parseLinearLayer(hdr, prefix + ".fc", data_base, data_region,
                          static_cast<size_t>(ffn_dim_), static_cast<size_t>(cfg_.n_embd), blk.fc) ||
        !parseLinearLayer(hdr, prefix + ".out", data_base, data_region,
                          static_cast<size_t>(cfg_.n_embd), static_cast<size_t>(ffn_dim_), blk.out)) {
      return fail("Invalid tensor layout in " + prefix);
    }
  }

  // Pre-allocate KV-cache and scratch buffers
  k_cache_.assign(static_cast<size_t>(cfg_.n_layer),
                  std::vector<float>(static_cast<size_t>(cfg_.context) * cfg_.n_embd, 0.0f));
  v_cache_.assign(static_cast<size_t>(cfg_.n_layer),
                  std::vector<float>(static_cast<size_t>(cfg_.context) * cfg_.n_embd, 0.0f));
  cached_prefix_ids_.clear();
  cached_prefix_hidden_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  cand_trie_prefix_ids_.clear();
  cand_trie_levels_.clear();
  cand_trie_node_count_ = 0;

  scratch_x_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_y_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_qkv_.assign(static_cast<size_t>(cfg_.n_embd * 3), 0.0f);
  scratch_attn_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_att_scores_.assign(static_cast<size_t>(cfg_.context), 0.0f);
  scratch_ffn_.assign(static_cast<size_t>(ffn_dim_), 0.0f);
  scratch_tok_row_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);

  const size_t max_q8_cols = static_cast<size_t>(std::max(cfg_.n_embd, ffn_dim_));
  for (int b = 0; b < 4; ++b) {
    batch_x_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_y_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_qkv_[b].assign(static_cast<size_t>(cfg_.n_embd * 3), 0.0f);
    batch_attn_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_ffn_[b].assign(static_cast<size_t>(ffn_dim_), 0.0f);
    q8_hi_[b].assign(max_q8_cols, 0);
    q8_lo_[b].assign(max_q8_cols, 0);
  }

  bmp_vocab_mask_.assign(kBmpVocabMaskBytes, 0u);
  for (const auto& entry : cp_to_id_) {
    const uint32_t cp = entry.first;
    if (cp <= 0xFFFFu) {
      bmp_vocab_mask_[cp >> 3] |= static_cast<uint8_t>(1u << (cp & 7u));
    }
  }

  if (thread_pool_) {
    thread_pool_->EnsureStarted(defaultPoolThreads());
  }

  applied_session_gen_ = session_gen_.load(std::memory_order_acquire);
  loaded_path_ = file_path;
  loaded_.store(true, std::memory_order_release);
  return true;
}

void NeuralReranker::EncodeUtf8ToIds(const std::string& text, std::vector<int32_t>& out_ids) const {
  out_ids.clear();
  const auto* p = reinterpret_cast<const uint8_t*>(text.data());
  const size_t len = text.size();
  size_t i = 0;
  while (i < len) {
    uint32_t cp = 0;
    if (p[i] < 0x80u) {
      cp = p[i];
      i += 1;
    } else if ((p[i] & 0xE0u) == 0xC0u && i + 1 < len && isUtf8Cont(p[i + 1])) {
      cp = ((p[i] & 0x1Fu) << 6) | (p[i + 1] & 0x3Fu);
      if (cp < 0x80u) {
        i += 1;
        out_ids.push_back(unk_id_);
        continue;
      }
      i += 2;
    } else if ((p[i] & 0xF0u) == 0xE0u && i + 2 < len &&
               isUtf8Cont(p[i + 1]) && isUtf8Cont(p[i + 2])) {
      cp = ((p[i] & 0x0Fu) << 12) | ((p[i + 1] & 0x3Fu) << 6) | (p[i + 2] & 0x3Fu);
      if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) {
        i += 1;
        out_ids.push_back(unk_id_);
        continue;
      }
      i += 3;
    } else if ((p[i] & 0xF8u) == 0xF0u && i + 3 < len &&
               isUtf8Cont(p[i + 1]) && isUtf8Cont(p[i + 2]) && isUtf8Cont(p[i + 3])) {
      cp = ((p[i] & 0x07u) << 18) | ((p[i + 1] & 0x3Fu) << 12) |
           ((p[i + 2] & 0x3Fu) << 6) | (p[i + 3] & 0x3Fu);
      if (cp < 0x10000u || cp > 0x10FFFFu) {
        i += 1;
        out_ids.push_back(unk_id_);
        continue;
      }
      i += 4;
    } else {
      i += 1;
      out_ids.push_back(unk_id_);
      continue;
    }
    auto it = cp_to_id_.find(cp);
    out_ids.push_back(it != cp_to_id_.end() ? it->second : unk_id_);
  }
}

void NeuralReranker::DequantTokenRow(int32_t token_id, float* out_vec) const {
  const int32_t safe_id = (token_id >= 0 && token_id < cfg_.vocab) ? token_id : unk_id_;
  const size_t embd = static_cast<size_t>(cfg_.n_embd);
  if (tok_w_.dtype == TensorDType::kI8) {
    const int8_t* row = reinterpret_cast<const int8_t*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    const float sc = tok_scale_[safe_id];
    size_t i = 0;
#if defined(__aarch64__)
    const float32x4_t vsc = vdupq_n_f32(sc);
    for (; i + 16 <= embd; i += 16) {
      int8x16_t r8 = vld1q_s8(row + i);
      int16x8_t lo = vmovl_s8(vget_low_s8(r8));
      int16x8_t hi = vmovl_s8(vget_high_s8(r8));
      vst1q_f32(out_vec + i + 0, vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo))), vsc));
      vst1q_f32(out_vec + i + 4, vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo))), vsc));
      vst1q_f32(out_vec + i + 8, vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi))), vsc));
      vst1q_f32(out_vec + i + 12, vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi))), vsc));
    }
#endif
    for (; i < embd; ++i) {
      out_vec[i] = static_cast<float>(row[i]) * sc;
    }
  } else if (tok_w_.dtype == TensorDType::kF16) {
    const uint16_t* row = reinterpret_cast<const uint16_t*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    for (size_t i = 0; i < embd; ++i) {
      out_vec[i] = fp16ToFp32(row[i]);
    }
  } else {
    const float* row = reinterpret_cast<const float*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    std::memcpy(out_vec, row, embd * sizeof(float));
  }
}

void NeuralReranker::ApplyLinear(
    const LinearLayer& layer,
    const float* input,
    float* output,
    const RequestSnapshot* snapshot) const {
  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  if (rows == 0 || cols == 0) return;

  const bool use_parallel =
      thread_pool_ && thread_pool_->TotalThreads() > 1 && rows >= 1024 && rows * cols >= 262144;

  if (layer.weight.dtype == TensorDType::kI8) {
    const int8_t* w_base = reinterpret_cast<const int8_t*>(layer.weight.data);
#if defined(__aarch64__)
    if (cpuSupportsDotProd() && cols >= 16) {
      float s_hi = 0.0f, s_lo = 0.0f;
      quantizeF32ToDualQ8(input, cols, q8_hi_[0].data(), q8_lo_[0].data(), s_hi, s_lo);
      const int8_t* xh = q8_hi_[0].data();
      const int8_t* xl = q8_lo_[0].data();
      auto runSlice = [&](size_t r_begin, size_t r_end) {
        if (snapshot == nullptr) {
          gemvI8DualQ8SdotRange(w_base, layer.scale, layer.bias, input, xh, xl, s_hi, s_lo, cols, r_begin, r_end, output);
          return;
        }
        for (size_t rb = r_begin; rb < r_end; rb += 256) {
          if (IsRequestStale(snapshot)) return;
          gemvI8DualQ8SdotRange(
              w_base, layer.scale, layer.bias, input, xh, xl, s_hi, s_lo, cols, rb, std::min(r_end, rb + 256), output);
        }
      };
      if (use_parallel) {
        thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
          const size_t chunk = (((rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt)) + 3u) & ~size_t(3u);
          const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
          const size_t r_end = std::min(rows, r_begin + chunk);
          if (r_begin < r_end) runSlice(r_begin, r_end);
        });
      } else {
        runSlice(0, rows);
      }
      return;
    }
#endif
    auto runNeonSlice = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float val = dotI8F32(w_base + r * cols, input, cols) * layer.scale[r];
        if (layer.bias) val += layer.bias[r];
        output[r] = val;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (((rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt)) + 3u) & ~size_t(3u);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runNeonSlice(r_begin, r_end);
      });
    } else {
      runNeonSlice(0, rows);
    }
  } else if (layer.weight.dtype == TensorDType::kF16) {
    const uint16_t* w_base = reinterpret_cast<const uint16_t*>(layer.weight.data);
    auto runF16Slice = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float val = dotF16F32(w_base + r * cols, input, cols);
        if (layer.bias) val += layer.bias[r];
        output[r] = val;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runF16Slice(r_begin, r_end);
      });
    } else {
      runF16Slice(0, rows);
    }
  } else {
    const float* w_base = reinterpret_cast<const float*>(layer.weight.data);
    auto runF32Slice = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float val = dotF32(w_base + r * cols, input, cols);
        if (layer.bias) val += layer.bias[r];
        output[r] = val;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runF32Slice(r_begin, r_end);
      });
    } else {
      runF32Slice(0, rows);
    }
  }
}

void NeuralReranker::ApplyLinearBatch(
    const LinearLayer& layer,
    const float* const* inputs,
    float* const* outputs,
    int batch,
    const RequestSnapshot* snapshot) const {
  if (batch <= 0) return;
  if (batch == 1) {
    ApplyLinear(layer, inputs[0], outputs[0], snapshot);
    return;
  }
  if (batch > 4) {
    for (int off = 0; off < batch; off += 4) {
      if (IsRequestStale(snapshot)) return;
      ApplyLinearBatch(layer, inputs + off, outputs + off, std::min(4, batch - off), snapshot);
    }
    return;
  }

  // Pad batch == 2 and batch == 3 onto the 4-way kernel so weight rows are read only once.
  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  if (rows == 0 || cols == 0) return;

  const float* x0 = inputs[0];
  const float* x1 = inputs[1];
  const float* x2 = (batch >= 3) ? inputs[2] : inputs[batch - 1];
  const float* x3 = (batch >= 4) ? inputs[3] : inputs[batch - 1];
  float* y0 = outputs[0];
  float* y1 = outputs[1];
  float* y2 = (batch >= 3) ? outputs[2] : nullptr;
  float* y3 = (batch >= 4) ? outputs[3] : nullptr;

  const bool use_parallel =
      thread_pool_ && thread_pool_->TotalThreads() > 1 && rows >= 1024;

  if (layer.weight.dtype == TensorDType::kI8) {
    const int8_t* w_base = reinterpret_cast<const int8_t*>(layer.weight.data);
#if defined(__aarch64__)
    if (cpuSupportsDotProd() && cols >= 16) {
      float s_hi[4] = {0.0f, 0.0f, 0.0f, 0.0f};
      float s_lo[4] = {0.0f, 0.0f, 0.0f, 0.0f};
      quantizeF32ToDualQ8(x0, cols, q8_hi_[0].data(), q8_lo_[0].data(), s_hi[0], s_lo[0]);
      quantizeF32ToDualQ8(x1, cols, q8_hi_[1].data(), q8_lo_[1].data(), s_hi[1], s_lo[1]);
      if (batch >= 3) {
        quantizeF32ToDualQ8(x2, cols, q8_hi_[2].data(), q8_lo_[2].data(), s_hi[2], s_lo[2]);
      } else {
        s_hi[2] = s_hi[batch - 1];
        s_lo[2] = s_lo[batch - 1];
      }
      if (batch >= 4) {
        quantizeF32ToDualQ8(x3, cols, q8_hi_[3].data(), q8_lo_[3].data(), s_hi[3], s_lo[3]);
      } else {
        s_hi[3] = s_hi[batch - 1];
        s_lo[3] = s_lo[batch - 1];
      }
      const int8_t* xh0 = q8_hi_[0].data();
      const int8_t* xh1 = q8_hi_[1].data();
      const int8_t* xh2 = (batch >= 3) ? q8_hi_[2].data() : q8_hi_[batch - 1].data();
      const int8_t* xh3 = (batch >= 4) ? q8_hi_[3].data() : q8_hi_[batch - 1].data();
      const int8_t* xl0 = q8_lo_[0].data();
      const int8_t* xl1 = q8_lo_[1].data();
      const int8_t* xl2 = (batch >= 3) ? q8_lo_[2].data() : q8_lo_[batch - 1].data();
      const int8_t* xl3 = (batch >= 4) ? q8_lo_[3].data() : q8_lo_[batch - 1].data();

      auto dispatchRange = [&](size_t r_begin, size_t r_end) {
        auto runSub = [&](size_t rb, size_t re) {
          if (batch == 4) {
            gemmI8DualQ8x4SdotRange<4>(
                w_base, layer.scale, layer.bias, x0, x1, x2, x3,
                xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, cols, rb, re, y0, y1, y2, y3);
          } else if (batch == 3) {
            gemmI8DualQ8x4SdotRange<3>(
                w_base, layer.scale, layer.bias, x0, x1, x2, x3,
                xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, cols, rb, re, y0, y1, y2, y3);
          } else {
            gemmI8DualQ8x4SdotRange<2>(
                w_base, layer.scale, layer.bias, x0, x1, x2, x3,
                xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, cols, rb, re, y0, y1, y2, y3);
          }
        };
        if (snapshot == nullptr) {
          runSub(r_begin, r_end);
          return;
        }
        for (size_t rb = r_begin; rb < r_end; rb += 256) {
          if (IsRequestStale(snapshot)) return;
          runSub(rb, std::min(r_end, rb + 256));
        }
      };

      if (use_parallel) {
        thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
          const size_t chunk = (((rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt)) + 3u) & ~size_t(3u);
          const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
          const size_t r_end = std::min(rows, r_begin + chunk);
          if (r_begin < r_end) dispatchRange(r_begin, r_end);
        });
      } else {
        dispatchRange(0, rows);
      }
      return;
    }
#endif
    auto runNeonBatch = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
        dotI8F32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
        const float sc = layer.scale[r];
        const float bias = layer.bias ? layer.bias[r] : 0.0f;
        y0[r] = v0 * sc + bias;
        y1[r] = v1 * sc + bias;
        if (batch >= 3) y2[r] = v2 * sc + bias;
        if (batch >= 4) y3[r] = v3 * sc + bias;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (((rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt)) + 3u) & ~size_t(3u);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runNeonBatch(r_begin, r_end);
      });
    } else {
      runNeonBatch(0, rows);
    }
  } else if (layer.weight.dtype == TensorDType::kF16) {
    const uint16_t* w_base = reinterpret_cast<const uint16_t*>(layer.weight.data);
    auto runF16Batch = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
        dotF16F32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
        const float bias = layer.bias ? layer.bias[r] : 0.0f;
        y0[r] = v0 + bias;
        y1[r] = v1 + bias;
        if (batch >= 3) y2[r] = v2 + bias;
        if (batch >= 4) y3[r] = v3 + bias;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runF16Batch(r_begin, r_end);
      });
    } else {
      runF16Batch(0, rows);
    }
  } else {
    const float* w_base = reinterpret_cast<const float*>(layer.weight.data);
    auto runF32Batch = [&](size_t r_begin, size_t r_end) {
      for (size_t r = r_begin; r < r_end; ++r) {
        if (snapshot != nullptr && ((r - r_begin) & 255u) == 0 && IsRequestStale(snapshot)) return;
        float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
        dotF32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
        const float bias = layer.bias ? layer.bias[r] : 0.0f;
        y0[r] = v0 + bias;
        y1[r] = v1 + bias;
        if (batch >= 3) y2[r] = v2 + bias;
        if (batch >= 4) y3[r] = v3 + bias;
      }
    };
    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(rows / 32), [&](int tid, int nt) {
        const size_t chunk = (rows + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt);
        const size_t r_begin = std::min(rows, static_cast<size_t>(tid) * chunk);
        const size_t r_end = std::min(rows, r_begin + chunk);
        if (r_begin < r_end) runF32Batch(r_begin, r_end);
      });
    } else {
      runF32Batch(0, rows);
    }
  }
}

bool NeuralReranker::StepTokenLocked(
    int32_t token_id,
    int pos,
    float* out_ln_f_hidden,
    const RequestSnapshot* snapshot) {
  if (IsRequestStale(snapshot)) {
    return false;
  }
  const int embd = cfg_.n_embd;
  DequantTokenRow(token_id, scratch_x_.data());

  // Add positional embedding pos_w_[pos]
  if (pos_w_.dtype == TensorDType::kF32) {
    const float* p_row = reinterpret_cast<const float*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    addVecF32(scratch_x_.data(), p_row, embd);
  } else if (pos_w_.dtype == TensorDType::kF16) {
    const uint16_t* p_row = reinterpret_cast<const uint16_t*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    for (int i = 0; i < embd; ++i) scratch_x_[i] += fp16ToFp32(p_row[i]);
  }

  const float attn_scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));
  const int seq_len = pos + 1;

  for (int l = 0; l < cfg_.n_layer; ++l) {
    if (IsRequestStale(snapshot)) {
      return false;
    }
    const auto& blk = blocks_[static_cast<size_t>(l)];

    // 1. Pre-LN + QKV projection
    layerNorm(scratch_x_.data(), blk.ln1_w, blk.ln1_b, scratch_y_.data(), embd);
    ApplyLinear(blk.qkv, scratch_y_.data(), scratch_qkv_.data(), snapshot);
    if (IsRequestStale(snapshot)) return false;

    const float* q_all = scratch_qkv_.data();
    const float* k_cur = scratch_qkv_.data() + embd;
    const float* v_cur = scratch_qkv_.data() + embd * 2;

    float* k_layer = k_cache_[static_cast<size_t>(l)].data();
    float* v_layer = v_cache_[static_cast<size_t>(l)].data();
    std::memcpy(k_layer + static_cast<size_t>(pos) * embd, k_cur, static_cast<size_t>(embd) * sizeof(float));
    std::memcpy(v_layer + static_cast<size_t>(pos) * embd, v_cur, static_cast<size_t>(embd) * sizeof(float));

    // 2. Causal Multi-Head Self-Attention (NEON softmax + V-accumulation)
    for (int h = 0; h < cfg_.n_head; ++h) {
      const int h_off = h * head_dim_;
      const float* q_h = q_all + h_off;
      for (int t = 0; t < seq_len; ++t) {
        const float* k_t = k_layer + static_cast<size_t>(t) * embd + h_off;
        scratch_att_scores_[static_cast<size_t>(t)] =
            dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
      }
      softmaxInplace(scratch_att_scores_.data(), seq_len);
      float* out_h = scratch_attn_.data() + h_off;
      std::memset(out_h, 0, static_cast<size_t>(head_dim_) * sizeof(float));
      for (int t = 0; t < seq_len; ++t) {
        const float w_t = scratch_att_scores_[static_cast<size_t>(t)];
        const float* v_t = v_layer + static_cast<size_t>(t) * embd + h_off;
        accumScaledF32(out_h, v_t, w_t, head_dim_);
      }
    }

    // 3. Attention output projection + residual
    ApplyLinear(blk.proj, scratch_attn_.data(), scratch_y_.data(), snapshot);
    addVecF32(scratch_x_.data(), scratch_y_.data(), embd);

    // 4. Pre-LN + FFN (NEON GELU) + residual
    layerNorm(scratch_x_.data(), blk.ln2_w, blk.ln2_b, scratch_y_.data(), embd);
    ApplyLinear(blk.fc, scratch_y_.data(), scratch_ffn_.data(), snapshot);
    if (IsRequestStale(snapshot)) return false;
    geluInplace(scratch_ffn_.data(), ffn_dim_, cfg_.gelu_tanh);
    ApplyLinear(blk.out, scratch_ffn_.data(), scratch_y_.data(), snapshot);
    addVecF32(scratch_x_.data(), scratch_y_.data(), embd);
  }

  if (IsRequestStale(snapshot)) return false;
  // Final LayerNorm (used directly for tied output dot product)
  layerNorm(scratch_x_.data(), ln_f_w_, ln_f_b_, out_ln_f_hidden, embd);
  return true;
}

float NeuralReranker::RawTokenLogitLocked(const float* ln_f_hidden, int32_t safe_id) const {
  const size_t embd = static_cast<size_t>(cfg_.n_embd);
  if (tok_w_.dtype == TensorDType::kI8) {
    const int8_t* row = reinterpret_cast<const int8_t*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    return dotI8F32(row, ln_f_hidden, embd) * tok_scale_[safe_id];
  }
  if (tok_w_.dtype == TensorDType::kF16) {
    const uint16_t* row = reinterpret_cast<const uint16_t*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    return dotF16F32(row, ln_f_hidden, embd);
  }
  const float* row = reinterpret_cast<const float*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
  return dotF32(row, ln_f_hidden, embd);
}

float NeuralReranker::ComputeVocabLogZLocked(const float* ln_f_hidden) const {
  float log_z = 0.0f;
  ComputeVocabLogZCancellableLocked(ln_f_hidden, &log_z, nullptr);
  return log_z;
}

bool NeuralReranker::ComputeVocabLogZCancellableLocked(
    const float* ln_f_hidden,
    float* out_log_z,
    const RequestSnapshot* snapshot) const {
  return ComputeVocabLogZBatchPaddedLocked(&ln_f_hidden, 1, out_log_z, snapshot);
}

bool NeuralReranker::ComputeVocabLogZBatchPaddedLocked(
    const float* const* hiddens,
    int count,
    float* out_log_z,
    const RequestSnapshot* snapshot) const {
  if (count <= 0) return !IsRequestStale(snapshot);
  const size_t total_v = static_cast<size_t>(cfg_.vocab);
  const size_t embd = static_cast<size_t>(cfg_.n_embd);
  if (total_v == 0 || embd == 0) return false;

  const bool use_parallel =
      thread_pool_ && thread_pool_->TotalThreads() > 1 && total_v >= 128;
  constexpr size_t kTile = 256;

  for (int offset = 0; offset < count; offset += 4) {
    if (IsRequestStale(snapshot)) {
      return false;
    }
    const int chunk = std::min(4, count - offset);
    const float* x0 = hiddens[offset + 0];
    const float* x1 = (chunk >= 2) ? hiddens[offset + 1] : x0;
    const float* x2 = (chunk >= 3) ? hiddens[offset + 2] : hiddens[offset + chunk - 1];
    const float* x3 = (chunk >= 4) ? hiddens[offset + 3] : hiddens[offset + chunk - 1];

#if defined(__aarch64__)
    const bool use_sdot = (tok_w_.dtype == TensorDType::kI8) && cpuSupportsDotProd() && embd >= 16;
    float s_hi[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float s_lo[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (use_sdot) {
      quantizeF32ToDualQ8(x0, embd, q8_hi_[0].data(), q8_lo_[0].data(), s_hi[0], s_lo[0]);
      if (chunk >= 2) {
        quantizeF32ToDualQ8(x1, embd, q8_hi_[1].data(), q8_lo_[1].data(), s_hi[1], s_lo[1]);
        if (chunk >= 3) {
          quantizeF32ToDualQ8(x2, embd, q8_hi_[2].data(), q8_lo_[2].data(), s_hi[2], s_lo[2]);
        } else {
          s_hi[2] = s_hi[chunk - 1];
          s_lo[2] = s_lo[chunk - 1];
        }
        if (chunk >= 4) {
          quantizeF32ToDualQ8(x3, embd, q8_hi_[3].data(), q8_lo_[3].data(), s_hi[3], s_lo[3]);
        } else {
          s_hi[3] = s_hi[chunk - 1];
          s_lo[3] = s_lo[chunk - 1];
        }
      }
    }
#endif

    double partial_max[4][4];
    double partial_sum[4][4];
    for (int t = 0; t < 4; ++t) {
      for (int k = 0; k < 4; ++k) {
        partial_max[t][k] = -std::numeric_limits<double>::infinity();
        partial_sum[t][k] = 0.0;
      }
    }
    std::atomic<bool> cancelled{false};
    int used_threads = 1;

    auto workerFn = [&](int tid, int nt) {
      if (tid == 0) used_threads = nt;
      const size_t v_chunk = (((total_v + static_cast<size_t>(nt) - 1) / static_cast<size_t>(nt)) + 3u) & ~size_t(3u);
      const size_t v_begin = std::min(total_v, static_cast<size_t>(tid) * v_chunk);
      const size_t v_end = std::min(total_v, v_begin + v_chunk);
      if (v_begin >= v_end) return;

      double local_max[4] = {
          -std::numeric_limits<double>::infinity(),
          -std::numeric_limits<double>::infinity(),
          -std::numeric_limits<double>::infinity(),
          -std::numeric_limits<double>::infinity()};
      double local_sum[4] = {0.0, 0.0, 0.0, 0.0};
      float tile_logits[4][kTile];

      for (size_t tb = v_begin; tb < v_end; tb += kTile) {
        if (cancelled.load(std::memory_order_relaxed) || IsRequestStale(snapshot)) {
          cancelled.store(true, std::memory_order_relaxed);
          return;
        }
        const size_t te = std::min(v_end, tb + kTile);
        const size_t tlen = te - tb;

        if (tok_w_.dtype == TensorDType::kI8) {
          const int8_t* w_sub = reinterpret_cast<const int8_t*>(tok_w_.data) + tb * embd;
          const float* s_sub = tok_scale_ + tb;
#if defined(__aarch64__)
          if (use_sdot) {
            if (chunk == 1) {
              gemvI8DualQ8SdotRange(
                  w_sub, s_sub, nullptr, x0, q8_hi_[0].data(), q8_lo_[0].data(),
                  s_hi[0], s_lo[0], embd, 0, tlen, tile_logits[0]);
            } else {
              const int8_t* xh0 = q8_hi_[0].data();
              const int8_t* xh1 = q8_hi_[1].data();
              const int8_t* xh2 = (chunk >= 3) ? q8_hi_[2].data() : q8_hi_[chunk - 1].data();
              const int8_t* xh3 = (chunk >= 4) ? q8_hi_[3].data() : q8_hi_[chunk - 1].data();
              const int8_t* xl0 = q8_lo_[0].data();
              const int8_t* xl1 = q8_lo_[1].data();
              const int8_t* xl2 = (chunk >= 3) ? q8_lo_[2].data() : q8_lo_[chunk - 1].data();
              const int8_t* xl3 = (chunk >= 4) ? q8_lo_[3].data() : q8_lo_[chunk - 1].data();
              if (chunk == 4) {
                gemmI8DualQ8x4SdotRange<4>(
                    w_sub, s_sub, nullptr, x0, x1, x2, x3,
                    xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, embd, 0, tlen,
                    tile_logits[0], tile_logits[1], tile_logits[2], tile_logits[3]);
              } else if (chunk == 3) {
                gemmI8DualQ8x4SdotRange<3>(
                    w_sub, s_sub, nullptr, x0, x1, x2, x3,
                    xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, embd, 0, tlen,
                    tile_logits[0], tile_logits[1], tile_logits[2], tile_logits[3]);
              } else {
                gemmI8DualQ8x4SdotRange<2>(
                    w_sub, s_sub, nullptr, x0, x1, x2, x3,
                    xh0, xh1, xh2, xh3, xl0, xl1, xl2, xl3, s_hi, s_lo, embd, 0, tlen,
                    tile_logits[0], tile_logits[1], tile_logits[2], tile_logits[3]);
              }
            }
          } else
#endif
          {
            if (chunk == 1) {
              for (size_t j = 0; j < tlen; ++j) {
                tile_logits[0][j] = dotI8F32(w_sub + j * embd, x0, embd) * s_sub[j];
              }
            } else {
              for (size_t j = 0; j < tlen; ++j) {
                float d0 = 0.0f, d1 = 0.0f, d2 = 0.0f, d3 = 0.0f;
                dotI8F32x4(w_sub + j * embd, x0, x1, x2, x3, embd, d0, d1, d2, d3);
                const float sc = s_sub[j];
                tile_logits[0][j] = d0 * sc;
                tile_logits[1][j] = d1 * sc;
                if (chunk >= 3) tile_logits[2][j] = d2 * sc;
                if (chunk >= 4) tile_logits[3][j] = d3 * sc;
              }
            }
          }
        } else if (tok_w_.dtype == TensorDType::kF16) {
          const uint16_t* w_sub = reinterpret_cast<const uint16_t*>(tok_w_.data) + tb * embd;
          if (chunk == 1) {
            for (size_t j = 0; j < tlen; ++j) {
              tile_logits[0][j] = dotF16F32(w_sub + j * embd, x0, embd);
            }
          } else {
            for (size_t j = 0; j < tlen; ++j) {
              float d0 = 0.0f, d1 = 0.0f, d2 = 0.0f, d3 = 0.0f;
              dotF16F32x4(w_sub + j * embd, x0, x1, x2, x3, embd, d0, d1, d2, d3);
              tile_logits[0][j] = d0;
              tile_logits[1][j] = d1;
              if (chunk >= 3) tile_logits[2][j] = d2;
              if (chunk >= 4) tile_logits[3][j] = d3;
            }
          }
        } else {
          const float* w_sub = reinterpret_cast<const float*>(tok_w_.data) + tb * embd;
          if (chunk == 1) {
            for (size_t j = 0; j < tlen; ++j) {
              tile_logits[0][j] = dotF32(w_sub + j * embd, x0, embd);
            }
          } else {
            for (size_t j = 0; j < tlen; ++j) {
              float d0 = 0.0f, d1 = 0.0f, d2 = 0.0f, d3 = 0.0f;
              dotF32x4(w_sub + j * embd, x0, x1, x2, x3, embd, d0, d1, d2, d3);
              tile_logits[0][j] = d0;
              tile_logits[1][j] = d1;
              if (chunk >= 3) tile_logits[2][j] = d2;
              if (chunk >= 4) tile_logits[3][j] = d3;
            }
          }
        }

        const int itlen = static_cast<int>(tlen);
        for (int k = 0; k < chunk; ++k) {
          const float tmax = maxF32(tile_logits[k], itlen);
          const float tsum = sumExpShifted(tile_logits[k], itlen, tmax);
          const double dtmax = static_cast<double>(tmax);
          const double dtsum = static_cast<double>(tsum);
          if (dtmax > local_max[k]) {
            if (local_sum[k] > 0.0) {
              local_sum[k] *= std::exp(local_max[k] - dtmax);
            }
            local_max[k] = dtmax;
            local_sum[k] += dtsum;
          } else if (dtsum > 0.0) {
            local_sum[k] += dtsum * std::exp(dtmax - local_max[k]);
          }
        }
      }

      for (int k = 0; k < chunk; ++k) {
        partial_max[tid][k] = local_max[k];
        partial_sum[tid][k] = local_sum[k];
      }
    };

    if (use_parallel) {
      thread_pool_->ParallelFor(static_cast<int>(total_v / 32), workerFn);
    } else {
      workerFn(0, 1);
    }

    if (cancelled.load(std::memory_order_relaxed) || IsRequestStale(snapshot)) {
      return false;
    }

    for (int k = 0; k < chunk; ++k) {
      double g_max = -std::numeric_limits<double>::infinity();
      double g_sum = 0.0;
      for (int t = 0; t < used_threads; ++t) {
        if (partial_sum[t][k] <= 0.0) continue;
        const double pm = partial_max[t][k];
        const double ps = partial_sum[t][k];
        if (pm > g_max) {
          if (g_sum > 0.0) {
            g_sum *= std::exp(g_max - pm);
          }
          g_max = pm;
          g_sum += ps;
        } else {
          g_sum += ps * std::exp(pm - g_max);
        }
      }
      out_log_z[offset + k] = static_cast<float>(g_max + std::log(g_sum));
    }
  }
  return !IsRequestStale(snapshot);
}

float NeuralReranker::ScoreTargetTokenLocked(const float* ln_f_hidden, int32_t target_id) {
  if (target_id == unk_id_ || target_id < 0 || target_id >= cfg_.vocab) {
    return kOovTokenPenalty;
  }
  const float raw_logit = RawTokenLogitLocked(ln_f_hidden, target_id);
  if (cfg_.self_normalized) {
    // O(n_embd) single dot product shortcut for self-normalized models
    return raw_logit;
  }
  // Exact log-softmax fallback for non-self-normalized models
  return raw_logit - ComputeVocabLogZLocked(ln_f_hidden);
}

std::vector<int32_t> NeuralReranker::BuildPrefixIdsLocked(const std::string& preceding_context) const {
  std::vector<int32_t> ctx_ids;
  if (!preceding_context.empty()) {
    EncodeUtf8ToIds(preceding_context, ctx_ids);
  }
  const int max_ctx_chars = std::min(cfg_.context_chars, std::max(0, cfg_.context - 40));
  std::vector<int32_t> prefix_ids;
  prefix_ids.reserve(static_cast<size_t>(max_ctx_chars + 1));
  prefix_ids.push_back(bos_id_);
  if (!ctx_ids.empty() && max_ctx_chars > 0) {
    size_t start = ctx_ids.size() > static_cast<size_t>(max_ctx_chars)
                       ? ctx_ids.size() - static_cast<size_t>(max_ctx_chars)
                       : 0;
    prefix_ids.insert(prefix_ids.end(), ctx_ids.begin() + static_cast<ptrdiff_t>(start), ctx_ids.end());
  }
  return prefix_ids;
}

bool NeuralReranker::EnsurePrefixCachedLocked(
    const std::vector<int32_t>& prefix_ids,
    const RequestSnapshot* snapshot) {
  SyncSessionLocked();
  if (IsRequestStale(snapshot)) {
    return false;
  }
  if (prefix_ids.empty() || static_cast<int>(prefix_ids.size()) > cfg_.context) {
    InvalidateAllCachesLocked();
    return false;
  }
  if (prefix_ids == cached_prefix_ids_) {
    return true;
  }

  size_t start_pos = 0;
  if (prefix_reuse_enabled_.load(std::memory_order_acquire)) {
    // Find longest common prefix with identical token IDs at identical absolute positions [0..lcp-1].
    // Because absolute positions are compared from pos=0, a sliding-window left-shift never
    // erroneously reuses KV entries computed at shifted positions.
    size_t lcp = 0;
    const size_t min_len = std::min(cached_prefix_ids_.size(), prefix_ids.size());
    while (lcp < min_len && cached_prefix_ids_[lcp] == prefix_ids[lcp]) {
      ++lcp;
    }

    // When shortened/deleted (lcp == prefix_ids.size()), k_cache_/v_cache_ already contain valid KV
    // for [0..prefix_ids.size()-1], so replay at least the last token to restore cached_prefix_hidden_.
    start_pos = lcp;
    if (start_pos == prefix_ids.size()) {
      start_pos = prefix_ids.size() - 1;
    }
  }

  // Prefix changed -> invalidate candidate suffix, beam, and prefix logZ caches.
  // Clear cached_prefix_ids_ before stepping so cancellation never leaves a partially computed prefix.
  InvalidateDependentCachesLocked();
  cached_prefix_ids_.clear();

  for (size_t pos = start_pos; pos < prefix_ids.size(); ++pos) {
    if (IsRequestStale(snapshot) ||
        !StepTokenLocked(prefix_ids[pos], static_cast<int>(pos), cached_prefix_hidden_.data(), snapshot)) {
      InvalidateAllCachesLocked();
      SyncSessionLocked();
      return false;
    }
  }

  cached_prefix_ids_ = prefix_ids;
  SyncSessionLocked();
  if (IsRequestStale(snapshot)) {
    return false;
  }
  return true;
}

void NeuralReranker::ClearBeamCache() {
  std::lock_guard<std::mutex> lock(mutex_);
  beam_cache_prefix_ids_.clear();
  beam_levels_.clear();
}

bool NeuralReranker::StepTreeNodesBatchLocked(
    std::vector<BeamNode>* const* level_nodes,
    int level_idx,
    const int* node_indices,
    int count,
    int prefix_len,
    const RequestSnapshot* snapshot) {
  if (count <= 0) return !IsRequestStale(snapshot);
  if (IsRequestStale(snapshot)) return false;

  const int embd = cfg_.n_embd;
  const int pos = prefix_len + level_idx;
  const int seq_len = pos + 1;
  auto& cur_nodes = *level_nodes[level_idx];

  auto resetBatchNodes = [&]() {
    for (int b = 0; b < count; ++b) {
      BeamNode& node = cur_nodes[static_cast<size_t>(node_indices[b])];
      node.k_step.clear();
      node.v_step.clear();
      node.hidden.clear();
      node.kv_computed = false;
      node.log_z_computed = false;
      node.cached_log_z = 0.0f;
    }
  };

  std::vector<const BeamNode*> ancestors[4];
  for (int b = 0; b < count; ++b) {
    BeamNode& node = cur_nodes[static_cast<size_t>(node_indices[b])];
    ancestors[b].assign(static_cast<size_t>(level_idx), nullptr);
    int cur_parent = node.parent_idx;
    for (int lvl = level_idx - 1; lvl >= 0; --lvl) {
      ancestors[b][static_cast<size_t>(lvl)] =
          &(*level_nodes[lvl])[static_cast<size_t>(cur_parent)];
      cur_parent = ancestors[b][static_cast<size_t>(lvl)]->parent_idx;
    }
    DequantTokenRow(node.token_id, batch_x_[b].data());
    if (pos_w_.dtype == TensorDType::kF32) {
      const float* p_row = reinterpret_cast<const float*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
      addVecF32(batch_x_[b].data(), p_row, embd);
    } else if (pos_w_.dtype == TensorDType::kF16) {
      const uint16_t* p_row = reinterpret_cast<const uint16_t*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
      for (int i = 0; i < embd; ++i) batch_x_[b][i] += fp16ToFp32(p_row[i]);
    }
    node.k_step.resize(static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(embd));
    node.v_step.resize(static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(embd));
    node.hidden.resize(static_cast<size_t>(embd));
  }

  const float* y_ptrs[4] = {batch_y_[0].data(), batch_y_[1].data(), batch_y_[2].data(), batch_y_[3].data()};
  float* y_out_ptrs[4] = {batch_y_[0].data(), batch_y_[1].data(), batch_y_[2].data(), batch_y_[3].data()};
  float* qkv_ptrs[4] = {batch_qkv_[0].data(), batch_qkv_[1].data(), batch_qkv_[2].data(), batch_qkv_[3].data()};
  const float* attn_ptrs[4] = {batch_attn_[0].data(), batch_attn_[1].data(), batch_attn_[2].data(), batch_attn_[3].data()};
  float* ffn_out_ptrs[4] = {batch_ffn_[0].data(), batch_ffn_[1].data(), batch_ffn_[2].data(), batch_ffn_[3].data()};
  const float* ffn_in_ptrs[4] = {batch_ffn_[0].data(), batch_ffn_[1].data(), batch_ffn_[2].data(), batch_ffn_[3].data()};

  const float attn_scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));

  for (int l = 0; l < cfg_.n_layer; ++l) {
    if (IsRequestStale(snapshot)) {
      resetBatchNodes();
      return false;
    }
    const auto& blk = blocks_[static_cast<size_t>(l)];
    const size_t layer_off = static_cast<size_t>(l) * static_cast<size_t>(embd);

    // 1. Pre-LN + batched QKV projection (count == 1..4; 2..3 padded to 4-way SDOT/NEON)
    for (int b = 0; b < count; ++b) {
      layerNorm(batch_x_[b].data(), blk.ln1_w, blk.ln1_b, batch_y_[b].data(), embd);
    }
    ApplyLinearBatch(blk.qkv, y_ptrs, qkv_ptrs, count, snapshot);
    if (IsRequestStale(snapshot)) {
      resetBatchNodes();
      return false;
    }

    const float* k_prefix = k_cache_[static_cast<size_t>(l)].data();
    const float* v_prefix = v_cache_[static_cast<size_t>(l)].data();

    // 2. Per-node causal multi-head self-attention (NEON softmax + V-accumulation)
    for (int b = 0; b < count; ++b) {
      BeamNode& node = cur_nodes[static_cast<size_t>(node_indices[b])];
      const float* q_all = batch_qkv_[b].data();
      const float* k_cur = q_all + embd;
      const float* v_cur = q_all + embd * 2;
      std::memcpy(node.k_step.data() + layer_off, k_cur, static_cast<size_t>(embd) * sizeof(float));
      std::memcpy(node.v_step.data() + layer_off, v_cur, static_cast<size_t>(embd) * sizeof(float));

      for (int h = 0; h < cfg_.n_head; ++h) {
        const int h_off = h * head_dim_;
        const float* q_h = q_all + h_off;

        for (int t = 0; t < prefix_len; ++t) {
          const float* k_t = k_prefix + static_cast<size_t>(t) * embd + h_off;
          scratch_att_scores_[static_cast<size_t>(t)] =
              dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
        }
        for (int j = 0; j < level_idx; ++j) {
          const float* k_t = ancestors[b][static_cast<size_t>(j)]->k_step.data() + layer_off + h_off;
          scratch_att_scores_[static_cast<size_t>(prefix_len + j)] =
              dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
        }
        scratch_att_scores_[static_cast<size_t>(pos)] =
            dotF32(q_h, k_cur + h_off, static_cast<size_t>(head_dim_)) * attn_scale;

        softmaxInplace(scratch_att_scores_.data(), seq_len);
        float* out_h = batch_attn_[b].data() + h_off;
        std::memset(out_h, 0, static_cast<size_t>(head_dim_) * sizeof(float));

        for (int t = 0; t < prefix_len; ++t) {
          const float w_t = scratch_att_scores_[static_cast<size_t>(t)];
          const float* v_t = v_prefix + static_cast<size_t>(t) * embd + h_off;
          accumScaledF32(out_h, v_t, w_t, head_dim_);
        }
        for (int j = 0; j < level_idx; ++j) {
          const float w_t = scratch_att_scores_[static_cast<size_t>(prefix_len + j)];
          const float* v_t = ancestors[b][static_cast<size_t>(j)]->v_step.data() + layer_off + h_off;
          accumScaledF32(out_h, v_t, w_t, head_dim_);
        }
        accumScaledF32(out_h, v_cur + h_off, scratch_att_scores_[static_cast<size_t>(pos)], head_dim_);
      }
    }

    // 3. Batched attention output projection + residual
    ApplyLinearBatch(blk.proj, attn_ptrs, y_out_ptrs, count, snapshot);
    for (int b = 0; b < count; ++b) {
      addVecF32(batch_x_[b].data(), batch_y_[b].data(), embd);
    }

    // 4. Pre-LN + batched FFN (NEON GELU) + residual
    for (int b = 0; b < count; ++b) {
      layerNorm(batch_x_[b].data(), blk.ln2_w, blk.ln2_b, batch_y_[b].data(), embd);
    }
    ApplyLinearBatch(blk.fc, y_ptrs, ffn_out_ptrs, count, snapshot);
    if (IsRequestStale(snapshot)) {
      resetBatchNodes();
      return false;
    }
    for (int b = 0; b < count; ++b) {
      geluInplace(batch_ffn_[b].data(), ffn_dim_, cfg_.gelu_tanh);
    }
    ApplyLinearBatch(blk.out, ffn_in_ptrs, y_out_ptrs, count, snapshot);
    for (int b = 0; b < count; ++b) {
      addVecF32(batch_x_[b].data(), batch_y_[b].data(), embd);
    }
  }

  if (IsRequestStale(snapshot)) {
    resetBatchNodes();
    return false;
  }

  for (int b = 0; b < count; ++b) {
    BeamNode& node = cur_nodes[static_cast<size_t>(node_indices[b])];
    layerNorm(batch_x_[b].data(), ln_f_w_, ln_f_b_, node.hidden.data(), embd);
    node.kv_computed = true;
  }
  return true;
}

bool NeuralReranker::StepBeamBatchLocked(
    int level_idx,
    const int* node_indices,
    int count,
    int prefix_len,
    const RequestSnapshot* snapshot) {
  std::vector<std::vector<BeamNode>*> level_ptrs(static_cast<size_t>(level_idx + 1), nullptr);
  for (int lvl = 0; lvl <= level_idx; ++lvl) {
    level_ptrs[static_cast<size_t>(lvl)] = &beam_levels_[static_cast<size_t>(lvl)].nodes;
  }
  return StepTreeNodesBatchLocked(
      level_ptrs.data(), level_idx, node_indices, count, prefix_len, snapshot);
}

bool NeuralReranker::MaterializeBeamLevelLocked(
    int level_idx,
    int prefix_len,
    const RequestSnapshot* snapshot) {
  auto& nodes = beam_levels_[static_cast<size_t>(level_idx)].nodes;
  int pending[4];
  int pending_count = 0;
  for (size_t i = 0; i < nodes.size(); ++i) {
    if (IsRequestStale(snapshot)) {
      return false;
    }
    if (!nodes[i].kv_computed) {
      pending[pending_count++] = static_cast<int>(i);
      if (pending_count == 4) {
        if (!StepBeamBatchLocked(level_idx, pending, 4, prefix_len, snapshot)) {
          return false;
        }
        pending_count = 0;
      }
    }
  }
  if (pending_count > 0) {
    if (!StepBeamBatchLocked(level_idx, pending, pending_count, prefix_len, snapshot)) {
      return false;
    }
  }
  return !IsRequestStale(snapshot);
}

std::vector<float> NeuralReranker::ScoreCandidatesTryLock(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz) {
  if (!loaded_.load(std::memory_order_acquire) || candidates.empty()) {
    return {};
  }
  const RequestSnapshot snap = CaptureRequestSnapshot();
  std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
  if (!lock.owns_lock() || !loaded_.load(std::memory_order_relaxed)) {
    return {};
  }
  return ScoreCandidatesLocked(preceding_context, candidates, exact_logz, &snap);
}

std::vector<float> NeuralReranker::ScoreCandidates(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz) {
  const RequestSnapshot snap = CaptureRequestSnapshot();
  std::lock_guard<std::mutex> lock(mutex_);
  if (!loaded_.load(std::memory_order_relaxed) || candidates.empty()) {
    return {};
  }
  return ScoreCandidatesLocked(preceding_context, candidates, exact_logz, &snap);
}

std::vector<BeamCandidateResult> NeuralReranker::BeamDecodeSlotsTryLock(
    const std::string& preceding_context,
    const std::vector<std::string>& slot_char_lists,
    int early_beam,
    int late_beam,
    int early_steps,
    int top_k,
    const std::vector<std::vector<float>>* slot_priors,
    bool exact_logz,
    const std::vector<std::string>* bridge_words,
    bool step_exact_logz) {
  if (!loaded_.load(std::memory_order_acquire) || slot_char_lists.empty()) {
    return {};
  }
  const RequestSnapshot snap = CaptureRequestSnapshot();
  std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
  if (!lock.owns_lock() || !loaded_.load(std::memory_order_relaxed)) {
    return {};
  }
  return BeamDecodeSlotsLocked(
      preceding_context,
      slot_char_lists,
      early_beam,
      late_beam,
      early_steps,
      top_k,
      slot_priors,
      exact_logz,
      bridge_words,
      step_exact_logz,
      &snap);
}

std::vector<BeamCandidateResult> NeuralReranker::BeamDecodeSlots(
    const std::string& preceding_context,
    const std::vector<std::string>& slot_char_lists,
    int early_beam,
    int late_beam,
    int early_steps,
    int top_k,
    const std::vector<std::vector<float>>* slot_priors,
    bool exact_logz,
    const std::vector<std::string>* bridge_words,
    bool step_exact_logz) {
  const RequestSnapshot snap = CaptureRequestSnapshot();
  std::lock_guard<std::mutex> lock(mutex_);
  if (!loaded_.load(std::memory_order_relaxed) || slot_char_lists.empty()) {
    return {};
  }
  return BeamDecodeSlotsLocked(
      preceding_context,
      slot_char_lists,
      early_beam,
      late_beam,
      early_steps,
      top_k,
      slot_priors,
      exact_logz,
      bridge_words,
      step_exact_logz,
      &snap);
}

std::vector<BeamCandidateResult> NeuralReranker::BeamDecodeSlotsLocked(
    const std::string& preceding_context,
    const std::vector<std::string>& slot_char_lists,
    int early_beam,
    int late_beam,
    int early_steps,
    int top_k,
    const std::vector<std::vector<float>>* slot_priors,
    bool exact_logz,
    const std::vector<std::string>* bridge_words,
    bool step_exact_logz,
    const RequestSnapshot* snapshot) {
  const RequestSnapshot local_snap =
      (snapshot != nullptr) ? *snapshot : CaptureRequestSnapshot();
  SyncSessionLocked();
  if (IsRequestStale(local_snap)) {
    return {};
  }

  constexpr float kLocalWordBonus = 1.0f;
  constexpr int kMaxBridgeNodes = 4;

  const int safe_early = std::max(1, std::min(32, early_beam));
  const int safe_late = std::max(1, std::min(32, late_beam));
  const int safe_early_steps = std::max(0, std::min(32, early_steps));
  const int safe_top_k = std::max(1, std::min(32, top_k));
  const bool use_step_exact_logz =
      !cfg_.self_normalized ||
      (exact_logz && step_exact_logz && step_exact_logz_enabled_.load(std::memory_order_acquire));

  std::vector<int32_t> prefix_ids = BuildPrefixIdsLocked(preceding_context);
  if (!EnsurePrefixCachedLocked(prefix_ids, &local_snap)) {
    return {};
  }
  const int prefix_len = static_cast<int>(prefix_ids.size());
  const int num_slots = static_cast<int>(slot_char_lists.size());
  if (num_slots <= 0 || prefix_len + num_slots > cfg_.context) {
    return {};
  }

  if (beam_cache_prefix_ids_ != prefix_ids) {
    beam_levels_.clear();
    beam_cache_prefix_ids_ = prefix_ids;
  }

  auto widthForStep = [&](int step) -> int {
    return step < safe_early_steps ? safe_early : safe_late;
  };

  auto priorsMatch = [&](int step) -> bool {
    const auto& cached = beam_levels_[static_cast<size_t>(step)].slot_priors;
    if (slot_priors != nullptr && static_cast<size_t>(step) < slot_priors->size()) {
      return cached == (*slot_priors)[static_cast<size_t>(step)];
    }
    return cached.empty();
  };

  auto bridgeWordsMatch = [&](int step) -> bool {
    const std::string& cached = beam_levels_[static_cast<size_t>(step)].bridge_words;
    if (bridge_words != nullptr && static_cast<size_t>(step) < bridge_words->size()) {
      return cached == (*bridge_words)[static_cast<size_t>(step)];
    }
    return cached.empty();
  };

  int cached_match = 0;
  const int max_check = std::min(num_slots, static_cast<int>(beam_levels_.size()));
  while (cached_match < max_check &&
         beam_levels_[static_cast<size_t>(cached_match)].slot_chars ==
             slot_char_lists[static_cast<size_t>(cached_match)] &&
         priorsMatch(cached_match) &&
         bridgeWordsMatch(cached_match) &&
         beam_levels_[static_cast<size_t>(cached_match)].beam_width == widthForStep(cached_match) &&
         beam_levels_[static_cast<size_t>(cached_match)].step_exact_logz == use_step_exact_logz &&
         !beam_levels_[static_cast<size_t>(cached_match)].nodes.empty()) {
    ++cached_match;
  }

  if (cached_match < static_cast<int>(beam_levels_.size())) {
    beam_levels_.resize(static_cast<size_t>(cached_match));
  }
  const int frontier_idx = (cached_match < num_slots) ? (cached_match - 1) : (num_slots - 1);
  if (frontier_idx >= 0 && frontier_idx < static_cast<int>(beam_levels_.size())) {
    auto& frontier = beam_levels_[static_cast<size_t>(frontier_idx)];
    if (frontier.base_node_count > 0 && frontier.nodes.size() > frontier.base_node_count) {
      frontier.nodes.resize(frontier.base_node_count);
    }
  }

  struct Transition {
    double rank_score;
    double pure_score;
    int parent_idx;
    int32_t token_id;
  };
  struct ScoredChar {
    float rank_lp;
    float pure_lp;
    int32_t token_id;
  };

  std::vector<int32_t> raw_ids;
  std::vector<int32_t> cand_ids;
  std::vector<float> cand_priors;
  std::vector<ScoredChar> scored_chars;
  std::vector<Transition> transitions;

  auto trimFrontierRescueNodes = [&](int level_idx) {
    if (level_idx >= 0 && level_idx < static_cast<int>(beam_levels_.size())) {
      auto& prev_level = beam_levels_[static_cast<size_t>(level_idx)];
      if (prev_level.base_node_count > 0 && prev_level.nodes.size() > prev_level.base_node_count) {
        prev_level.nodes.resize(prev_level.base_node_count);
      }
    }
  };

  auto ensureLevelLogZBatch = [&](std::vector<BeamNode>& nodes, size_t node_limit) -> bool {
    std::vector<size_t> missing_idx;
    std::vector<const float*> missing_h;
    missing_idx.reserve(node_limit);
    missing_h.reserve(node_limit);
    for (size_t i = 0; i < node_limit; ++i) {
      if (nodes[i].kv_computed && !nodes[i].log_z_computed) {
        missing_idx.push_back(i);
        missing_h.push_back(nodes[i].hidden.data());
      }
    }
    if (missing_idx.empty()) return true;
    std::vector<float> lzs(missing_idx.size(), 0.0f);
    if (!ComputeVocabLogZBatchPaddedLocked(
            missing_h.data(), static_cast<int>(missing_h.size()), lzs.data(), &local_snap)) {
      return false;
    }
    for (size_t k = 0; k < missing_idx.size(); ++k) {
      BeamNode& n = nodes[missing_idx[k]];
      n.cached_log_z = lzs[k];
      n.log_z_computed = true;
    }
    return true;
  };

  for (int s = cached_match; s < num_slots; ++s) {
    if (IsRequestStale(local_snap)) {
      SyncSessionLocked();
      return {};
    }
    EncodeUtf8ToIds(slot_char_lists[static_cast<size_t>(s)], raw_ids);
    const std::vector<float>* sp =
        (slot_priors != nullptr && static_cast<size_t>(s) < slot_priors->size())
            ? &(*slot_priors)[static_cast<size_t>(s)]
            : nullptr;
    cand_ids.clear();
    cand_priors.clear();
    cand_ids.reserve(raw_ids.size());
    cand_priors.reserve(raw_ids.size());
    for (size_t ri = 0; ri < raw_ids.size(); ++ri) {
      const int32_t tid = raw_ids[ri];
      if (tid == unk_id_ || tid < 0 || tid >= cfg_.vocab) continue;
      if (std::find(cand_ids.begin(), cand_ids.end(), tid) == cand_ids.end()) {
        cand_ids.push_back(tid);
        const float pr = (sp != nullptr && ri < sp->size()) ? (*sp)[ri] : 0.0f;
        cand_priors.push_back(pr);
      }
    }
    if (cand_ids.empty()) {
      beam_levels_.resize(static_cast<size_t>(s));
      return {};
    }

    const int b_width = widthForStep(s);
    transitions.clear();

    if (s == 0) {
      const float* h0 = cached_prefix_hidden_.data();
      float log_z = 0.0f;
      if (use_step_exact_logz) {
        if (!cached_prefix_log_z_valid_) {
          float lz = 0.0f;
          if (!ComputeVocabLogZCancellableLocked(h0, &lz, &local_snap)) {
            SyncSessionLocked();
            return {};
          }
          cached_prefix_log_z_ = lz;
          cached_prefix_log_z_valid_ = true;
        }
        log_z = cached_prefix_log_z_;
      }
      scored_chars.clear();
      scored_chars.reserve(cand_ids.size());
      for (size_t ci = 0; ci < cand_ids.size(); ++ci) {
        const float lp = RawTokenLogitLocked(h0, cand_ids[ci]) - log_z + cand_priors[ci];
        scored_chars.push_back(ScoredChar{lp, lp, cand_ids[ci]});
      }
      const size_t keep = std::min(static_cast<size_t>(b_width), scored_chars.size());
      std::partial_sort(
          scored_chars.begin(),
          scored_chars.begin() + static_cast<ptrdiff_t>(keep),
          scored_chars.end(),
          [](const ScoredChar& a, const ScoredChar& b) { return a.rank_lp > b.rank_lp; });
      for (size_t i = 0; i < keep; ++i) {
        const double sc = static_cast<double>(scored_chars[i].pure_lp);
        transitions.push_back(Transition{sc, sc, -1, scored_chars[i].token_id});
      }
    } else {
      if (!MaterializeBeamLevelLocked(s - 1, prefix_len, &local_snap)) {
        SyncSessionLocked();
        return {};
      }
      auto& prev_level = beam_levels_[static_cast<size_t>(s - 1)];
      auto& parents = prev_level.nodes;
      const size_t base_parent_count =
          (prev_level.base_node_count > 0 && prev_level.base_node_count <= parents.size())
              ? prev_level.base_node_count
              : parents.size();

      // Batch exact per-step logZ across all uncached parents in one 4-way SDOT + multi-thread pass.
      if (use_step_exact_logz) {
        if (!ensureLevelLogZBatch(parents, base_parent_count)) {
          SyncSessionLocked();
          return {};
        }
      }

      std::vector<std::pair<int32_t, int32_t>> step_word_pairs;
      const std::string* step_bw_str =
          (bridge_words != nullptr && static_cast<size_t>(s) < bridge_words->size())
              ? &(*bridge_words)[static_cast<size_t>(s)]
              : nullptr;
      if (step_bw_str != nullptr && !step_bw_str->empty()) {
        std::vector<int32_t> tmp_bw;
        EncodeUtf8ToIds(*step_bw_str, tmp_bw);
        step_word_pairs.reserve(tmp_bw.size() / 2);
        for (size_t bi = 0; bi + 1 < tmp_bw.size(); bi += 2) {
          const int32_t w0 = tmp_bw[bi];
          const int32_t w1 = tmp_bw[bi + 1];
          if (w0 == unk_id_ || w1 == unk_id_ || w0 < 0 || w0 >= cfg_.vocab ||
              w1 < 0 || w1 >= cfg_.vocab) {
            continue;
          }
          step_word_pairs.emplace_back(w0, w1);
        }
      }
      auto isDictWordPair = [&](int32_t prev_tid, int32_t cur_tid) -> bool {
        for (const auto& wp : step_word_pairs) {
          if (wp.first == prev_tid && wp.second == cur_tid) return true;
        }
        return false;
      };

      transitions.reserve(base_parent_count * static_cast<size_t>(b_width) + 16);
      for (size_t p = 0; p < base_parent_count; ++p) {
        if (IsRequestStale(local_snap)) {
          SyncSessionLocked();
          return {};
        }
        const float* ph = parents[p].hidden.data();
        const int32_t p_tid = parents[p].token_id;
        const float log_z = use_step_exact_logz ? parents[p].cached_log_z : 0.0f;

        scored_chars.clear();
        scored_chars.reserve(cand_ids.size());
        for (size_t ci = 0; ci < cand_ids.size(); ++ci) {
          const int32_t tid = cand_ids[ci];
          const float pure_lp = RawTokenLogitLocked(ph, tid) - log_z + cand_priors[ci];
          const float rank_lp =
              pure_lp + (isDictWordPair(p_tid, tid) ? kLocalWordBonus : 0.0f);
          scored_chars.push_back(ScoredChar{rank_lp, pure_lp, tid});
        }
        const size_t keep = std::min(static_cast<size_t>(b_width), scored_chars.size());
        std::partial_sort(
            scored_chars.begin(),
            scored_chars.begin() + static_cast<ptrdiff_t>(keep),
            scored_chars.end(),
            [](const ScoredChar& a, const ScoredChar& b) { return a.rank_lp > b.rank_lp; });
        const double base_score = parents[p].cum_score;
        for (size_t i = 0; i < keep; ++i) {
          transitions.push_back(Transition{
              base_score + static_cast<double>(scored_chars[i].rank_lp),
              base_score + static_cast<double>(scored_chars[i].pure_lp),
              static_cast<int>(p),
              scored_chars[i].token_id});
        }
      }

      // Adaptive sparse-start 2-char lexicon bridge rescue (s >= 1, up to 4 nodes = 1 batch4).
      if (!step_word_pairs.empty()) {
        std::vector<int32_t> prev_raw_ids;
        EncodeUtf8ToIds(slot_char_lists[static_cast<size_t>(s - 1)], prev_raw_ids);
        const std::vector<float>* prev_sp =
            (slot_priors != nullptr && static_cast<size_t>(s - 1) < slot_priors->size())
                ? &(*slot_priors)[static_cast<size_t>(s - 1)]
                : nullptr;
        auto findPriorInPrev = [&](int32_t tid, float& out_pr) -> bool {
          for (size_t ri = 0; ri < prev_raw_ids.size(); ++ri) {
            if (prev_raw_ids[ri] == tid) {
              out_pr = (prev_sp != nullptr && ri < prev_sp->size()) ? (*prev_sp)[ri] : 0.0f;
              return true;
            }
          }
          return false;
        };
        auto findPriorInCur = [&](int32_t tid, float& out_pr) -> bool {
          for (size_t ci = 0; ci < cand_ids.size(); ++ci) {
            if (cand_ids[ci] == tid) {
              out_pr = cand_priors[ci];
              return true;
            }
          }
          return false;
        };

        struct BridgePair {
          int32_t w0;
          int32_t w1;
          float pr0;
          float pr1;
        };
        std::vector<BridgePair> b_pairs;
        b_pairs.reserve(step_word_pairs.size());
        for (const auto& wp : step_word_pairs) {
          float pr0 = 0.0f;
          float pr1 = 0.0f;
          if (!findPriorInPrev(wp.first, pr0) || !findPriorInCur(wp.second, pr1)) continue;
          b_pairs.push_back(BridgePair{wp.first, wp.second, pr0, pr1});
        }

        if (!b_pairs.empty()) {
          std::unordered_map<int32_t, int> live_w0_counts;
          for (size_t p = 0; p < base_parent_count; ++p) {
            ++live_w0_counts[parents[p].token_id];
          }

          struct RescueCandidate {
            int gp_idx;  // -1 when s == 1 (prefix hidden)
            int32_t w0;
            double cum_score_w0;
            std::vector<std::pair<int32_t, float>> w1s;
          };
          std::vector<RescueCandidate> rescues;

          auto scanGrandparent = [&](int gp_id, const float* gph, double gp_cum, float gp_log_z) {
            for (const auto& bp : b_pairs) {
              bool exists = false;
              for (size_t p = 0; p < base_parent_count; ++p) {
                if (parents[p].parent_idx == gp_id && parents[p].token_id == bp.w0) {
                  exists = true;
                  break;
                }
              }
              if (exists) continue;

              int r_pos = -1;
              for (size_t ri = 0; ri < rescues.size(); ++ri) {
                if (rescues[ri].gp_idx == gp_id && rescues[ri].w0 == bp.w0) {
                  r_pos = static_cast<int>(ri);
                  break;
                }
              }
              if (r_pos < 0) {
                const float lp0 = RawTokenLogitLocked(gph, bp.w0) - gp_log_z + bp.pr0;
                RescueCandidate rc;
                rc.gp_idx = gp_id;
                rc.w0 = bp.w0;
                rc.cum_score_w0 = gp_cum + static_cast<double>(lp0);
                rc.w1s.emplace_back(bp.w1, bp.pr1);
                rescues.push_back(std::move(rc));
              } else {
                auto& w1s = rescues[static_cast<size_t>(r_pos)].w1s;
                bool dup_w1 = false;
                for (const auto& existing_w1 : w1s) {
                  if (existing_w1.first == bp.w1) {
                    dup_w1 = true;
                    break;
                  }
                }
                if (!dup_w1) {
                  w1s.emplace_back(bp.w1, bp.pr1);
                }
              }
            }
          };

          if (s == 1) {
            float pref_log_z = 0.0f;
            if (use_step_exact_logz) {
              if (!cached_prefix_log_z_valid_) {
                float lz = 0.0f;
                if (!ComputeVocabLogZCancellableLocked(
                        cached_prefix_hidden_.data(), &lz, &local_snap)) {
                  SyncSessionLocked();
                  return {};
                }
                cached_prefix_log_z_ = lz;
                cached_prefix_log_z_valid_ = true;
              }
              pref_log_z = cached_prefix_log_z_;
            }
            scanGrandparent(-1, cached_prefix_hidden_.data(), 0.0, pref_log_z);
          } else {
            auto& gp_level = beam_levels_[static_cast<size_t>(s - 2)];
            const size_t gp_limit =
                (gp_level.base_node_count > 0 && gp_level.base_node_count <= gp_level.nodes.size())
                    ? gp_level.base_node_count
                    : gp_level.nodes.size();
            if (use_step_exact_logz) {
              if (!ensureLevelLogZBatch(gp_level.nodes, gp_limit)) {
                SyncSessionLocked();
                return {};
              }
            }
            for (size_t gp = 0; gp < gp_limit; ++gp) {
              if (IsRequestStale(local_snap)) {
                SyncSessionLocked();
                return {};
              }
              auto& gp_node = gp_level.nodes[gp];
              if (!gp_node.kv_computed) continue;
              const float gp_log_z = use_step_exact_logz ? gp_node.cached_log_z : 0.0f;
              scanGrandparent(
                  static_cast<int>(gp), gp_node.hidden.data(), gp_node.cum_score, gp_log_z);
            }
          }

          if (!rescues.empty()) {
            std::sort(
                rescues.begin(),
                rescues.end(),
                [](const RescueCandidate& a, const RescueCandidate& b) {
                  return a.cum_score_w0 > b.cum_score_w0;
                });

            std::vector<RescueCandidate> picked;
            picked.reserve(static_cast<size_t>(kMaxBridgeNodes));
            std::unordered_map<int, int> gp_used;
            std::unordered_map<int32_t, int> w0_used;
            const int max_per_gp = (s == 1) ? kMaxBridgeNodes : 1;

            for (const auto& rc : rescues) {
              if (gp_used[rc.gp_idx] >= max_per_gp) continue;
              const auto live_it = live_w0_counts.find(rc.w0);
              const int live_cnt = (live_it != live_w0_counts.end()) ? live_it->second : 0;
              const int eff_w0_cap = (live_cnt >= 3) ? 1 : 2;
              if (w0_used[rc.w0] >= eff_w0_cap) continue;
              ++gp_used[rc.gp_idx];
              ++w0_used[rc.w0];
              picked.push_back(rc);
              if (static_cast<int>(picked.size()) >= kMaxBridgeNodes) break;
            }

            if (!picked.empty()) {
              if (IsRequestStale(local_snap)) {
                SyncSessionLocked();
                return {};
              }
              std::vector<int> rescue_node_indices;
              rescue_node_indices.reserve(picked.size());
              for (const auto& rc : picked) {
                BeamNode rnode;
                rnode.token_id = rc.w0;
                rnode.parent_idx = rc.gp_idx;
                rnode.cum_score = rc.cum_score_w0;
                if (s == 1) {
                  rnode.text = id_to_utf8_[static_cast<size_t>(rc.w0)];
                } else {
                  const auto& gp_text =
                      beam_levels_[static_cast<size_t>(s - 2)]
                          .nodes[static_cast<size_t>(rc.gp_idx)]
                          .text;
                  rnode.text.reserve(gp_text.size() + 4);
                  rnode.text.append(gp_text);
                  rnode.text.append(id_to_utf8_[static_cast<size_t>(rc.w0)]);
                }
                rnode.kv_computed = false;
                rnode.log_z_computed = false;
                rnode.cached_log_z = 0.0f;
                const int new_idx = static_cast<int>(parents.size());
                parents.push_back(std::move(rnode));
                rescue_node_indices.push_back(new_idx);
              }

              // Materialize all <= 4 rescued w0 nodes in one 4-lane batch
              if (!StepBeamBatchLocked(
                      s - 1,
                      rescue_node_indices.data(),
                      static_cast<int>(rescue_node_indices.size()),
                      prefix_len,
                      &local_snap)) {
                parents.resize(base_parent_count);
                SyncSessionLocked();
                return {};
              }

              if (use_step_exact_logz) {
                std::vector<const float*> rn_hiddens(rescue_node_indices.size(), nullptr);
                std::vector<float> rn_log_z(rescue_node_indices.size(), 0.0f);
                for (size_t ri = 0; ri < rescue_node_indices.size(); ++ri) {
                  rn_hiddens[ri] =
                      parents[static_cast<size_t>(rescue_node_indices[ri])].hidden.data();
                }
                if (!ComputeVocabLogZBatchPaddedLocked(
                        rn_hiddens.data(),
                        static_cast<int>(rn_hiddens.size()),
                        rn_log_z.data(),
                        &local_snap)) {
                  parents.resize(base_parent_count);
                  SyncSessionLocked();
                  return {};
                }
                for (size_t ri = 0; ri < rescue_node_indices.size(); ++ri) {
                  auto& rn = parents[static_cast<size_t>(rescue_node_indices[ri])];
                  rn.cached_log_z = rn_log_z[ri];
                  rn.log_z_computed = true;
                }
              }

              for (size_t ri = 0; ri < picked.size(); ++ri) {
                const int p_idx = rescue_node_indices[ri];
                const BeamNode& rn = parents[static_cast<size_t>(p_idx)];
                const float* rnh = rn.hidden.data();
                const float rn_lz = use_step_exact_logz ? rn.cached_log_z : 0.0f;
                for (const auto& w1p : picked[ri].w1s) {
                  const float pure_lp1 =
                      RawTokenLogitLocked(rnh, w1p.first) - rn_lz + w1p.second;
                  const float rank_lp1 = pure_lp1 + kLocalWordBonus;
                  transitions.push_back(Transition{
                      rn.cum_score + static_cast<double>(rank_lp1),
                      rn.cum_score + static_cast<double>(pure_lp1),
                      p_idx,
                      w1p.first});
                }
              }
            }
          }
        }
      }
    }

    if (IsRequestStale(local_snap)) {
      if (s >= 1) trimFrontierRescueNodes(s - 1);
      SyncSessionLocked();
      return {};
    }

    std::sort(
        transitions.begin(),
        transitions.end(),
        [](const Transition& a, const Transition& b) {
          if (a.rank_score != b.rank_score) return a.rank_score > b.rank_score;
          return a.pure_score > b.pure_score;
        });

    BeamLevel next_level;
    next_level.slot_chars = slot_char_lists[static_cast<size_t>(s)];
    if (sp != nullptr) {
      next_level.slot_priors = *sp;
    }
    if (bridge_words != nullptr && static_cast<size_t>(s) < bridge_words->size()) {
      next_level.bridge_words = (*bridge_words)[static_cast<size_t>(s)];
    }
    next_level.beam_width = b_width;
    next_level.step_exact_logz = use_step_exact_logz;
    next_level.nodes.reserve(static_cast<size_t>(b_width));

    for (const auto& tr : transitions) {
      std::string text;
      if (s == 0) {
        text = id_to_utf8_[static_cast<size_t>(tr.token_id)];
      } else {
        const auto& parent_text =
            beam_levels_[static_cast<size_t>(s - 1)].nodes[static_cast<size_t>(tr.parent_idx)].text;
        text.reserve(parent_text.size() + 4);
        text.append(parent_text);
        text.append(id_to_utf8_[static_cast<size_t>(tr.token_id)]);
      }
      bool dup = false;
      for (const auto& existing : next_level.nodes) {
        if (existing.text == text) {
          dup = true;
          break;
        }
      }
      if (dup) continue;

      BeamNode node;
      node.token_id = tr.token_id;
      node.parent_idx = tr.parent_idx;
      node.cum_score = tr.pure_score;
      node.text = std::move(text);
      node.kv_computed = false;
      node.log_z_computed = false;
      node.cached_log_z = 0.0f;
      next_level.nodes.push_back(std::move(node));
      if (static_cast<int>(next_level.nodes.size()) >= b_width) {
        break;
      }
    }

    if (next_level.nodes.empty()) {
      if (s >= 1) trimFrontierRescueNodes(s - 1);
      return {};
    }
    if (IsRequestStale(local_snap)) {
      if (s >= 1) trimFrontierRescueNodes(s - 1);
      SyncSessionLocked();
      return {};
    }
    next_level.base_node_count = next_level.nodes.size();
    beam_levels_.push_back(std::move(next_level));
  }

  if (IsRequestStale(local_snap)) {
    SyncSessionLocked();
    return {};
  }

  const auto& final_level = beam_levels_[static_cast<size_t>(num_slots - 1)];
  const auto& final_nodes = final_level.nodes;
  const size_t base_final_count =
      (final_level.base_node_count > 0 && final_level.base_node_count <= final_nodes.size())
          ? final_level.base_node_count
          : final_nodes.size();
  const size_t out_count = std::min(static_cast<size_t>(safe_top_k), base_final_count);
  const double inv_len = 1.0 / static_cast<double>(num_slots);

  // Pre-sort final beam indices by pure cum_score (without search-only local_wb).
  std::vector<size_t> pure_order(base_final_count);
  for (size_t i = 0; i < base_final_count; ++i) {
    pure_order[i] = i;
  }
  std::stable_sort(
      pure_order.begin(),
      pure_order.end(),
      [&](size_t a, size_t b) { return final_nodes[a].cum_score > final_nodes[b].cum_score; });

  // If per-step exact logZ was NOT used during beam expansion, perform post-hoc exact logZ
  // rescoring over the top-max(top_k, 8) beams.
  if (exact_logz && cfg_.self_normalized && !use_step_exact_logz) {
    const size_t rescore_count =
        std::min(pure_order.size(), static_cast<size_t>(std::max(safe_top_k, 8)));

    struct PendingNode {
      int level;   // -1 for prefix hidden
      int idx;
    };
    std::vector<PendingNode> pending;
    std::vector<const float*> pending_hiddens;
    pending.reserve(rescore_count * static_cast<size_t>(num_slots));
    pending_hiddens.reserve(rescore_count * static_cast<size_t>(num_slots));

    if (!cached_prefix_log_z_valid_) {
      pending.push_back(PendingNode{-1, 0});
      pending_hiddens.push_back(cached_prefix_hidden_.data());
    }

    for (size_t r = 0; r < rescore_count; ++r) {
      const size_t b = pure_order[r];
      int cur_parent = final_nodes[b].parent_idx;
      for (int lvl = num_slots - 2; lvl >= 0; --lvl) {
        const BeamNode& anc =
            beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(cur_parent)];
        if (!anc.log_z_computed) {
          bool already_queued = false;
          for (const auto& pn : pending) {
            if (pn.level == lvl && pn.idx == cur_parent) {
              already_queued = true;
              break;
            }
          }
          if (!already_queued) {
            pending.push_back(PendingNode{lvl, cur_parent});
            pending_hiddens.push_back(anc.hidden.data());
          }
        }
        cur_parent = anc.parent_idx;
      }
    }

    if (!pending.empty()) {
      std::vector<float> computed_log_z(pending.size(), 0.0f);
      if (!ComputeVocabLogZBatchPaddedLocked(
              pending_hiddens.data(),
              static_cast<int>(pending.size()),
              computed_log_z.data(),
              &local_snap)) {
        SyncSessionLocked();
        return {};
      }
      for (size_t i = 0; i < pending.size(); ++i) {
        if (pending[i].level == -1) {
          cached_prefix_log_z_ = computed_log_z[i];
          cached_prefix_log_z_valid_ = true;
        } else {
          BeamNode& anc = beam_levels_[static_cast<size_t>(pending[i].level)]
                              .nodes[static_cast<size_t>(pending[i].idx)];
          anc.cached_log_z = computed_log_z[i];
          anc.log_z_computed = true;
        }
      }
    }

    if (IsRequestStale(local_snap)) {
      SyncSessionLocked();
      return {};
    }

    struct RescoredBeam {
      size_t orig_idx;
      double exact_mean;
    };
    std::vector<RescoredBeam> rescored;
    rescored.reserve(rescore_count);
    for (size_t r = 0; r < rescore_count; ++r) {
      const size_t b = pure_order[r];
      double total_log_z = static_cast<double>(cached_prefix_log_z_);
      int cur_parent = final_nodes[b].parent_idx;
      for (int lvl = num_slots - 2; lvl >= 0; --lvl) {
        const BeamNode& anc =
            beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(cur_parent)];
        total_log_z += static_cast<double>(anc.cached_log_z);
        cur_parent = anc.parent_idx;
      }
      rescored.push_back(RescoredBeam{
          b, (final_nodes[b].cum_score - total_log_z) * inv_len});
    }
    std::stable_sort(
        rescored.begin(),
        rescored.end(),
        [](const RescoredBeam& a, const RescoredBeam& b) {
          return a.exact_mean > b.exact_mean;
        });

    std::vector<BeamCandidateResult> results;
    results.reserve(out_count);
    for (size_t i = 0; i < out_count; ++i) {
      results.push_back(BeamCandidateResult{
          final_nodes[rescored[i].orig_idx].text,
          static_cast<float>(rescored[i].exact_mean)});
    }
    return results;
  }

  std::vector<BeamCandidateResult> results;
  results.reserve(out_count);
  for (size_t i = 0; i < out_count; ++i) {
    const size_t idx = pure_order[i];
    results.push_back(BeamCandidateResult{
        final_nodes[idx].text,
        static_cast<float>(final_nodes[idx].cum_score * inv_len)});
  }
  if (IsRequestStale(local_snap)) {
    SyncSessionLocked();
    return {};
  }
  return results;
}

std::vector<float> NeuralReranker::ScoreCandidatesLocked(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz,
    const RequestSnapshot* snapshot) {
  const RequestSnapshot local_snap =
      (snapshot != nullptr) ? *snapshot : CaptureRequestSnapshot();
  SyncSessionLocked();
  if (IsRequestStale(local_snap)) {
    return {};
  }

  std::vector<int32_t> prefix_ids = BuildPrefixIdsLocked(preceding_context);
  if (!EnsurePrefixCachedLocked(prefix_ids, &local_snap)) {
    return {};
  }
  const int prefix_len = static_cast<int>(prefix_ids.size());
  const bool use_exact_logz = exact_logz || !cfg_.self_normalized;
  const int max_cand_len = std::max(1, cfg_.context - prefix_len);
  const size_t n_cands = candidates.size();

  std::vector<float> scores(n_cands, -1e6f);
  std::vector<std::vector<int32_t>> encoded(n_cands);
  size_t max_feed_len = 0;
  bool need_prefix_logz = false;

  for (size_t c = 0; c < n_cands; ++c) {
    if (IsRequestStale(local_snap)) {
      SyncSessionLocked();
      return {};
    }
    EncodeUtf8ToIds(candidates[c], encoded[c]);
    if (encoded[c].empty()) continue;
    if (static_cast<int>(encoded[c].size()) > max_cand_len) {
      encoded[c].resize(static_cast<size_t>(max_cand_len));
    }
    if (encoded[c].size() > 1) {
      max_feed_len = std::max(max_feed_len, encoded[c].size() - 1);
    }
    const int32_t id0 = encoded[c][0];
    if (id0 != unk_id_ && id0 >= 0 && id0 < cfg_.vocab) {
      need_prefix_logz = true;
    }
  }

  // Fast path: all candidates are empty or single-character (zero Transformer steps needed).
  if (max_feed_len == 0) {
    if (use_exact_logz && need_prefix_logz && !cached_prefix_log_z_valid_) {
      float lz = 0.0f;
      if (!ComputeVocabLogZCancellableLocked(cached_prefix_hidden_.data(), &lz, &local_snap)) {
        SyncSessionLocked();
        return {};
      }
      cached_prefix_log_z_ = lz;
      cached_prefix_log_z_valid_ = true;
    }
    const float pref_lz = use_exact_logz ? cached_prefix_log_z_ : 0.0f;
    for (size_t c = 0; c < n_cands; ++c) {
      if (encoded[c].empty()) continue;
      const int32_t id0 = encoded[c][0];
      if (id0 == unk_id_ || id0 < 0 || id0 >= cfg_.vocab) {
        scores[c] = kOovTokenPenalty;
      } else {
        scores[c] = RawTokenLogitLocked(cached_prefix_hidden_.data(), id0) - pref_lz;
      }
    }
    if (IsRequestStale(local_snap)) {
      SyncSessionLocked();
      return {};
    }
    return scores;
  }

  // Prefix-sort candidate indices so identical prefixes are contiguous for O(1) Trie grouping.
  std::vector<size_t> sorted_order(n_cands);
  std::iota(sorted_order.begin(), sorted_order.end(), size_t(0));
  std::stable_sort(
      sorted_order.begin(),
      sorted_order.end(),
      [&](size_t a, size_t b) { return encoded[a] < encoded[b]; });

  // Reset candidate Trie cache if prefix changed or steady-state node budget exceeded.
  if (cand_trie_prefix_ids_ != prefix_ids || cand_trie_node_count_ > 96) {
    InvalidateCandidateCacheLocked();
    cand_trie_prefix_ids_ = prefix_ids;
  }
  if (cand_trie_levels_.size() < max_feed_len) {
    cand_trie_levels_.resize(max_feed_len);
  }

  // Build / reuse prefix Trie paths for all candidates (indexed by original candidate index).
  std::vector<std::vector<int>> cand_node_paths(n_cands);
  for (size_t orig_idx : sorted_order) {
    const auto& ids = encoded[orig_idx];
    if (ids.size() <= 1) continue;
    const size_t feed_len = ids.size() - 1;
    auto& path = cand_node_paths[orig_idx];
    path.resize(feed_len);
    int parent = -1;
    for (size_t d = 0; d < feed_len; ++d) {
      const int32_t tid = ids[d];
      auto& level_vec = cand_trie_levels_[d];
      int found_idx = -1;
      // Reverse scan hits the immediately preceding sibling in O(1) for prefix-sorted candidates.
      for (int ni = static_cast<int>(level_vec.size()) - 1; ni >= 0; --ni) {
        if (level_vec[static_cast<size_t>(ni)].parent_idx == parent &&
            level_vec[static_cast<size_t>(ni)].token_id == tid) {
          found_idx = ni;
          break;
        }
      }
      if (found_idx < 0) {
        BeamNode node;
        node.token_id = tid;
        node.parent_idx = parent;
        node.kv_computed = false;
        node.log_z_computed = false;
        node.cached_log_z = 0.0f;
        found_idx = static_cast<int>(level_vec.size());
        level_vec.push_back(std::move(node));
        ++cand_trie_node_count_;
      }
      path[d] = found_idx;
      parent = found_idx;
    }
  }

  // Materialize uncomputed Trie nodes depth-by-depth in 4-way batches (padding 2..3 onto batch4).
  std::vector<std::vector<BeamNode>*> level_ptrs(max_feed_len, nullptr);
  for (size_t d = 0; d < max_feed_len; ++d) {
    level_ptrs[d] = &cand_trie_levels_[d];
  }
  for (size_t d = 0; d < max_feed_len; ++d) {
    auto& level_vec = cand_trie_levels_[d];
    int pending[4];
    int pending_count = 0;
    for (size_t ni = 0; ni < level_vec.size(); ++ni) {
      if (IsRequestStale(local_snap)) {
        InvalidateCandidateCacheLocked();
        SyncSessionLocked();
        return {};
      }
      if (!level_vec[ni].kv_computed) {
        pending[pending_count++] = static_cast<int>(ni);
        if (pending_count == 4) {
          if (!StepTreeNodesBatchLocked(
                  level_ptrs.data(), static_cast<int>(d), pending, 4, prefix_len, &local_snap)) {
            InvalidateCandidateCacheLocked();
            SyncSessionLocked();
            return {};
          }
          pending_count = 0;
        }
      }
    }
    if (pending_count > 0) {
      if (!StepTreeNodesBatchLocked(
              level_ptrs.data(), static_cast<int>(d), pending, pending_count, prefix_len, &local_snap)) {
        InvalidateCandidateCacheLocked();
        SyncSessionLocked();
        return {};
      }
    }
  }

  // Batch exact logZ across prefix hidden + all needed uncached Trie nodes in one pass.
  if (use_exact_logz) {
    struct PendingLogZ {
      int level;  // -1 for prefix hidden
      int idx;
    };
    std::vector<PendingLogZ> pending_lz;
    std::vector<const float*> pending_h;
    if (need_prefix_logz && !cached_prefix_log_z_valid_) {
      pending_lz.push_back(PendingLogZ{-1, 0});
      pending_h.push_back(cached_prefix_hidden_.data());
    }
    std::vector<std::vector<uint8_t>> queued(max_feed_len);
    for (size_t d = 0; d < max_feed_len; ++d) {
      queued[d].assign(cand_trie_levels_[d].size(), 0u);
    }
    for (size_t c = 0; c < n_cands; ++c) {
      const auto& ids = encoded[c];
      if (ids.size() <= 1) continue;
      const auto& path = cand_node_paths[c];
      for (size_t d = 0; d < path.size(); ++d) {
        const int32_t next_id = ids[d + 1];
        if (next_id == unk_id_ || next_id < 0 || next_id >= cfg_.vocab) continue;
        const size_t ni = static_cast<size_t>(path[d]);
        if (!cand_trie_levels_[d][ni].log_z_computed && !queued[d][ni]) {
          queued[d][ni] = 1u;
          pending_lz.push_back(PendingLogZ{static_cast<int>(d), path[d]});
          pending_h.push_back(cand_trie_levels_[d][ni].hidden.data());
        }
      }
    }
    if (!pending_lz.empty()) {
      std::vector<float> computed_log_z(pending_lz.size(), 0.0f);
      if (!ComputeVocabLogZBatchPaddedLocked(
              pending_h.data(),
              static_cast<int>(pending_h.size()),
              computed_log_z.data(),
              &local_snap)) {
        InvalidateCandidateCacheLocked();
        SyncSessionLocked();
        return {};
      }
      for (size_t i = 0; i < pending_lz.size(); ++i) {
        if (pending_lz[i].level == -1) {
          cached_prefix_log_z_ = computed_log_z[i];
          cached_prefix_log_z_valid_ = true;
        } else {
          BeamNode& node =
              cand_trie_levels_[static_cast<size_t>(pending_lz[i].level)]
                               [static_cast<size_t>(pending_lz[i].idx)];
          node.cached_log_z = computed_log_z[i];
          node.log_z_computed = true;
        }
      }
    }
  }

  // Map scores directly back to caller's original candidate indices.
  const float pref_lz = use_exact_logz ? cached_prefix_log_z_ : 0.0f;
  for (size_t c = 0; c < n_cands; ++c) {
    const auto& ids = encoded[c];
    if (ids.empty()) {
      scores[c] = -1e6f;
      continue;
    }
    const int32_t id0 = ids[0];
    double total_lp = 0.0;
    if (id0 == unk_id_ || id0 < 0 || id0 >= cfg_.vocab) {
      total_lp = static_cast<double>(kOovTokenPenalty);
    } else {
      total_lp = static_cast<double>(
          RawTokenLogitLocked(cached_prefix_hidden_.data(), id0) - pref_lz);
    }
    const auto& path = cand_node_paths[c];
    for (size_t d = 0; d < path.size(); ++d) {
      const int32_t next_id = ids[d + 1];
      if (next_id == unk_id_ || next_id < 0 || next_id >= cfg_.vocab) {
        total_lp += static_cast<double>(kOovTokenPenalty);
      } else {
        const BeamNode& node = cand_trie_levels_[d][static_cast<size_t>(path[d])];
        const float lz = use_exact_logz ? node.cached_log_z : 0.0f;
        total_lp += static_cast<double>(RawTokenLogitLocked(node.hidden.data(), next_id) - lz);
      }
    }
    scores[c] = static_cast<float>(total_lp / static_cast<double>(ids.size()));
  }

  // Keep steady-state candidate Trie cache bounded in memory.
  if (cand_trie_node_count_ > 128) {
    InvalidateCandidateCacheLocked();
  }

  if (IsRequestStale(local_snap)) {
    SyncSessionLocked();
    return {};
  }
  return scores;
}

}  // namespace typeneo
