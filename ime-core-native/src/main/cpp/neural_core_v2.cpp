// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "neural_core_v2.h"

#include <algorithm>
#include <array>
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
#include <unordered_set>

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

#if defined(_WIN32)
#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#else
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace typeneo::v2 {
namespace {

constexpr float kUnkTokenPenalty = -11.5f;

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

inline float fp16ToFp32(uint16_t h) noexcept {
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

inline bool isUtf8Cont(uint8_t b) noexcept {
  return (b & 0xC0u) == 0x80u;
}

bool decodeSingleUtf8Codepoint(const std::string& s, uint32_t* out_cp) noexcept {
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
// Minimal zero-dependency RFC-8259 JSON parser for safetensors metadata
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
      if (c == ' ' || c == '\t' || c == '\r' || c == '\n') ++pos_;
      else break;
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
                AppendUtf8(cp, out);
              } else {
                AppendUtf8(u1, out);
                AppendUtf8(u2, out);
              }
            } else {
              AppendUtf8(u1, out);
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

int parseMetaInt(const JsonValue* meta, const char* key, int fallback) {
  if (!meta) return fallback;
  const JsonValue* v = meta->get(key);
  if (!v) return fallback;
  if (v->type == JsonValue::Type::kNumber) return static_cast<int>(v->int_val);
  if (v->type == JsonValue::Type::kString) {
    try { return std::stoi(v->str_val); } catch (...) { return fallback; }
  }
  return fallback;
}

float parseMetaFloat(const JsonValue* meta, const char* key, float fallback) {
  if (!meta) return fallback;
  const JsonValue* v = meta->get(key);
  if (!v) return fallback;
  if (v->type == JsonValue::Type::kNumber) return static_cast<float>(v->num_val);
  if (v->type == JsonValue::Type::kString) {
    try { return std::stof(v->str_val); } catch (...) { return fallback; }
  }
  return fallback;
}

bool parseMetaBool(const JsonValue* meta, const char* key, bool fallback) {
  if (!meta) return fallback;
  const JsonValue* v = meta->get(key);
  if (!v) return fallback;
  if (v->type == JsonValue::Type::kBool) return v->bool_val;
  if (v->type == JsonValue::Type::kString) {
    if (v->str_val == "true" || v->str_val == "1") return true;
    if (v->str_val == "false" || v->str_val == "0") return false;
  }
  return fallback;
}

// ============================================================================
// SIMD / NEON / Dual-Q8 SDOT / Q4_0 Kernels
// ============================================================================
inline float dotF32(const float* a, const float* b, size_t n) noexcept {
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

inline float dotI8F32(const int8_t* w, const float* x, size_t n) noexcept {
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
    acc0 = vfmaq_f32(acc0, vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_lo))), vld1q_f32(x + i));
    acc1 = vfmaq_f32(acc1, vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_lo))), vld1q_f32(x + i + 4));
    acc2 = vfmaq_f32(acc2, vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16_hi))), vld1q_f32(x + i + 8));
    acc3 = vfmaq_f32(acc3, vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16_hi))), vld1q_f32(x + i + 12));
  }
  float sum = vaddvq_f32(vaddq_f32(vaddq_f32(acc0, acc1), vaddq_f32(acc2, acc3)));
  for (; i < n; ++i) sum += static_cast<float>(w[i]) * x[i];
  return sum;
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  for (; i + 4 <= n; i += 4) {
    s0 += static_cast<float>(w[i + 0]) * x[i + 0];
    s1 += static_cast<float>(w[i + 1]) * x[i + 1];
    s2 += static_cast<float>(w[i + 2]) * x[i + 2];
    s3 += static_cast<float>(w[i + 3]) * x[i + 3];
  }
  float sum = (s0 + s1) + (s2 + s3);
  for (; i < n; ++i) sum += static_cast<float>(w[i]) * x[i];
  return sum;
#endif
}

inline float dotF16F32(const uint16_t* w, const float* x, size_t n) noexcept {
  float sum = 0.0f;
  for (size_t i = 0; i < n; ++i) sum += fp16ToFp32(w[i]) * x[i];
  return sum;
}

// Q4_0 group-32 dot product:
//   packed U8 row [cols/2]: low nibble = even col 2k = (q + 8) & 0xF, high nibble = odd col 2k+1
//   scales F32 row [cols/32]: group_scale = max_abs / 7.0f
inline float dotQ4_0F32(
    const uint8_t* w_packed,
    const float* group_scales,
    const float* x,
    size_t cols) noexcept {
  const size_t n_groups = cols / 32u;
  float total = 0.0f;
  for (size_t g = 0; g < n_groups; ++g) {
    const uint8_t* wp = w_packed + g * 16u;
    const float* xp = x + g * 32u;
    float gsum = 0.0f;
#if defined(__aarch64__)
    const uint8x16_t raw = vld1q_u8(wp);
    const uint8x16_t mask0f = vdupq_n_u8(0x0Fu);
    const int8x16_t bias8 = vdupq_n_s8(8);
    const int8x16_t q_even = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask0f)), bias8);
    const int8x16_t q_odd = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), bias8);
    // Zip even/odd back into [0..31] order
    const int8x16x2_t zipped = vzipq_s8(q_even, q_odd);
    float32x4_t a0 = vdupq_n_f32(0.0f);
    float32x4_t a1 = vdupq_n_f32(0.0f);
    for (int half = 0; half < 2; ++half) {
      const int8x16_t qv = zipped.val[half];
      const int16x8_t lo = vmovl_s8(vget_low_s8(qv));
      const int16x8_t hi = vmovl_s8(vget_high_s8(qv));
      const float* xh = xp + half * 16;
      a0 = vfmaq_f32(a0, vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo))), vld1q_f32(xh + 0));
      a1 = vfmaq_f32(a1, vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo))), vld1q_f32(xh + 4));
      a0 = vfmaq_f32(a0, vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi))), vld1q_f32(xh + 8));
      a1 = vfmaq_f32(a1, vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi))), vld1q_f32(xh + 12));
    }
    gsum = vaddvq_f32(vaddq_f32(a0, a1));
#else
    float s0 = 0.0f, s1 = 0.0f;
    for (size_t b = 0; b < 16; ++b) {
      const uint8_t byte = wp[b];
      const int q0 = static_cast<int>(byte & 0x0Fu) - 8;
      const int q1 = static_cast<int>(byte >> 4) - 8;
      s0 += static_cast<float>(q0) * xp[b * 2u + 0u];
      s1 += static_cast<float>(q1) * xp[b * 2u + 1u];
    }
    gsum = s0 + s1;
#endif
    total += gsum * group_scales[g];
  }
  return total;
}

inline void dotQ4_0F32x4(
    const uint8_t* w_packed,
    const float* group_scales,
    const float* x0,
    const float* x1,
    const float* x2,
    const float* x3,
    size_t cols,
    float& out0,
    float& out1,
    float& out2,
    float& out3) noexcept {
  const size_t n_groups = cols / 32u;
  float t0 = 0.0f, t1 = 0.0f, t2 = 0.0f, t3 = 0.0f;
  for (size_t g = 0; g < n_groups; ++g) {
    const uint8_t* wp = w_packed + g * 16u;
    const float gs = group_scales[g];
    const size_t off = g * 32u;
    float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
    for (size_t b = 0; b < 16; ++b) {
      const uint8_t byte = wp[b];
      const float q0 = static_cast<float>(static_cast<int>(byte & 0x0Fu) - 8);
      const float q1 = static_cast<float>(static_cast<int>(byte >> 4) - 8);
      const size_t k0 = off + b * 2u;
      const size_t k1 = k0 + 1u;
      s0 += q0 * x0[k0] + q1 * x0[k1];
      s1 += q0 * x1[k0] + q1 * x1[k1];
      s2 += q0 * x2[k0] + q1 * x2[k1];
      s3 += q0 * x3[k0] + q1 * x3[k1];
    }
    t0 += s0 * gs;
    t1 += s1 * gs;
    t2 += s2 * gs;
    t3 += s3 * gs;
  }
  out0 = t0;
  out1 = t1;
  out2 = t2;
  out3 = t3;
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
    float& out3) noexcept {
  size_t i = 0;
#if defined(__aarch64__)
  float32x4_t a0 = vdupq_n_f32(0.0f), b0 = vdupq_n_f32(0.0f);
  float32x4_t a1 = vdupq_n_f32(0.0f), b1 = vdupq_n_f32(0.0f);
  float32x4_t a2 = vdupq_n_f32(0.0f), b2 = vdupq_n_f32(0.0f);
  float32x4_t a3 = vdupq_n_f32(0.0f), b3 = vdupq_n_f32(0.0f);
  for (; i + 16 <= n; i += 16) {
    int8x16_t w8 = vld1q_s8(w + i);
    int16x8_t wlo = vmovl_s8(vget_low_s8(w8));
    int16x8_t whi = vmovl_s8(vget_high_s8(w8));
    float32x4_t wf0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(wlo)));
    float32x4_t wf1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(wlo)));
    float32x4_t wf2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(whi)));
    float32x4_t wf3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(whi)));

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
#else
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
#endif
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
    float& out3) noexcept {
  float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
  for (size_t i = 0; i < n; ++i) {
    const float wf = w[i];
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
// ARMv8.2 Dual-Q8 SDOT Kernels (I8 + Q4_0), strictly isolated under target("dotprod")
// ============================================================================
#if defined(__aarch64__)
inline void quantizeF32ToDualQ8(
    const float* x,
    size_t cols,
    int8_t* q_hi,
    int8_t* q_lo,
    float& out_s_hi,
    float& out_s_lo) noexcept {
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
    float* output) noexcept {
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
    if (bias) fsum = vaddq_f32(fsum, vld1q_f32(bias + r));
    vst1q_f32(output + r, fsum);
  }
  for (; r < r_end; ++r) {
    const int8_t* wr = w_base + r * cols;
    int32x4_t ah = vdupq_n_s32(0), al = vdupq_n_s32(0);
    for (size_t i = 0; i < n16; i += 16) {
      const int8x16_t wv = vld1q_s8(wr + i);
      ah = vdotq_s32(ah, wv, vld1q_s8(xq_hi + i));
      al = vdotq_s32(al, wv, vld1q_s8(xq_lo + i));
    }
    float sum = static_cast<float>(vaddvq_s32(ah)) * s_hi +
                static_cast<float>(vaddvq_s32(al)) * s_lo;
    for (size_t i = n16; i < cols; ++i) sum += static_cast<float>(wr[i]) * x_f32[i];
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
    float* y3) noexcept {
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

__attribute__((target("dotprod"), noinline))
static void gemvQ4_0DualQ8SdotRange(
    const uint8_t* w_base,
    const float* w_scales,
    const float* bias,
    const int8_t* xq_hi,
    const int8_t* xq_lo,
    float s_hi,
    float s_lo,
    size_t cols,
    size_t r_begin,
    size_t r_end,
    float* output) noexcept {
  const size_t n_groups = cols / 32u;
  const size_t row_bytes = cols / 2u;
  const uint8x16_t mask0f = vdupq_n_u8(0x0Fu);
  const int8x16_t bias8 = vdupq_n_s8(8);

  for (size_t r = r_begin; r < r_end; ++r) {
    const uint8_t* wr = w_base + r * row_bytes;
    const float* sr = w_scales + r * n_groups;
    float total = 0.0f;
    for (size_t g = 0; g < n_groups; ++g) {
      const uint8x16_t raw = vld1q_u8(wr + g * 16u);
      const int8x16_t q_even = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask0f)), bias8);
      const int8x16_t q_odd = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), bias8);
      const int8x16x2_t z = vzipq_s8(q_even, q_odd);
      const size_t off = g * 32u;
      int32x4_t ah = vdupq_n_s32(0);
      int32x4_t al = vdupq_n_s32(0);
      ah = vdotq_s32(ah, z.val[0], vld1q_s8(xq_hi + off));
      al = vdotq_s32(al, z.val[0], vld1q_s8(xq_lo + off));
      ah = vdotq_s32(ah, z.val[1], vld1q_s8(xq_hi + off + 16));
      al = vdotq_s32(al, z.val[1], vld1q_s8(xq_lo + off + 16));
      const float gsum = static_cast<float>(vaddvq_s32(ah)) * s_hi +
                         static_cast<float>(vaddvq_s32(al)) * s_lo;
      total += gsum * sr[g];
    }
    if (bias) total += bias[r];
    output[r] = total;
  }
}

template <int kBatch>
__attribute__((target("dotprod"), noinline))
static void gemmQ4_0DualQ8x4SdotRange(
    const uint8_t* w_base,
    const float* w_scales,
    const float* bias,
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
    float* y3) noexcept {
  const size_t n_groups = cols / 32u;
  const size_t row_bytes = cols / 2u;
  const uint8x16_t mask0f = vdupq_n_u8(0x0Fu);
  const int8x16_t bias8 = vdupq_n_s8(8);
  const float32x4_t vs_hi = vld1q_f32(s_hi);
  const float32x4_t vs_lo = vld1q_f32(s_lo);

  for (size_t r = r_begin; r < r_end; ++r) {
    const uint8_t* wr = w_base + r * row_bytes;
    const float* sr = w_scales + r * n_groups;
    float32x4_t acc = vdupq_n_f32(bias ? bias[r] : 0.0f);
    for (size_t g = 0; g < n_groups; ++g) {
      const uint8x16_t raw = vld1q_u8(wr + g * 16u);
      const int8x16_t q_even = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask0f)), bias8);
      const int8x16_t q_odd = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), bias8);
      const int8x16x2_t z = vzipq_s8(q_even, q_odd);
      const size_t off = g * 32u;

      int32x4_t h0 = vdupq_n_s32(0), l0 = vdupq_n_s32(0);
      int32x4_t h1 = vdupq_n_s32(0), l1 = vdupq_n_s32(0);
      int32x4_t h2 = vdupq_n_s32(0), l2 = vdupq_n_s32(0);
      int32x4_t h3 = vdupq_n_s32(0), l3 = vdupq_n_s32(0);

      h0 = vdotq_s32(h0, z.val[0], vld1q_s8(xh0 + off));
      l0 = vdotq_s32(l0, z.val[0], vld1q_s8(xl0 + off));
      h0 = vdotq_s32(h0, z.val[1], vld1q_s8(xh0 + off + 16));
      l0 = vdotq_s32(l0, z.val[1], vld1q_s8(xl0 + off + 16));

      h1 = vdotq_s32(h1, z.val[0], vld1q_s8(xh1 + off));
      l1 = vdotq_s32(l1, z.val[0], vld1q_s8(xl1 + off));
      h1 = vdotq_s32(h1, z.val[1], vld1q_s8(xh1 + off + 16));
      l1 = vdotq_s32(l1, z.val[1], vld1q_s8(xl1 + off + 16));

      h2 = vdotq_s32(h2, z.val[0], vld1q_s8(xh2 + off));
      l2 = vdotq_s32(l2, z.val[0], vld1q_s8(xl2 + off));
      h2 = vdotq_s32(h2, z.val[1], vld1q_s8(xh2 + off + 16));
      l2 = vdotq_s32(l2, z.val[1], vld1q_s8(xl2 + off + 16));

      h3 = vdotq_s32(h3, z.val[0], vld1q_s8(xh3 + off));
      l3 = vdotq_s32(l3, z.val[0], vld1q_s8(xl3 + off));
      h3 = vdotq_s32(h3, z.val[1], vld1q_s8(xh3 + off + 16));
      l3 = vdotq_s32(l3, z.val[1], vld1q_s8(xl3 + off + 16));

      const int32x4_t sh = vpaddq_s32(vpaddq_s32(h0, h1), vpaddq_s32(h2, h3));
      const int32x4_t sl = vpaddq_s32(vpaddq_s32(l0, l1), vpaddq_s32(l2, l3));
      const float32x4_t gsum =
          vfmaq_f32(vmulq_f32(vcvtq_f32_s32(sh), vs_hi), vcvtq_f32_s32(sl), vs_lo);
      acc = vfmaq_n_f32(acc, gsum, sr[g]);
    }
    y0[r] = vgetq_lane_f32(acc, 0);
    y1[r] = vgetq_lane_f32(acc, 1);
    if constexpr (kBatch >= 3) y2[r] = vgetq_lane_f32(acc, 2);
    if constexpr (kBatch >= 4) y3[r] = vgetq_lane_f32(acc, 3);
  }
}
#endif

// ============================================================================
// Vectorized Elementwise Math (LayerNorm, RMSNorm, GELU, SiLU, Softmax, RoPE)
// ============================================================================
#if defined(__aarch64__)
inline float32x4_t fastExp4(float32x4_t x) noexcept {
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
  return vbslq_f32(underflow, vdupq_n_f32(0.0f), vmulq_f32(p, pow2n));
}
#endif

inline void addVecF32(float* dst, const float* src, int n) noexcept {
  int i = 0;
#if defined(__aarch64__)
  for (; i + 4 <= n; i += 4) {
    vst1q_f32(dst + i, vaddq_f32(vld1q_f32(dst + i), vld1q_f32(src + i)));
  }
#endif
  for (; i < n; ++i) dst[i] += src[i];
}

inline void accumScaledF32(float* out, const float* v, float weight, int n) noexcept {
  int d = 0;
#if defined(__aarch64__)
  const float32x4_t wv = vdupq_n_f32(weight);
  for (; d + 4 <= n; d += 4) {
    vst1q_f32(out + d, vfmaq_f32(vld1q_f32(out + d), vld1q_f32(v + d), wv));
  }
#endif
  for (; d < n; ++d) out[d] += weight * v[d];
}

inline void layerNorm(const float* x, const float* w, const float* b, float* out, int n) noexcept {
  double sum = 0.0;
  for (int i = 0; i < n; ++i) sum += static_cast<double>(x[i]);
  const float mean = static_cast<float>(sum / static_cast<double>(n));
  double var_sum = 0.0;
  for (int i = 0; i < n; ++i) {
    const float d = x[i] - mean;
    var_sum += static_cast<double>(d) * static_cast<double>(d);
  }
  const float inv_std = 1.0f / std::sqrt(static_cast<float>(var_sum / static_cast<double>(n)) + 1e-5f);
  int i = 0;
#if defined(__aarch64__)
  const float32x4_t vmean = vdupq_n_f32(mean);
  const float32x4_t vinv = vdupq_n_f32(inv_std);
  for (; i + 4 <= n; i += 4) {
    float32x4_t norm = vmulq_f32(vsubq_f32(vld1q_f32(x + i), vmean), vinv);
    vst1q_f32(out + i, vfmaq_f32(vld1q_f32(b + i), norm, vld1q_f32(w + i)));
  }
#endif
  for (; i < n; ++i) out[i] = (x[i] - mean) * inv_std * w[i] + b[i];
}

inline void rmsNorm(const float* x, const float* w, float eps, float* out, int n) noexcept {
  int i = 0;
  float ss = 0.0f;
#if defined(__aarch64__)
  float32x4_t a0 = vdupq_n_f32(0.0f);
  float32x4_t a1 = vdupq_n_f32(0.0f);
  for (; i + 8 <= n; i += 8) {
    float32x4_t x0 = vld1q_f32(x + i);
    float32x4_t x1 = vld1q_f32(x + i + 4);
    a0 = vfmaq_f32(a0, x0, x0);
    a1 = vfmaq_f32(a1, x1, x1);
  }
  for (; i + 4 <= n; i += 4) {
    float32x4_t x0 = vld1q_f32(x + i);
    a0 = vfmaq_f32(a0, x0, x0);
  }
  ss = vaddvq_f32(vaddq_f32(a0, a1));
  for (; i < n; ++i) ss += x[i] * x[i];
#else
  double dss = 0.0;
  for (int k = 0; k < n; ++k) dss += static_cast<double>(x[k]) * static_cast<double>(x[k]);
  ss = static_cast<float>(dss);
#endif
  const float inv_rms = 1.0f / std::sqrt(ss / static_cast<float>(n) + eps);
  i = 0;
#if defined(__aarch64__)
  const float32x4_t vinv = vdupq_n_f32(inv_rms);
  for (; i + 4 <= n; i += 4) {
    vst1q_f32(out + i, vmulq_f32(vmulq_f32(vld1q_f32(x + i), vinv), vld1q_f32(w + i)));
  }
#endif
  for (; i < n; ++i) out[i] = x[i] * inv_rms * w[i];
}

inline void geluInplace(float* data, int n, bool use_tanh) noexcept {
  int i = 0;
#if defined(__aarch64__)
  if (use_tanh) {
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const float32x4_t v_one = vdupq_n_f32(1.0f);
    const float32x4_t v_c = vdupq_n_f32(0.044715f);
    const float32x4_t v_s2p = vdupq_n_f32(0.7978845608028654f);
    const float32x4_t v_neg2 = vdupq_n_f32(-2.0f);
    for (; i + 4 <= n; i += 4) {
      float32x4_t x = vld1q_f32(data + i);
      float32x4_t inner = vmulq_f32(v_s2p, vfmaq_f32(x, v_c, vmulq_f32(vmulq_f32(x, x), x)));
      float32x4_t t = fastExp4(vmulq_f32(vabsq_f32(inner), v_neg2));
      float32x4_t num = vbslq_f32(vcgeq_f32(inner, v_zero), v_one, t);
      vst1q_f32(data + i, vmulq_f32(x, vdivq_f32(num, vaddq_f32(v_one, t))));
    }
  }
#endif
  for (; i < n; ++i) {
    const float x = data[i];
    if (use_tanh) {
      constexpr float kSqrt2OverPi = 0.7978845608028654f;
      data[i] = 0.5f * x * (1.0f + std::tanh(kSqrt2OverPi * (x + 0.044715f * x * x * x)));
    } else {
      constexpr float kInvSqrt2 = 0.7071067811865475f;
      data[i] = 0.5f * x * (1.0f + std::erff(x * kInvSqrt2));
    }
  }
}

// SwiGLU activation: gate[i] = silu(gate[i]) * up[i]
inline void swigluInplace(float* gate, const float* up, int n) noexcept {
  int i = 0;
#if defined(__aarch64__)
  const float32x4_t v_one = vdupq_n_f32(1.0f);
  for (; i + 4 <= n; i += 4) {
    float32x4_t g = vld1q_f32(gate + i);
    float32x4_t u = vld1q_f32(up + i);
    float32x4_t sig = vdivq_f32(v_one, vaddq_f32(v_one, fastExp4(vnegq_f32(g))));
    vst1q_f32(gate + i, vmulq_f32(vmulq_f32(g, sig), u));
  }
#endif
  for (; i < n; ++i) {
    const float g = gate[i];
    const float sig = 1.0f / (1.0f + std::exp(-g));
    gate[i] = (g * sig) * up[i];
  }
}

inline void softmaxInplace(float* scores, int n) noexcept {
  if (n <= 0) return;
  float max_v = scores[0];
  for (int i = 1; i < n; ++i) {
    if (scores[i] > max_v) max_v = scores[i];
  }
  int i = 0;
  float sum = 0.0f;
#if defined(__aarch64__)
  const float32x4_t vmax = vdupq_n_f32(max_v);
  float32x4_t acc = vdupq_n_f32(0.0f);
  for (; i + 4 <= n; i += 4) {
    float32x4_t e = fastExp4(vsubq_f32(vld1q_f32(scores + i), vmax));
    vst1q_f32(scores + i, e);
    acc = vaddq_f32(acc, e);
  }
  sum = vaddvq_f32(acc);
#endif
  for (; i < n; ++i) {
    const float e = std::exp(scores[i] - max_v);
    scores[i] = e;
    sum += e;
  }
  const float inv = (sum > 0.0f) ? (1.0f / sum) : 0.0f;
  for (int k = 0; k < n; ++k) scores[k] *= inv;
}

inline float logSumExpF32(const float* logits, int n) noexcept {
  if (n <= 0) return 0.0f;
  float max_v = logits[0];
  for (int i = 1; i < n; ++i) {
    if (logits[i] > max_v) max_v = logits[i];
  }
  int i = 0;
  float sum = 0.0f;
#if defined(__aarch64__)
  const float32x4_t vmax = vdupq_n_f32(max_v);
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
  for (; i < n; ++i) sum += std::exp(logits[i] - max_v);
  return max_v + std::log(std::max(1e-30f, sum));
}

// NeoX half-split RoPE:
//   y[i]      = x[i] * cos[i] - x[i + half] * sin[i]
//   y[i+half] = x[i + half] * cos[i] + x[i] * sin[i]
inline void applyRopeHeadInplace(
    float* vec,
    const float* cos_row,
    const float* sin_row,
    int head_dim) noexcept {
  const int half = head_dim / 2;
  for (int i = 0; i < half; ++i) {
    const float x1 = vec[i];
    const float x2 = vec[i + half];
    const float c = cos_row[i];
    const float s = sin_row[i];
    vec[i] = x1 * c - x2 * s;
    vec[i + half] = x2 * c + x1 * s;
  }
}

// Compute RoPE-rotated dot(q_rot, rope(k_raw, pos)) without modifying k_raw in KV cache:
// Because rotation is orthogonal, we can apply rope(k_raw, pos) on the fly in registers!
inline float dotQRotWithPreRopeK(
    const float* q_rot,
    const float* k_raw,
    const float* cos_row,
    const float* sin_row,
    int head_dim) noexcept {
  const int half = head_dim / 2;
  float sum = 0.0f;
  for (int i = 0; i < half; ++i) {
    const float k1 = k_raw[i];
    const float k2 = k_raw[i + half];
    const float c = cos_row[i];
    const float s = sin_row[i];
    const float rk1 = k1 * c - k2 * s;
    const float rk2 = k2 * c + k1 * s;
    sum += q_rot[i] * rk1 + q_rot[i + half] * rk2;
  }
  return sum;
}

// Safetensors parsing helpers supporting F32, F16, I8, and Q4_0 (U8 packed nibbles)
bool parseTensorSlice(
    const JsonValue& hdr,
    const std::string& name,
    const uint8_t* data_base,
    size_t data_region_size,
    TensorSlice& out) {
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
  bool is_q4_u8 = false;
  if (dtype_v->str_val == "F32") {
    out.dtype = WeightDType::kF32;
    elem_bytes = 4;
  } else if (dtype_v->str_val == "F16") {
    out.dtype = WeightDType::kF16;
    elem_bytes = 2;
  } else if (dtype_v->str_val == "I8") {
    out.dtype = WeightDType::kI8;
    elem_bytes = 1;
  } else if (dtype_v->str_val == "U8") {
    out.dtype = WeightDType::kQ4_0;
    elem_bytes = 1;
    is_q4_u8 = true;
  } else {
    return false;
  }

  size_t rows = 1;
  size_t raw_cols = 1;
  if (shape_v->arr_val.size() == 1) {
    rows = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[0].int_val));
    raw_cols = 1;
  } else if (shape_v->arr_val.size() == 2) {
    rows = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[0].int_val));
    raw_cols = static_cast<size_t>(std::max<int64_t>(0, shape_v->arr_val[1].int_val));
  } else {
    return false;
  }

  const int64_t start_i = offsets_v->arr_val[0].int_val;
  const int64_t end_i = offsets_v->arr_val[1].int_val;
  if (start_i < 0 || end_i < start_i) return false;
  const size_t start = static_cast<size_t>(start_i);
  const size_t end = static_cast<size_t>(end_i);
  if (end > data_region_size) return false;
  const size_t expected_bytes = rows * raw_cols * elem_bytes;
  if (end - start != expected_bytes) return false;

  out.data = data_base + start;
  out.rows = rows;
  out.cols = is_q4_u8 ? (raw_cols * 2u) : raw_cols;
  out.byte_size = expected_bytes;
  return true;
}

bool parseF32Vec(
    const JsonValue& hdr,
    const std::string& name,
    const uint8_t* data_base,
    size_t data_region_size,
    size_t expected_len,
    const float*& out_ptr) {
  TensorSlice ts;
  if (!parseTensorSlice(hdr, name, data_base, data_region_size, ts)) return false;
  if (ts.dtype != WeightDType::kF32 || ts.rows * ts.cols != expected_len) return false;
  out_ptr = reinterpret_cast<const float*>(ts.data);
  return true;
}

bool parseLinearOp(
    const JsonValue& hdr,
    const std::string& prefix,
    const uint8_t* data_base,
    size_t data_region_size,
    size_t expected_rows,
    size_t expected_cols,
    LinearOp& out) {
  if (!parseTensorSlice(hdr, prefix + ".weight", data_base, data_region_size, out.weight)) {
    return false;
  }
  if (out.weight.rows != expected_rows || out.weight.cols != expected_cols) {
    return false;
  }
  out.scale = nullptr;
  if (out.weight.dtype == WeightDType::kI8) {
    if (!parseF32Vec(hdr, prefix + ".weight.scale", data_base, data_region_size,
                     expected_rows, out.scale)) {
      return false;
    }
  } else if (out.weight.dtype == WeightDType::kQ4_0) {
    if ((expected_cols % 32u) != 0) return false;
    const size_t expected_scales = expected_rows * (expected_cols / 32u);
    if (!parseF32Vec(hdr, prefix + ".weight.scale", data_base, data_region_size,
                     expected_scales, out.scale)) {
      return false;
    }
  }
  out.bias = nullptr;
  if (hdr.get(prefix + ".bias") != nullptr) {
    if (!parseF32Vec(hdr, prefix + ".bias", data_base, data_region_size,
                     expected_rows, out.bias)) {
      return false;
    }
  }
  return true;
}

}  // namespace

// ============================================================================
// Persistent Zero-Allocation MiniThreadPool (includes #20 reload reset fix!)
// ============================================================================
class NeuralCoreV2::MiniThreadPool {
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
          if ((++iter & 63) == 0 && std::chrono::steady_clock::now() >= spin_deadline) {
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

// ============================================================================
// NeuralCoreV2 Lifecycle
// ============================================================================
NeuralCoreV2::NeuralCoreV2() : pool_(std::make_unique<MiniThreadPool>()) {
#if defined(__aarch64__)
  use_sdot_ = cpuSupportsDotProd();
#endif
}

NeuralCoreV2::~NeuralCoreV2() {
  Unload();
}

void NeuralCoreV2::SetLastError(const std::string& msg) const {
  std::lock_guard<std::mutex> lk(error_mutex_);
  last_error_ = msg;
}

std::string NeuralCoreV2::GetLastError() const {
  std::lock_guard<std::mutex> lk(error_mutex_);
  return last_error_;
}

bool NeuralCoreV2::IsLoaded() const noexcept {
  return loaded_.load(std::memory_order_acquire);
}

ModelFormat NeuralCoreV2::LoadedFormat() const noexcept {
  if (!IsLoaded()) return ModelFormat::kNone;
  return cfg_.format;
}

void NeuralCoreV2::CancelPending(bool clear_prefix_cache) {
  cancel_gen_.fetch_add(1, std::memory_order_acq_rel);
  if (clear_prefix_cache) {
    clear_cache_flag_.store(true, std::memory_order_release);
  }
}

void NeuralCoreV2::ClearBeamCache() {
  std::lock_guard<std::mutex> lk(mutex_);
  beam_levels_.clear();
}

void NeuralCoreV2::Unload() {
  CancelPending(true);
  std::lock_guard<std::mutex> lk(mutex_);
  UnloadLocked();
}

void NeuralCoreV2::UnloadLocked() {
  loaded_.store(false, std::memory_order_release);
  if (pool_) pool_->Shutdown();

  if (mmap_base_ != nullptr) {
#if defined(_WIN32)
    UnmapViewOfFile(mmap_base_);
    if (win_mapping_) {
      CloseHandle(static_cast<HANDLE>(win_mapping_));
      win_mapping_ = nullptr;
    }
    if (win_file_) {
      CloseHandle(static_cast<HANDLE>(win_file_));
      win_file_ = nullptr;
    }
#else
    munmap(const_cast<uint8_t*>(mmap_base_), mmap_size_);
    if (posix_fd_ >= 0) {
      close(posix_fd_);
      posix_fd_ = -1;
    }
#endif
    mmap_base_ = nullptr;
    mmap_size_ = 0;
  }
  clearAndShrink(owned_buf_);
  clearAndShrink(id_to_token_);
  cp_to_id_.clear();
  str_to_id_.clear();
  max_subword_bytes_ = 1;

  tok_emb_ = LinearOp{};
  pos_emb_ = TensorSlice{};
  v2_blocks_.clear();
  ln_f_w_ = nullptr;
  ln_f_b_ = nullptr;

  v3_blocks_.clear();
  rms_f_w_ = nullptr;
  has_aux_next2_ = false;
  aux_next2_ = LinearOp{};
  clearAndShrink(rope_cos_);
  clearAndShrink(rope_sin_);

  clearAndShrink(cached_prefix_tokens_);
  clearAndShrink(cached_prefix_kv_.k);
  clearAndShrink(cached_prefix_kv_.v);
  cached_prefix_kv_.len = 0;
  cached_prefix_kv_.total_seen = 0;
  clearAndShrink(cached_prefix_last_hidden_);
  cached_prefix_logz_ = 0.0f;
  has_cached_prefix_logz_ = false;
  has_cached_prefix_ = false;
  clearAndShrink(beam_cache_ctx_tokens_);
  beam_levels_.clear();
  clearAndShrink(scratch_logits_);
  clearAndShrink(scratch_batch_logits_);

  cfg_ = NeuralCoreConfig{};
}

bool NeuralCoreV2::Load(const std::string& safetensors_path, std::string* error_out) {
  auto fail = [&](const std::string& msg) -> bool {
    SetLastError(msg);
    if (error_out) *error_out = msg;
    UnloadLocked();
    return false;
  };

  // Signal cancellation BEFORE acquiring mutex_ so active inference yields immediately
  CancelPending(true);
  std::lock_guard<std::mutex> lk(mutex_);
  UnloadLocked();

  if (safetensors_path.empty()) return fail("Empty safetensors path");

  const uint8_t* raw_base = nullptr;
  size_t raw_size = 0;

#if defined(_WIN32)
  HANDLE hfile = CreateFileA(
      safetensors_path.c_str(),
      GENERIC_READ,
      FILE_SHARE_READ,
      nullptr,
      OPEN_EXISTING,
      FILE_ATTRIBUTE_NORMAL,
      nullptr);
  if (hfile == INVALID_HANDLE_VALUE) {
    return fail("Failed to open safetensors file: " + safetensors_path);
  }
  LARGE_INTEGER fsize{};
  if (!GetFileSizeEx(hfile, &fsize) || fsize.QuadPart < 16) {
    CloseHandle(hfile);
    return fail("Safetensors file too small");
  }
  HANDLE hmap = CreateFileMappingA(hfile, nullptr, PAGE_READONLY, 0, 0, nullptr);
  if (!hmap) {
    CloseHandle(hfile);
    return fail("CreateFileMapping failed");
  }
  void* view = MapViewOfFile(hmap, FILE_MAP_READ, 0, 0, 0);
  if (!view) {
    CloseHandle(hmap);
    CloseHandle(hfile);
    return fail("MapViewOfFile failed");
  }
  win_file_ = hfile;
  win_mapping_ = hmap;
  mmap_base_ = static_cast<const uint8_t*>(view);
  mmap_size_ = static_cast<size_t>(fsize.QuadPart);
  raw_base = mmap_base_;
  raw_size = mmap_size_;
#else
  const int fd = open(safetensors_path.c_str(), O_RDONLY);
  if (fd < 0) return fail("Failed to open safetensors file: " + safetensors_path);
  struct stat st{};
  if (fstat(fd, &st) != 0 || st.st_size < 16) {
    close(fd);
    return fail("Safetensors file too small");
  }
  void* view = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
  if (view == MAP_FAILED) {
    close(fd);
    return fail("mmap failed for safetensors");
  }
  posix_fd_ = fd;
  mmap_base_ = static_cast<const uint8_t*>(view);
  mmap_size_ = static_cast<size_t>(st.st_size);
  raw_base = mmap_base_;
  raw_size = mmap_size_;
#endif

  uint64_t hdr_len = 0;
  std::memcpy(&hdr_len, raw_base, 8);
  if (hdr_len == 0 || hdr_len > (64u << 20) || 8u + hdr_len > raw_size) {
    return fail("Invalid safetensors header length");
  }

  JsonValue hdr;
  JsonParser parser(reinterpret_cast<const char*>(raw_base + 8u), static_cast<size_t>(hdr_len));
  if (!parser.parse(hdr) || hdr.type != JsonValue::Type::kObject) {
    return fail("Failed to parse safetensors JSON header");
  }

  const uint8_t* data_base = raw_base + 8u + hdr_len;
  const size_t data_size = raw_size - (8u + hdr_len);

  const JsonValue* meta = hdr.get("__metadata__");
  if (!meta || meta->type != JsonValue::Type::kObject) {
    return fail("Missing __metadata__ in safetensors");
  }

  const JsonValue* fmt_v = meta->get("format");
  const std::string fmt_str = (fmt_v && fmt_v->type == JsonValue::Type::kString) ? fmt_v->str_val : "";

  if (fmt_str == "typeneo-lm-v3") {
    cfg_.format = ModelFormat::kV3TypeNeo;
  } else if (fmt_str == "chinese-ime-lm" || fmt_str.empty()) {
    cfg_.format = ModelFormat::kV2Gpt;
  } else {
    return fail("Unsupported safetensors format: " + fmt_str);
  }

  // Parse vocab JSON array
  const JsonValue* vocab_v = meta->get("vocab");
  if (!vocab_v || vocab_v->type != JsonValue::Type::kString) {
    return fail("Missing vocab string in __metadata__");
  }
  JsonValue vocab_arr;
  JsonParser vparser(vocab_v->str_val.data(), vocab_v->str_val.size());
  if (!vparser.parse(vocab_arr) || vocab_arr.type != JsonValue::Type::kArray ||
      vocab_arr.arr_val.empty()) {
    return fail("Invalid vocab JSON array");
  }

  cfg_.vocab_size = static_cast<int>(vocab_arr.arr_val.size());
  id_to_token_.resize(static_cast<size_t>(cfg_.vocab_size));
  cp_to_id_.reserve(static_cast<size_t>(cfg_.vocab_size));
  str_to_id_.reserve(static_cast<size_t>(cfg_.vocab_size));
  max_subword_bytes_ = 1;

  for (int i = 0; i < cfg_.vocab_size; ++i) {
    if (vocab_arr.arr_val[static_cast<size_t>(i)].type != JsonValue::Type::kString) {
      return fail("Non-string entry in vocab");
    }
    const std::string& tok = vocab_arr.arr_val[static_cast<size_t>(i)].str_val;
    id_to_token_[static_cast<size_t>(i)] = tok;
    uint32_t cp = 0;
    if (decodeSingleUtf8Codepoint(tok, &cp)) {
      if (cp_to_id_.find(cp) == cp_to_id_.end()) cp_to_id_[cp] = i;
    }
    // Register non-special multi-byte/subword tokens for greedy v3 tokenizer
    const bool is_special = (tok.size() >= 3 && tok.front() == '<' && tok.back() == '>');
    if (!is_special && !tok.empty()) {
      if (str_to_id_.find(tok) == str_to_id_.end()) {
        str_to_id_[tok] = i;
        if (tok.size() > max_subword_bytes_) max_subword_bytes_ = tok.size();
      }
    }
  }

  // Official `chinese-ime-lm` safetensors nests model dimensions inside a JSON string `__metadata__.config`,
  // while `typeneo-lm-v3` stores flat string keys directly in `__metadata__`. Support both cleanly!
  JsonValue config_obj;
  const JsonValue* cfg_json = nullptr;
  if (const JsonValue* cfg_str_v = meta->get("config")) {
    if (cfg_str_v->type == JsonValue::Type::kString && !cfg_str_v->str_val.empty()) {
      JsonParser cparser(cfg_str_v->str_val.data(), cfg_str_v->str_val.size());
      if (cparser.parse(config_obj) && config_obj.type == JsonValue::Type::kObject) {
        cfg_json = &config_obj;
      }
    } else if (cfg_str_v->type == JsonValue::Type::kObject) {
      cfg_json = cfg_str_v;
    }
  }
  auto readMetaInt = [&](const char* key, int fallback) -> int {
    if (meta->get(key) != nullptr) return parseMetaInt(meta, key, fallback);
    if (cfg_json && cfg_json->get(key) != nullptr) return parseMetaInt(cfg_json, key, fallback);
    return fallback;
  };
  auto readMetaFloat = [&](const char* key, float fallback) -> float {
    if (meta->get(key) != nullptr) return parseMetaFloat(meta, key, fallback);
    if (cfg_json && cfg_json->get(key) != nullptr) return parseMetaFloat(cfg_json, key, fallback);
    return fallback;
  };
  auto readMetaBool = [&](const char* key, bool fallback) -> bool {
    if (meta->get(key) != nullptr) return parseMetaBool(meta, key, fallback);
    if (cfg_json && cfg_json->get(key) != nullptr) return parseMetaBool(cfg_json, key, fallback);
    return fallback;
  };

  cfg_.n_layer = readMetaInt("n_layer", 0);
  cfg_.n_embd = readMetaInt("n_embd", 0);
  cfg_.n_head = readMetaInt("n_head", 0);
  cfg_.context = readMetaInt("context", cfg_.format == ModelFormat::kV3TypeNeo ? 256 : 64);
  cfg_.context_chars = readMetaInt("context_chars", cfg_.format == ModelFormat::kV3TypeNeo ? cfg_.context : 64);
  cfg_.bos_id = readMetaInt("bos_id", 2);
  cfg_.unk_id = readMetaInt("unk_id", 1);

  if (cfg_.n_layer <= 0 || cfg_.n_embd <= 0 || cfg_.n_head <= 0 ||
      (cfg_.n_embd % cfg_.n_head) != 0 || cfg_.context <= 0) {
    return fail("Invalid model dimensions in __metadata__");
  }
  cfg_.head_dim = cfg_.n_embd / cfg_.n_head;

  if (cfg_.format == ModelFormat::kV2Gpt) {
    cfg_.n_kv_head = cfg_.n_head;
    cfg_.ffn_dim = readMetaInt("ffn_dim", cfg_.n_embd * 4);
    cfg_.gelu_tanh = readMetaBool("gelu_tanh", false);
    cfg_.self_normalized = readMetaBool("self_normalized", false);

    if (!parseLinearOp(hdr, "tok", data_base, data_size,
                       static_cast<size_t>(cfg_.vocab_size),
                       static_cast<size_t>(cfg_.n_embd), tok_emb_)) {
      return fail("Failed to parse v2 tok.weight");
    }
    if (!parseTensorSlice(hdr, "pos.weight", data_base, data_size, pos_emb_)) {
      return fail("Failed to parse v2 pos.weight");
    }
    if (pos_emb_.dtype == WeightDType::kI8 || pos_emb_.dtype == WeightDType::kQ4_0) {
      return fail("v2 pos.weight must be F32 or F16 (quantized pos.weight rejected)");
    }
    if (pos_emb_.rows < static_cast<size_t>(cfg_.context) ||
        pos_emb_.cols != static_cast<size_t>(cfg_.n_embd)) {
      return fail("Invalid v2 pos.weight shape");
    }

    v2_blocks_.resize(static_cast<size_t>(cfg_.n_layer));
    for (int l = 0; l < cfg_.n_layer; ++l) {
      const std::string p = "blocks." + std::to_string(l);
      auto& blk = v2_blocks_[static_cast<size_t>(l)];
      if (!parseF32Vec(hdr, p + ".ln1.weight", data_base, data_size, cfg_.n_embd, blk.ln1_w) ||
          !parseF32Vec(hdr, p + ".ln1.bias", data_base, data_size, cfg_.n_embd, blk.ln1_b) ||
          !parseLinearOp(hdr, p + ".qkv", data_base, data_size, cfg_.n_embd * 3u, cfg_.n_embd, blk.qkv) ||
          !parseLinearOp(hdr, p + ".proj", data_base, data_size, cfg_.n_embd, cfg_.n_embd, blk.proj) ||
          !parseF32Vec(hdr, p + ".ln2.weight", data_base, data_size, cfg_.n_embd, blk.ln2_w) ||
          !parseF32Vec(hdr, p + ".ln2.bias", data_base, data_size, cfg_.n_embd, blk.ln2_b) ||
          !parseLinearOp(hdr, p + ".fc", data_base, data_size, cfg_.ffn_dim, cfg_.n_embd, blk.fc) ||
          !parseLinearOp(hdr, p + ".out", data_base, data_size, cfg_.n_embd, cfg_.ffn_dim, blk.out)) {
        return fail("Failed to parse v2 block " + std::to_string(l));
      }
    }
    if (!parseF32Vec(hdr, "ln_f.weight", data_base, data_size, cfg_.n_embd, ln_f_w_) ||
        !parseF32Vec(hdr, "ln_f.bias", data_base, data_size, cfg_.n_embd, ln_f_b_)) {
      return fail("Failed to parse v2 ln_f");
    }
  } else {
    // typeneo-lm-v3
    cfg_.n_kv_head = readMetaInt("n_kv_head", cfg_.n_head);
    cfg_.ffn_dim = readMetaInt("ffn_dim", 0);
    cfg_.rope_theta = readMetaFloat("rope_theta", 10000.0f);
    cfg_.sink_tokens = readMetaInt("sink_tokens", 4);
    cfg_.rms_norm_eps = readMetaFloat("rms_norm_eps", 1e-6f);
    cfg_.fim_pre_id = readMetaInt("fim_pre_id", 3);
    cfg_.fim_suf_id = readMetaInt("fim_suf_id", 4);
    cfg_.fim_mid_id = readMetaInt("fim_mid_id", 5);
    cfg_.self_normalized = false;

    if (cfg_.n_kv_head <= 0 || (cfg_.n_head % cfg_.n_kv_head) != 0 ||
        (cfg_.head_dim % 2) != 0 || cfg_.ffn_dim <= 0 ||
        cfg_.sink_tokens < 0 || cfg_.sink_tokens >= cfg_.context) {
      return fail("Invalid v3 GQA / RoPE / Sink metadata");
    }

    if (!parseLinearOp(hdr, "tok", data_base, data_size,
                       static_cast<size_t>(cfg_.vocab_size),
                       static_cast<size_t>(cfg_.n_embd), tok_emb_)) {
      return fail("Failed to parse v3 tok.weight");
    }
    const size_t kv_dim = static_cast<size_t>(cfg_.n_kv_head * cfg_.head_dim);
    v3_blocks_.resize(static_cast<size_t>(cfg_.n_layer));
    for (int l = 0; l < cfg_.n_layer; ++l) {
      const std::string p = "blocks." + std::to_string(l);
      auto& blk = v3_blocks_[static_cast<size_t>(l)];
      if (!parseF32Vec(hdr, p + ".rms1.weight", data_base, data_size, cfg_.n_embd, blk.rms1_w) ||
          !parseLinearOp(hdr, p + ".wq", data_base, data_size, cfg_.n_embd, cfg_.n_embd, blk.wq) ||
          !parseLinearOp(hdr, p + ".wk", data_base, data_size, kv_dim, cfg_.n_embd, blk.wk) ||
          !parseLinearOp(hdr, p + ".wv", data_base, data_size, kv_dim, cfg_.n_embd, blk.wv) ||
          !parseLinearOp(hdr, p + ".wo", data_base, data_size, cfg_.n_embd, cfg_.n_embd, blk.wo) ||
          !parseF32Vec(hdr, p + ".rms2.weight", data_base, data_size, cfg_.n_embd, blk.rms2_w) ||
          !parseLinearOp(hdr, p + ".w_gate", data_base, data_size, cfg_.ffn_dim, cfg_.n_embd, blk.w_gate) ||
          !parseLinearOp(hdr, p + ".w_up", data_base, data_size, cfg_.ffn_dim, cfg_.n_embd, blk.w_up) ||
          !parseLinearOp(hdr, p + ".w_down", data_base, data_size, cfg_.n_embd, cfg_.ffn_dim, blk.w_down)) {
        return fail("Failed to parse v3 block " + std::to_string(l));
      }
    }
    if (!parseF32Vec(hdr, "rms_f.weight", data_base, data_size, cfg_.n_embd, rms_f_w_)) {
      return fail("Failed to parse v3 rms_f.weight");
    }
    if (hdr.get("aux_next2.weight") != nullptr) {
      if (parseLinearOp(hdr, "aux_next2", data_base, data_size, cfg_.n_embd, cfg_.n_embd, aux_next2_)) {
        has_aux_next2_ = true;
      }
    }

    // Precompute NeoX half-split RoPE cos/sin tables for positions [0 .. max(context, 512)-1]
    const int max_pos = std::max(cfg_.context, 512);
    const int half = cfg_.head_dim / 2;
    rope_cos_.resize(static_cast<size_t>(max_pos) * static_cast<size_t>(half));
    rope_sin_.resize(static_cast<size_t>(max_pos) * static_cast<size_t>(half));
    std::vector<double> inv_freq(static_cast<size_t>(half));
    for (int i = 0; i < half; ++i) {
      inv_freq[static_cast<size_t>(i)] =
          1.0 / std::pow(static_cast<double>(cfg_.rope_theta),
                         static_cast<double>(2 * i) / static_cast<double>(cfg_.head_dim));
    }
    for (int pos = 0; pos < max_pos; ++pos) {
      float* c_row = rope_cos_.data() + static_cast<size_t>(pos) * static_cast<size_t>(half);
      float* s_row = rope_sin_.data() + static_cast<size_t>(pos) * static_cast<size_t>(half);
      for (int i = 0; i < half; ++i) {
        const double angle = static_cast<double>(pos) * inv_freq[static_cast<size_t>(i)];
        c_row[i] = static_cast<float>(std::cos(angle));
        s_row[i] = static_cast<float>(std::sin(angle));
      }
    }
  }

  scratch_logits_.resize(static_cast<size_t>(cfg_.vocab_size));
  scratch_batch_logits_.resize(static_cast<size_t>(cfg_.vocab_size) * 4u);
  if (pool_) pool_->EnsureStarted(defaultPoolThreads());

  loaded_.store(true, std::memory_order_release);
  SetLastError("");
  return true;
}

// ============================================================================
// Tokenization & Context Construction (including v3 FIM support)
// ============================================================================
void NeuralCoreV2::TokenizeTextLocked(std::string_view text, std::vector<int>& out_ids) const {
  if (text.empty()) return;
  if (cfg_.format == ModelFormat::kV3TypeNeo && max_subword_bytes_ > 1) {
    size_t pos = 0;
    const size_t n = text.size();
    while (pos < n) {
      const uint8_t b0 = static_cast<uint8_t>(text[pos]);
      // Greedy longest subword match for ASCII runs (tech terms like Cursor / DeepSeek)
      if (b0 < 0x80u) {
        const size_t max_len = std::min(max_subword_bytes_, n - pos);
        int found_id = -1;
        size_t found_len = 0;
        for (size_t len = max_len; len >= 1; --len) {
          auto it = str_to_id_.find(std::string(text.data() + pos, len));
          if (it != str_to_id_.end()) {
            found_id = it->second;
            found_len = len;
            break;
          }
        }
        if (found_id >= 0) {
          out_ids.push_back(found_id);
          pos += found_len;
        } else {
          auto cit = cp_to_id_.find(b0);
          out_ids.push_back(cit != cp_to_id_.end() ? cit->second : cfg_.unk_id);
          ++pos;
        }
      } else {
        // Single UTF-8 codepoint (1-token = 1-Hanzi invariant for beam alignment!)
        size_t len = 1;
        uint32_t cp = b0;
        if ((b0 & 0xE0u) == 0xC0u && pos + 1 < n && isUtf8Cont(static_cast<uint8_t>(text[pos + 1]))) {
          len = 2;
          cp = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(text[pos + 1]) & 0x3Fu);
        } else if ((b0 & 0xF0u) == 0xE0u && pos + 2 < n &&
                   isUtf8Cont(static_cast<uint8_t>(text[pos + 1])) &&
                   isUtf8Cont(static_cast<uint8_t>(text[pos + 2]))) {
          len = 3;
          cp = ((b0 & 0x0Fu) << 12) |
               ((static_cast<uint8_t>(text[pos + 1]) & 0x3Fu) << 6) |
               (static_cast<uint8_t>(text[pos + 2]) & 0x3Fu);
        } else if ((b0 & 0xF8u) == 0xF0u && pos + 3 < n &&
                   isUtf8Cont(static_cast<uint8_t>(text[pos + 1])) &&
                   isUtf8Cont(static_cast<uint8_t>(text[pos + 2])) &&
                   isUtf8Cont(static_cast<uint8_t>(text[pos + 3]))) {
          len = 4;
          cp = ((b0 & 0x07u) << 18) |
               ((static_cast<uint8_t>(text[pos + 1]) & 0x3Fu) << 12) |
               ((static_cast<uint8_t>(text[pos + 2]) & 0x3Fu) << 6) |
               (static_cast<uint8_t>(text[pos + 3]) & 0x3Fu);
        }
        auto cit = cp_to_id_.find(cp);
        out_ids.push_back(cit != cp_to_id_.end() ? cit->second : cfg_.unk_id);
        pos += len;
      }
    }
    return;
  }

  // v2 char-level tokenization
  std::vector<uint32_t> cps;
  DecodeUtf8Codepoints(text, cps);
  for (uint32_t cp : cps) {
    auto it = cp_to_id_.find(cp);
    out_ids.push_back(it != cp_to_id_.end() ? it->second : cfg_.unk_id);
  }
}

void NeuralCoreV2::BuildContextTokensLocked(
    std::string_view preceding_context,
    std::string_view after_context,
    std::vector<int>& out_ids) const {
  out_ids.clear();
  std::vector<int> pre_ids;
  TokenizeTextLocked(preceding_context, pre_ids);

  // Use FIM formatting `<bos> <fim_pre> prefix <fim_suf> suffix <fim_mid>` for v3 when right context exists
  if (cfg_.format == ModelFormat::kV3TypeNeo && !after_context.empty() &&
      cfg_.fim_pre_id >= 0 && cfg_.fim_suf_id >= 0 && cfg_.fim_mid_id >= 0) {
    std::vector<int> suf_ids;
    TokenizeTextLocked(after_context, suf_ids);
    if (suf_ids.size() > 32) suf_ids.resize(32);
    const int budget = std::max(8, cfg_.context - 28 - static_cast<int>(suf_ids.size()) - 4);
    if (static_cast<int>(pre_ids.size()) > budget) {
      pre_ids.erase(pre_ids.begin(), pre_ids.end() - budget);
    }
    out_ids.push_back(cfg_.bos_id);
    out_ids.push_back(cfg_.fim_pre_id);
    out_ids.insert(out_ids.end(), pre_ids.begin(), pre_ids.end());
    out_ids.push_back(cfg_.fim_suf_id);
    out_ids.insert(out_ids.end(), suf_ids.begin(), suf_ids.end());
    out_ids.push_back(cfg_.fim_mid_id);
    return;
  }

  // Standard left-to-right `<bos> + preceding_context`
  // For v2 (`chinese-ime-lm`), honor trained `context_chars` (64) and leave headroom for 24-syllable decoding.
  const int max_pre = (cfg_.format == ModelFormat::kV3TypeNeo)
                          ? std::max(16, cfg_.context + 64)
                          : std::max(8, std::min(cfg_.context_chars, cfg_.context - 28));
  if (static_cast<int>(pre_ids.size()) > max_pre) {
    pre_ids.erase(pre_ids.begin(), pre_ids.end() - max_pre);
  }
  out_ids.push_back(cfg_.bos_id);
  out_ids.insert(out_ids.end(), pre_ids.begin(), pre_ids.end());
}

// ============================================================================
// Embedding & Linear Operations
// ============================================================================
void NeuralCoreV2::LookupEmbeddingLocked(int token_id, int pos_for_v2, float* out_vec) const {
  const int id = (token_id >= 0 && token_id < cfg_.vocab_size) ? token_id : cfg_.unk_id;
  const size_t C = static_cast<size_t>(cfg_.n_embd);

  if (tok_emb_.weight.dtype == WeightDType::kI8) {
    const int8_t* row = reinterpret_cast<const int8_t*>(tok_emb_.weight.data) + static_cast<size_t>(id) * C;
    const float sc = tok_emb_.scale[id];
    for (size_t i = 0; i < C; ++i) out_vec[i] = static_cast<float>(row[i]) * sc;
  } else if (tok_emb_.weight.dtype == WeightDType::kQ4_0) {
    const size_t n_groups = C / 32u;
    const uint8_t* row = tok_emb_.weight.data + static_cast<size_t>(id) * (C / 2u);
    const float* scales = tok_emb_.scale + static_cast<size_t>(id) * n_groups;
    for (size_t g = 0; g < n_groups; ++g) {
      const uint8_t* wp = row + g * 16u;
      const float gs = scales[g];
      for (size_t b = 0; b < 16; ++b) {
        const uint8_t byte = wp[b];
        out_vec[g * 32u + b * 2u + 0u] = static_cast<float>(static_cast<int>(byte & 0x0Fu) - 8) * gs;
        out_vec[g * 32u + b * 2u + 1u] = static_cast<float>(static_cast<int>(byte >> 4) - 8) * gs;
      }
    }
  } else if (tok_emb_.weight.dtype == WeightDType::kF16) {
    const uint16_t* row = reinterpret_cast<const uint16_t*>(tok_emb_.weight.data) + static_cast<size_t>(id) * C;
    for (size_t i = 0; i < C; ++i) out_vec[i] = fp16ToFp32(row[i]);
  } else {
    const float* row = reinterpret_cast<const float*>(tok_emb_.weight.data) + static_cast<size_t>(id) * C;
    std::memcpy(out_vec, row, C * sizeof(float));
  }

  if (cfg_.format == ModelFormat::kV2Gpt && pos_emb_.data != nullptr) {
    const size_t p = static_cast<size_t>(std::max(0, std::min(pos_for_v2, cfg_.context - 1)));
    if (pos_emb_.dtype == WeightDType::kF32) {
      const float* prow = reinterpret_cast<const float*>(pos_emb_.data) + p * C;
      addVecF32(out_vec, prow, cfg_.n_embd);
    } else if (pos_emb_.dtype == WeightDType::kF16) {
      const uint16_t* prow = reinterpret_cast<const uint16_t*>(pos_emb_.data) + p * C;
      for (size_t i = 0; i < C; ++i) out_vec[i] += fp16ToFp32(prow[i]);
    }
  }
}

void NeuralCoreV2::ApplyLinearLocked(const LinearOp& layer, const float* input, float* output) const {
  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  const int max_tasks = (rows >= 1024 && pool_) ? pool_->TotalThreads() : 1;

#if defined(__aarch64__)
  if (use_sdot_ && (layer.weight.dtype == WeightDType::kI8 || layer.weight.dtype == WeightDType::kQ4_0) &&
      cols >= 32) {
    std::vector<int8_t> q_hi(cols), q_lo(cols);
    float s_hi = 0.0f, s_lo = 0.0f;
    quantizeF32ToDualQ8(input, cols, q_hi.data(), q_lo.data(), s_hi, s_lo);
    auto runRange = [&](int tid, int nt) {
      const size_t r0 = (rows * static_cast<size_t>(tid)) / static_cast<size_t>(nt);
      const size_t r1 = (rows * static_cast<size_t>(tid + 1)) / static_cast<size_t>(nt);
      if (layer.weight.dtype == WeightDType::kI8) {
        gemvI8DualQ8SdotRange(
            reinterpret_cast<const int8_t*>(layer.weight.data),
            layer.scale, layer.bias, input, q_hi.data(), q_lo.data(),
            s_hi, s_lo, cols, r0, r1, output);
      } else {
        gemvQ4_0DualQ8SdotRange(
            layer.weight.data, layer.scale, layer.bias, q_hi.data(), q_lo.data(),
            s_hi, s_lo, cols, r0, r1, output);
      }
    };
    if (max_tasks > 1) pool_->ParallelFor(max_tasks, runRange);
    else runRange(0, 1);
    return;
  }
#endif

  auto runScalarOrNeon = [&](int tid, int nt) {
    const size_t r0 = (rows * static_cast<size_t>(tid)) / static_cast<size_t>(nt);
    const size_t r1 = (rows * static_cast<size_t>(tid + 1)) / static_cast<size_t>(nt);
    if (layer.weight.dtype == WeightDType::kI8) {
      const int8_t* wb = reinterpret_cast<const int8_t*>(layer.weight.data);
      for (size_t r = r0; r < r1; ++r) {
        float v = dotI8F32(wb + r * cols, input, cols) * layer.scale[r];
        if (layer.bias) v += layer.bias[r];
        output[r] = v;
      }
    } else if (layer.weight.dtype == WeightDType::kQ4_0) {
      const size_t row_bytes = cols / 2u;
      const size_t n_groups = cols / 32u;
      for (size_t r = r0; r < r1; ++r) {
        float v = dotQ4_0F32(layer.weight.data + r * row_bytes,
                             layer.scale + r * n_groups, input, cols);
        if (layer.bias) v += layer.bias[r];
        output[r] = v;
      }
    } else if (layer.weight.dtype == WeightDType::kF16) {
      const uint16_t* wb = reinterpret_cast<const uint16_t*>(layer.weight.data);
      for (size_t r = r0; r < r1; ++r) {
        float v = dotF16F32(wb + r * cols, input, cols);
        if (layer.bias) v += layer.bias[r];
        output[r] = v;
      }
    } else {
      const float* wb = reinterpret_cast<const float*>(layer.weight.data);
      for (size_t r = r0; r < r1; ++r) {
        float v = dotF32(wb + r * cols, input, cols);
        if (layer.bias) v += layer.bias[r];
        output[r] = v;
      }
    }
  };

  if (max_tasks > 1) pool_->ParallelFor(max_tasks, runScalarOrNeon);
  else runScalarOrNeon(0, 1);
}

void NeuralCoreV2::ApplyLinearBatchLocked(
    const LinearOp& layer,
    const float* const* inputs,
    float* const* outputs,
    int batch) const {
  if (batch <= 0) return;
  if (batch == 1) {
    ApplyLinearLocked(layer, inputs[0], outputs[0]);
    return;
  }

  // Pad batch 2 or 3 to 4-way kernel so W is streamed from memory only once!
  const float* x0 = inputs[0];
  const float* x1 = inputs[1];
  const float* x2 = (batch >= 3) ? inputs[2] : inputs[0];
  const float* x3 = (batch >= 4) ? inputs[3] : inputs[0];
  float* y0 = outputs[0];
  float* y1 = outputs[1];
  float* y2 = (batch >= 3) ? outputs[2] : outputs[0];
  float* y3 = (batch >= 4) ? outputs[3] : outputs[0];

  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  const int max_tasks = (rows >= 1024 && pool_) ? pool_->TotalThreads() : 1;

#if defined(__aarch64__)
  if (use_sdot_ && (layer.weight.dtype == WeightDType::kI8 || layer.weight.dtype == WeightDType::kQ4_0) &&
      cols >= 32) {
    std::vector<int8_t> xh0(cols), xl0(cols), xh1(cols), xl1(cols), xh2(cols), xl2(cols), xh3(cols), xl3(cols);
    float s_hi[4] = {0, 0, 0, 0};
    float s_lo[4] = {0, 0, 0, 0};
    quantizeF32ToDualQ8(x0, cols, xh0.data(), xl0.data(), s_hi[0], s_lo[0]);
    quantizeF32ToDualQ8(x1, cols, xh1.data(), xl1.data(), s_hi[1], s_lo[1]);
    if (batch >= 3) {
      quantizeF32ToDualQ8(x2, cols, xh2.data(), xl2.data(), s_hi[2], s_lo[2]);
    } else {
      std::memcpy(xh2.data(), xh0.data(), cols);
      std::memcpy(xl2.data(), xl0.data(), cols);
      s_hi[2] = s_hi[0];
      s_lo[2] = s_lo[0];
    }
    if (batch >= 4) {
      quantizeF32ToDualQ8(x3, cols, xh3.data(), xl3.data(), s_hi[3], s_lo[3]);
    } else {
      std::memcpy(xh3.data(), xh0.data(), cols);
      std::memcpy(xl3.data(), xl0.data(), cols);
      s_hi[3] = s_hi[0];
      s_lo[3] = s_lo[0];
    }

    auto runSdot = [&](int tid, int nt) {
      const size_t r0 = (rows * static_cast<size_t>(tid)) / static_cast<size_t>(nt);
      const size_t r1 = (rows * static_cast<size_t>(tid + 1)) / static_cast<size_t>(nt);
      if (layer.weight.dtype == WeightDType::kI8) {
        const auto* wb = reinterpret_cast<const int8_t*>(layer.weight.data);
        if (batch == 2) {
          gemmI8DualQ8x4SdotRange<2>(wb, layer.scale, layer.bias, x0, x1, x2, x3,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        } else if (batch == 3) {
          gemmI8DualQ8x4SdotRange<3>(wb, layer.scale, layer.bias, x0, x1, x2, x3,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        } else {
          gemmI8DualQ8x4SdotRange<4>(wb, layer.scale, layer.bias, x0, x1, x2, x3,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        }
      } else {
        if (batch == 2) {
          gemmQ4_0DualQ8x4SdotRange<2>(layer.weight.data, layer.scale, layer.bias,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        } else if (batch == 3) {
          gemmQ4_0DualQ8x4SdotRange<3>(layer.weight.data, layer.scale, layer.bias,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        } else {
          gemmQ4_0DualQ8x4SdotRange<4>(layer.weight.data, layer.scale, layer.bias,
              xh0.data(), xh1.data(), xh2.data(), xh3.data(),
              xl0.data(), xl1.data(), xl2.data(), xl3.data(),
              s_hi, s_lo, cols, r0, r1, y0, y1, y2, y3);
        }
      }
    };
    if (max_tasks > 1) pool_->ParallelFor(max_tasks, runSdot);
    else runSdot(0, 1);
    return;
  }
#endif

  auto runBatch = [&](int tid, int nt) {
    const size_t r0 = (rows * static_cast<size_t>(tid)) / static_cast<size_t>(nt);
    const size_t r1 = (rows * static_cast<size_t>(tid + 1)) / static_cast<size_t>(nt);
    for (size_t r = r0; r < r1; ++r) {
      float o0 = 0.0f, o1 = 0.0f, o2 = 0.0f, o3 = 0.0f;
      if (layer.weight.dtype == WeightDType::kI8) {
        const auto* wb = reinterpret_cast<const int8_t*>(layer.weight.data);
        dotI8F32x4(wb + r * cols, x0, x1, x2, x3, cols, o0, o1, o2, o3);
        const float sc = layer.scale[r];
        o0 *= sc; o1 *= sc; o2 *= sc; o3 *= sc;
      } else if (layer.weight.dtype == WeightDType::kQ4_0) {
        dotQ4_0F32x4(layer.weight.data + r * (cols / 2u), layer.scale + r * (cols / 32u),
                     x0, x1, x2, x3, cols, o0, o1, o2, o3);
      } else if (layer.weight.dtype == WeightDType::kF16) {
        const auto* wb = reinterpret_cast<const uint16_t*>(layer.weight.data) + r * cols;
        o0 = dotF16F32(wb, x0, cols);
        o1 = dotF16F32(wb, x1, cols);
        if (batch >= 3) o2 = dotF16F32(wb, x2, cols);
        if (batch >= 4) o3 = dotF16F32(wb, x3, cols);
      } else {
        const auto* wb = reinterpret_cast<const float*>(layer.weight.data);
        dotF32x4(wb + r * cols, x0, x1, x2, x3, cols, o0, o1, o2, o3);
      }
      if (layer.bias) {
        const float bv = layer.bias[r];
        o0 += bv; o1 += bv; o2 += bv; o3 += bv;
      }
      y0[r] = o0;
      y1[r] = o1;
      if (batch >= 3) y2[r] = o2;
      if (batch >= 4) y3[r] = o3;
    }
  };
  if (max_tasks > 1) pool_->ParallelFor(max_tasks, runBatch);
  else runBatch(0, 1);
}

// ============================================================================
// Tied LM Head Logits & Exact Per-Step Batched logZ
// ============================================================================
float NeuralCoreV2::ComputeTokenLogitLocked(const float* hidden_norm, int token_id) const {
  if (token_id < 0 || token_id >= cfg_.vocab_size) return kUnkTokenPenalty;
  const size_t C = static_cast<size_t>(cfg_.n_embd);
  if (tok_emb_.weight.dtype == WeightDType::kI8) {
    const auto* w = reinterpret_cast<const int8_t*>(tok_emb_.weight.data) + static_cast<size_t>(token_id) * C;
    return dotI8F32(w, hidden_norm, C) * tok_emb_.scale[token_id];
  }
  if (tok_emb_.weight.dtype == WeightDType::kQ4_0) {
    return dotQ4_0F32(
        tok_emb_.weight.data + static_cast<size_t>(token_id) * (C / 2u),
        tok_emb_.scale + static_cast<size_t>(token_id) * (C / 32u),
        hidden_norm, C);
  }
  if (tok_emb_.weight.dtype == WeightDType::kF16) {
    const auto* w = reinterpret_cast<const uint16_t*>(tok_emb_.weight.data) + static_cast<size_t>(token_id) * C;
    return dotF16F32(w, hidden_norm, C);
  }
  const auto* w = reinterpret_cast<const float*>(tok_emb_.weight.data) + static_cast<size_t>(token_id) * C;
  return dotF32(w, hidden_norm, C);
}

void NeuralCoreV2::ComputeAllVocabLogitsLocked(const float* hidden_norm, float* out_logits) const {
  ApplyLinearLocked(tok_emb_, hidden_norm, out_logits);
}

float NeuralCoreV2::ComputeExactLogZLocked(const float* hidden_norm) const {
  if (scratch_batch_logits_.size() < static_cast<size_t>(cfg_.vocab_size)) {
    scratch_batch_logits_.resize(static_cast<size_t>(cfg_.vocab_size) * 4u);
  }
  ApplyLinearLocked(tok_emb_, hidden_norm, scratch_batch_logits_.data());
  return logSumExpF32(scratch_batch_logits_.data(), cfg_.vocab_size);
}

void NeuralCoreV2::ComputeExactLogZBatchLocked(
    const float* const* hidden_norms,
    int batch,
    float* out_logz) const {
  if (batch <= 0) return;
  if (batch == 1) {
    out_logz[0] = ComputeExactLogZLocked(hidden_norms[0]);
    return;
  }
  const int V = cfg_.vocab_size;
  const size_t need = static_cast<size_t>(batch) * static_cast<size_t>(V);
  if (scratch_batch_logits_.size() < need) scratch_batch_logits_.resize(need);
  float* outs[4] = {nullptr, nullptr, nullptr, nullptr};
  for (int b = 0; b < batch; ++b) {
    outs[b] = scratch_batch_logits_.data() + static_cast<size_t>(b) * static_cast<size_t>(V);
  }
  ApplyLinearBatchLocked(tok_emb_, hidden_norms, outs, batch);
  for (int b = 0; b < batch; ++b) {
    out_logz[b] = logSumExpF32(outs[b], V);
  }
}

// ============================================================================
// KV Cache Management (with Attention Sink Ring Eviction for v3)
// ============================================================================
void NeuralCoreV2::EnsureKvAllocatedLocked(KvState& kv) const {
  const size_t kv_dim = static_cast<size_t>(cfg_.n_kv_head * cfg_.head_dim);
  const size_t needed = static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(cfg_.context) * kv_dim;
  if (kv.k.size() != needed) {
    kv.k.assign(needed, 0.0f);
    kv.v.assign(needed, 0.0f);
    kv.len = 0;
    kv.total_seen = 0;
  }
}

void NeuralCoreV2::AppendKvWithSinkLocked(
    KvState& kv,
    int layer,
    const float* k_new,
    const float* v_new) const {
  const size_t kv_dim = static_cast<size_t>(cfg_.n_kv_head * cfg_.head_dim);
  const size_t ctx = static_cast<size_t>(cfg_.context);
  const size_t layer_off = static_cast<size_t>(layer) * ctx * kv_dim;
  float* lk = kv.k.data() + layer_off;
  float* lv = kv.v.data() + layer_off;

  if (kv.len < cfg_.context) {
    const size_t pos = static_cast<size_t>(kv.len);
    std::memcpy(lk + pos * kv_dim, k_new, kv_dim * sizeof(float));
    std::memcpy(lv + pos * kv_dim, v_new, kv_dim * sizeof(float));
  } else {
    // Attention Sink Ring Eviction:
    // Keep [0 .. sink-1] permanently anchored; shift [sink+1 .. ctx-1] left by 1; write new at ctx-1.
    const size_t sink = static_cast<size_t>(cfg_.format == ModelFormat::kV3TypeNeo ? cfg_.sink_tokens : 0);
    if (ctx > sink + 1) {
      const size_t move_slots = ctx - sink - 1;
      std::memmove(lk + sink * kv_dim, lk + (sink + 1) * kv_dim, move_slots * kv_dim * sizeof(float));
      std::memmove(lv + sink * kv_dim, lv + (sink + 1) * kv_dim, move_slots * kv_dim * sizeof(float));
    }
    std::memcpy(lk + (ctx - 1) * kv_dim, k_new, kv_dim * sizeof(float));
    std::memcpy(lv + (ctx - 1) * kv_dim, v_new, kv_dim * sizeof(float));
  }
}

// ============================================================================
// Single-Step Forward Pass (supports both v2 GPT and v3 TypeNeo-LM)
// ============================================================================
bool NeuralCoreV2::ForwardStepLocked(
    int token_id,
    KvState& kv,
    float* out_hidden_norm,
    uint64_t gen) {
  if (IsCancelled(gen)) return false;
  EnsureKvAllocatedLocked(kv);

  const int C = cfg_.n_embd;
  const int H = cfg_.n_head;
  const int H_kv = cfg_.n_kv_head;
  const int D = cfg_.head_dim;
  const int kv_dim = H_kv * D;
  const int kv_repeat = H / H_kv;
  const int F = cfg_.ffn_dim;
  const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(D));

  std::vector<float> x(static_cast<size_t>(C));
  std::vector<float> norm(static_cast<size_t>(C));
  std::vector<float> attn_out(static_cast<size_t>(C));
  std::vector<float> proj_out(static_cast<size_t>(C));
  std::vector<float> scores(static_cast<size_t>(cfg_.context));

  const int pos_v2 = std::min(kv.len, cfg_.context - 1);
  LookupEmbeddingLocked(token_id, pos_v2, x.data());

  const int seq_after = std::min(kv.len + 1, cfg_.context);

  if (cfg_.format == ModelFormat::kV2Gpt) {
    std::vector<float> qkv(static_cast<size_t>(3 * C));
    std::vector<float> ffn_hid(static_cast<size_t>(F));

    for (int l = 0; l < cfg_.n_layer; ++l) {
      if (IsCancelled(gen)) return false;
      const auto& blk = v2_blocks_[static_cast<size_t>(l)];
      layerNorm(x.data(), blk.ln1_w, blk.ln1_b, norm.data(), C);
      ApplyLinearLocked(blk.qkv, norm.data(), qkv.data());
      const float* q = qkv.data();
      const float* k_new = qkv.data() + C;
      const float* v_new = qkv.data() + 2 * C;

      AppendKvWithSinkLocked(kv, l, k_new, v_new);
      const size_t layer_off = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(C);
      const float* lk = kv.k.data() + layer_off;
      const float* lv = kv.v.data() + layer_off;

      std::fill(attn_out.begin(), attn_out.end(), 0.0f);
      for (int h = 0; h < H; ++h) {
        const float* qh = q + h * D;
        for (int t = 0; t < seq_after; ++t) {
          scores[static_cast<size_t>(t)] = dotF32(qh, lk + t * C + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
        }
        softmaxInplace(scores.data(), seq_after);
        float* oh = attn_out.data() + h * D;
        for (int t = 0; t < seq_after; ++t) {
          accumScaledF32(oh, lv + t * C + h * D, scores[static_cast<size_t>(t)], D);
        }
      }

      ApplyLinearLocked(blk.proj, attn_out.data(), proj_out.data());
      addVecF32(x.data(), proj_out.data(), C);

      layerNorm(x.data(), blk.ln2_w, blk.ln2_b, norm.data(), C);
      ApplyLinearLocked(blk.fc, norm.data(), ffn_hid.data());
      geluInplace(ffn_hid.data(), F, cfg_.gelu_tanh);
      ApplyLinearLocked(blk.out, ffn_hid.data(), proj_out.data());
      addVecF32(x.data(), proj_out.data(), C);
    }

    kv.len = seq_after;
    kv.total_seen += 1;
    layerNorm(x.data(), ln_f_w_, ln_f_b_, out_hidden_norm, C);
    return true;
  }

  // typeneo-lm-v3: RMSNorm + NeoX RoPE on contiguous [0..S-1] + SinkRingKVCache + GQA + SwiGLU
  std::vector<float> q(static_cast<size_t>(C));
  std::vector<float> k_raw(static_cast<size_t>(kv_dim));
  std::vector<float> v_raw(static_cast<size_t>(kv_dim));
  std::vector<float> gate(static_cast<size_t>(F));
  std::vector<float> up(static_cast<size_t>(F));

  const int half = D / 2;
  const int q_rope_pos = seq_after - 1;
  const float* q_cos = rope_cos_.data() + static_cast<size_t>(q_rope_pos) * static_cast<size_t>(half);
  const float* q_sin = rope_sin_.data() + static_cast<size_t>(q_rope_pos) * static_cast<size_t>(half);

  for (int l = 0; l < cfg_.n_layer; ++l) {
    if (IsCancelled(gen)) return false;
    const auto& blk = v3_blocks_[static_cast<size_t>(l)];
    rmsNorm(x.data(), blk.rms1_w, cfg_.rms_norm_eps, norm.data(), C);
    ApplyLinearLocked(blk.wq, norm.data(), q.data());
    ApplyLinearLocked(blk.wk, norm.data(), k_raw.data());
    ApplyLinearLocked(blk.wv, norm.data(), v_raw.data());

    // Store PRE-RoPE k_raw and v_raw into SinkRingKVCache
    AppendKvWithSinkLocked(kv, l, k_raw.data(), v_raw.data());
    const size_t layer_off =
        static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(kv_dim);
    const float* lk = kv.k.data() + layer_off;
    const float* lv = kv.v.data() + layer_off;

    // Apply NeoX half-split RoPE at relative position (seq_after - 1) to Q
    for (int h = 0; h < H; ++h) {
      applyRopeHeadInplace(q.data() + h * D, q_cos, q_sin, D);
    }

    std::fill(attn_out.begin(), attn_out.end(), 0.0f);
    for (int h = 0; h < H; ++h) {
      const int kvh = h / kv_repeat;
      const float* qh = q.data() + h * D;
      for (int t = 0; t < seq_after; ++t) {
        const float* kc = rope_cos_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
        const float* ks = rope_sin_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
        const float* kh_raw = lk + static_cast<size_t>(t) * static_cast<size_t>(kv_dim) + kvh * D;
        scores[static_cast<size_t>(t)] = dotQRotWithPreRopeK(qh, kh_raw, kc, ks, D) * inv_sqrt_d;
      }
      softmaxInplace(scores.data(), seq_after);
      float* oh = attn_out.data() + h * D;
      for (int t = 0; t < seq_after; ++t) {
        const float* vh = lv + static_cast<size_t>(t) * static_cast<size_t>(kv_dim) + kvh * D;
        accumScaledF32(oh, vh, scores[static_cast<size_t>(t)], D);
      }
    }

    ApplyLinearLocked(blk.wo, attn_out.data(), proj_out.data());
    addVecF32(x.data(), proj_out.data(), C);

    rmsNorm(x.data(), blk.rms2_w, cfg_.rms_norm_eps, norm.data(), C);
    ApplyLinearLocked(blk.w_gate, norm.data(), gate.data());
    ApplyLinearLocked(blk.w_up, norm.data(), up.data());
    swigluInplace(gate.data(), up.data(), F);
    ApplyLinearLocked(blk.w_down, gate.data(), proj_out.data());
    addVecF32(x.data(), proj_out.data(), C);
  }

  kv.len = seq_after;
  kv.total_seen += 1;
  rmsNorm(x.data(), rms_f_w_, cfg_.rms_norm_eps, out_hidden_norm, C);
  return true;
}

// ============================================================================
// 4-Way Batched Forward Step (amortizes weight reads across up to 4 beam states)
// ============================================================================
bool NeuralCoreV2::ForwardStepBatchLocked(
    const int* token_ids,
    KvState** kvs,
    float* const* out_hidden_norms,
    int batch,
    uint64_t gen) {
  if (batch <= 0) return true;
  if (batch == 1) {
    return ForwardStepLocked(token_ids[0], *kvs[0], out_hidden_norms[0], gen);
  }
  if (IsCancelled(gen)) return false;

  const int C = cfg_.n_embd;
  const int H = cfg_.n_head;
  const int H_kv = cfg_.n_kv_head;
  const int D = cfg_.head_dim;
  const int kv_dim = H_kv * D;
  const int kv_repeat = H / H_kv;
  const int F = cfg_.ffn_dim;
  const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(D));

  std::array<std::vector<float>, 4> x_arr, norm_arr, attn_arr, proj_arr;
  const float* norm_ptrs[4] = {};
  float* proj_ptrs[4] = {};
  const float* attn_ptrs[4] = {};
  int seq_after[4] = {};

  for (int b = 0; b < batch; ++b) {
    EnsureKvAllocatedLocked(*kvs[b]);
    x_arr[b].resize(static_cast<size_t>(C));
    norm_arr[b].resize(static_cast<size_t>(C));
    attn_arr[b].resize(static_cast<size_t>(C));
    proj_arr[b].resize(static_cast<size_t>(C));
    norm_ptrs[b] = norm_arr[b].data();
    proj_ptrs[b] = proj_arr[b].data();
    attn_ptrs[b] = attn_arr[b].data();
    seq_after[b] = std::min(kvs[b]->len + 1, cfg_.context);
    LookupEmbeddingLocked(token_ids[b], std::min(kvs[b]->len, cfg_.context - 1), x_arr[b].data());
  }

  std::vector<float> scores(static_cast<size_t>(cfg_.context));

  if (cfg_.format == ModelFormat::kV2Gpt) {
    std::array<std::vector<float>, 4> qkv_arr, ffn_arr;
    float* qkv_ptrs[4] = {};
    float* ffn_ptrs[4] = {};
    const float* ffn_cptrs[4] = {};
    for (int b = 0; b < batch; ++b) {
      qkv_arr[b].resize(static_cast<size_t>(3 * C));
      ffn_arr[b].resize(static_cast<size_t>(F));
      qkv_ptrs[b] = qkv_arr[b].data();
      ffn_ptrs[b] = ffn_arr[b].data();
      ffn_cptrs[b] = ffn_arr[b].data();
    }

    for (int l = 0; l < cfg_.n_layer; ++l) {
      if (IsCancelled(gen)) return false;
      const auto& blk = v2_blocks_[static_cast<size_t>(l)];
      for (int b = 0; b < batch; ++b) {
        layerNorm(x_arr[b].data(), blk.ln1_w, blk.ln1_b, norm_arr[b].data(), C);
      }
      ApplyLinearBatchLocked(blk.qkv, norm_ptrs, qkv_ptrs, batch);

      for (int b = 0; b < batch; ++b) {
        const float* q = qkv_arr[b].data();
        AppendKvWithSinkLocked(*kvs[b], l, q + C, q + 2 * C);
        const size_t loff = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(C);
        const float* lk = kvs[b]->k.data() + loff;
        const float* lv = kvs[b]->v.data() + loff;
        std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
        for (int h = 0; h < H; ++h) {
          const float* qh = q + h * D;
          for (int t = 0; t < seq_after[b]; ++t) {
            scores[static_cast<size_t>(t)] = dotF32(qh, lk + t * C + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
          }
          softmaxInplace(scores.data(), seq_after[b]);
          float* oh = attn_arr[b].data() + h * D;
          for (int t = 0; t < seq_after[b]; ++t) {
            accumScaledF32(oh, lv + t * C + h * D, scores[static_cast<size_t>(t)], D);
          }
        }
      }
      ApplyLinearBatchLocked(blk.proj, attn_ptrs, proj_ptrs, batch);
      for (int b = 0; b < batch; ++b) {
        addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
        layerNorm(x_arr[b].data(), blk.ln2_w, blk.ln2_b, norm_arr[b].data(), C);
      }
      ApplyLinearBatchLocked(blk.fc, norm_ptrs, ffn_ptrs, batch);
      for (int b = 0; b < batch; ++b) geluInplace(ffn_arr[b].data(), F, cfg_.gelu_tanh);
      ApplyLinearBatchLocked(blk.out, ffn_cptrs, proj_ptrs, batch);
      for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
    }

    for (int b = 0; b < batch; ++b) {
      kvs[b]->len = seq_after[b];
      kvs[b]->total_seen += 1;
      layerNorm(x_arr[b].data(), ln_f_w_, ln_f_b_, out_hidden_norms[b], C);
    }
    return true;
  }

  // typeneo-lm-v3 batched step
  std::array<std::vector<float>, 4> q_arr, k_arr, v_arr, gate_arr, up_arr;
  float* q_ptrs[4] = {};
  float* k_ptrs[4] = {};
  float* v_ptrs[4] = {};
  float* gate_ptrs[4] = {};
  float* up_ptrs[4] = {};
  const float* gate_cptrs[4] = {};
  for (int b = 0; b < batch; ++b) {
    q_arr[b].resize(static_cast<size_t>(C));
    k_arr[b].resize(static_cast<size_t>(kv_dim));
    v_arr[b].resize(static_cast<size_t>(kv_dim));
    gate_arr[b].resize(static_cast<size_t>(F));
    up_arr[b].resize(static_cast<size_t>(F));
    q_ptrs[b] = q_arr[b].data();
    k_ptrs[b] = k_arr[b].data();
    v_ptrs[b] = v_arr[b].data();
    gate_ptrs[b] = gate_arr[b].data();
    up_ptrs[b] = up_arr[b].data();
    gate_cptrs[b] = gate_arr[b].data();
  }

  const int half = D / 2;
  for (int l = 0; l < cfg_.n_layer; ++l) {
    if (IsCancelled(gen)) return false;
    const auto& blk = v3_blocks_[static_cast<size_t>(l)];
    for (int b = 0; b < batch; ++b) {
      rmsNorm(x_arr[b].data(), blk.rms1_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
    }
    ApplyLinearBatchLocked(blk.wq, norm_ptrs, q_ptrs, batch);
    ApplyLinearBatchLocked(blk.wk, norm_ptrs, k_ptrs, batch);
    ApplyLinearBatchLocked(blk.wv, norm_ptrs, v_ptrs, batch);

    for (int b = 0; b < batch; ++b) {
      AppendKvWithSinkLocked(*kvs[b], l, k_arr[b].data(), v_arr[b].data());
      const size_t loff =
          static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(kv_dim);
      const float* lk = kvs[b]->k.data() + loff;
      const float* lv = kvs[b]->v.data() + loff;
      const int S = seq_after[b];
      const float* q_cos = rope_cos_.data() + static_cast<size_t>(S - 1) * static_cast<size_t>(half);
      const float* q_sin = rope_sin_.data() + static_cast<size_t>(S - 1) * static_cast<size_t>(half);
      for (int h = 0; h < H; ++h) applyRopeHeadInplace(q_arr[b].data() + h * D, q_cos, q_sin, D);

      std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
      for (int h = 0; h < H; ++h) {
        const int kvh = h / kv_repeat;
        const float* qh = q_arr[b].data() + h * D;
        for (int t = 0; t < S; ++t) {
          const float* kc = rope_cos_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
          const float* ks = rope_sin_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
          const float* kh_raw = lk + static_cast<size_t>(t) * static_cast<size_t>(kv_dim) + kvh * D;
          scores[static_cast<size_t>(t)] = dotQRotWithPreRopeK(qh, kh_raw, kc, ks, D) * inv_sqrt_d;
        }
        softmaxInplace(scores.data(), S);
        float* oh = attn_arr[b].data() + h * D;
        for (int t = 0; t < S; ++t) {
          const float* vh = lv + static_cast<size_t>(t) * static_cast<size_t>(kv_dim) + kvh * D;
          accumScaledF32(oh, vh, scores[static_cast<size_t>(t)], D);
        }
      }
    }

    ApplyLinearBatchLocked(blk.wo, attn_ptrs, proj_ptrs, batch);
    for (int b = 0; b < batch; ++b) {
      addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
      rmsNorm(x_arr[b].data(), blk.rms2_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
    }
    ApplyLinearBatchLocked(blk.w_gate, norm_ptrs, gate_ptrs, batch);
    ApplyLinearBatchLocked(blk.w_up, norm_ptrs, up_ptrs, batch);
    for (int b = 0; b < batch; ++b) swigluInplace(gate_arr[b].data(), up_arr[b].data(), F);
    ApplyLinearBatchLocked(blk.w_down, gate_cptrs, proj_ptrs, batch);
    for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
  }

  for (int b = 0; b < batch; ++b) {
    kvs[b]->len = seq_after[b];
    kvs[b]->total_seen += 1;
    rmsNorm(x_arr[b].data(), rms_f_w_, cfg_.rms_norm_eps, out_hidden_norms[b], C);
  }
  return true;
}

// ============================================================================
// Context Prefix KV Cache with Zero-Copy In-Place LCP Reuse
// ============================================================================
bool NeuralCoreV2::EnsurePrefixReadyLocked(const std::vector<int>& ctx_tokens, uint64_t gen) {
  if (clear_cache_flag_.exchange(false, std::memory_order_acq_rel)) {
    cached_prefix_tokens_.clear();
    cached_prefix_kv_.len = 0;
    cached_prefix_kv_.total_seen = 0;
    has_cached_prefix_ = false;
    has_cached_prefix_logz_ = false;
    beam_cache_ctx_tokens_.clear();
    beam_levels_.clear();
  }

  if (ctx_tokens.empty()) return false;

  // Exact cache hit: O(1), zero memory copy!
  if (has_cached_prefix_ && cached_prefix_tokens_ == ctx_tokens) {
    return true;
  }

  // Check Longest Common Prefix reuse (safe when no ring eviction occurred)
  size_t lcp = 0;
  if (has_cached_prefix_ &&
      cached_prefix_kv_.total_seen == cached_prefix_kv_.len &&
      cached_prefix_tokens_.size() == static_cast<size_t>(cached_prefix_kv_.len)) {
    const size_t max_cmp = std::min(cached_prefix_tokens_.size(), ctx_tokens.size());
    while (lcp < max_cmp && cached_prefix_tokens_[lcp] == ctx_tokens[lcp]) ++lcp;
  }

  EnsureKvAllocatedLocked(cached_prefix_kv_);
  cached_prefix_last_hidden_.resize(static_cast<size_t>(cfg_.n_embd));
  has_cached_prefix_ = false;
  has_cached_prefix_logz_ = false;
  beam_cache_ctx_tokens_.clear();
  beam_levels_.clear();

  size_t start_pos = 0;
  if (lcp > 0 && lcp < ctx_tokens.size()) {
    start_pos = lcp;
    cached_prefix_kv_.len = static_cast<int>(lcp);
    cached_prefix_kv_.total_seen = static_cast<int>(lcp);
  } else if (lcp > 0 && lcp == ctx_tokens.size()) {
    // Prefix shortened: rewind 1 token and replay only the final token to restore hidden state
    start_pos = lcp - 1u;
    cached_prefix_kv_.len = static_cast<int>(start_pos);
    cached_prefix_kv_.total_seen = static_cast<int>(start_pos);
  } else {
    cached_prefix_kv_.len = 0;
    cached_prefix_kv_.total_seen = 0;
    start_pos = 0;
  }

  for (size_t i = start_pos; i < ctx_tokens.size(); ++i) {
    if (!ForwardStepLocked(ctx_tokens[i], cached_prefix_kv_, cached_prefix_last_hidden_.data(), gen)) {
      cached_prefix_tokens_.clear();
      cached_prefix_kv_.len = 0;
      cached_prefix_kv_.total_seen = 0;
      has_cached_prefix_ = false;
      return false;
    }
  }

  cached_prefix_tokens_ = ctx_tokens;
  has_cached_prefix_ = true;
  return true;
}

bool NeuralCoreV2::EnsureContextKvLocked(
    const std::vector<int>& ctx_tokens,
    KvState& out_kv,
    std::vector<float>& out_last_hidden,
    uint64_t gen) {
  if (!EnsurePrefixReadyLocked(ctx_tokens, gen)) return false;
  out_kv = cached_prefix_kv_;
  out_last_hidden = cached_prefix_last_hidden_;
  return true;
}

// ============================================================================
// Exact Sequence Mean Log-Prob Verification Helper (for PyTorch Parity Tests)
// ============================================================================
bool NeuralCoreV2::ScoreTokenSequenceMeanLogProb(
    const std::vector<int>& token_ids,
    float* out_mean_logprob) {
  if (!out_mean_logprob || token_ids.size() < 2) return false;
  const uint64_t gen = cancel_gen_.load(std::memory_order_acquire);
  std::lock_guard<std::mutex> lk(mutex_);
  if (!loaded_.load(std::memory_order_acquire)) return false;

  KvState kv;
  EnsureKvAllocatedLocked(kv);
  std::vector<float> h(static_cast<size_t>(cfg_.n_embd));
  double sum_lp = 0.0;
  const size_t steps = token_ids.size() - 1;
  for (size_t i = 0; i < steps; ++i) {
    if (!ForwardStepLocked(token_ids[i], kv, h.data(), gen)) return false;
    const float logz = ComputeExactLogZLocked(h.data());
    const float logit = ComputeTokenLogitLocked(h.data(), token_ids[i + 1]);
    sum_lp += static_cast<double>(logit - logz);
  }
  *out_mean_logprob = static_cast<float>(sum_lp / static_cast<double>(steps));
  return true;
}

// ============================================================================
// Zero-Copy Ancestor-Linked Prefix-Trie 4-Way Batched Candidate Scoring
// (28 KB/node instead of 7.34 MB/node full KvState deep copies!)
// ============================================================================
bool NeuralCoreV2::ScoreCandidatesWithPrefixLocked(
    const std::vector<std::string>& candidates,
    std::vector<float>& results,
    uint64_t gen) {
  results.assign(candidates.size(), -1e6f);
  if (candidates.empty() || !has_cached_prefix_) return true;

  const int C = cfg_.n_embd;
  const int H = cfg_.n_head;
  const int H_kv = cfg_.n_kv_head;
  const int D = cfg_.head_dim;
  const int kv_dim = H_kv * D;
  const int kv_repeat = H / H_kv;
  const int F = cfg_.ffn_dim;
  const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(D));
  const int prefix_len = cached_prefix_kv_.len;
  const int max_depth = std::max(1, cfg_.context - prefix_len - 1);

  struct TrieNode {
    int token_id = -1;
    int parent = -1;
    int depth = 0;  // 0 = root (prefix end), >=1 = candidate token depth
    std::vector<int> children;
    std::vector<size_t> end_cand_indices;
    float cum_lp = 0.0f;
    std::vector<float> hidden;
    std::vector<float> k_step;  // [n_layer * kv_dim]
    std::vector<float> v_step;  // [n_layer * kv_dim]
  };

  std::vector<TrieNode> trie;
  trie.reserve(candidates.size() * 4 + 1);
  TrieNode root;
  root.depth = 0;
  root.hidden = cached_prefix_last_hidden_;
  trie.push_back(std::move(root));

  for (size_t ci = 0; ci < candidates.size(); ++ci) {
    std::vector<int> ctoks;
    TokenizeTextLocked(candidates[ci], ctoks);
    if (static_cast<int>(ctoks.size()) > max_depth) {
      ctoks.resize(static_cast<size_t>(max_depth));
    }
    int cur = 0;
    for (int tid : ctoks) {
      int next_idx = -1;
      for (int ch : trie[static_cast<size_t>(cur)].children) {
        if (trie[static_cast<size_t>(ch)].token_id == tid) {
          next_idx = ch;
          break;
        }
      }
      if (next_idx < 0) {
        next_idx = static_cast<int>(trie.size());
        TrieNode node;
        node.token_id = tid;
        node.parent = cur;
        node.depth = trie[static_cast<size_t>(cur)].depth + 1;
        trie[static_cast<size_t>(cur)].children.push_back(next_idx);
        trie.push_back(std::move(node));
      }
      cur = next_idx;
    }
    trie[static_cast<size_t>(cur)].end_cand_indices.push_back(ci);
  }

  std::vector<int> frontier;
  frontier.push_back(0);
  std::vector<float> scores(static_cast<size_t>(cfg_.context) + 32u);

  while (!frontier.empty()) {
    if (IsCancelled(gen)) return false;

    std::vector<int> parents;
    for (int u : frontier) {
      if (!trie[static_cast<size_t>(u)].children.empty()) parents.push_back(u);
    }
    if (parents.empty()) break;

    std::vector<float> parent_logz(parents.size(), 0.0f);
    if (parents.size() == 1 && parents[0] == 0 && has_cached_prefix_logz_) {
      parent_logz[0] = cached_prefix_logz_;
    } else {
      for (size_t i = 0; i < parents.size(); i += 4) {
        if (IsCancelled(gen)) return false;
        const int bsz = static_cast<int>(std::min<size_t>(4, parents.size() - i));
        const float* hptrs[4] = {};
        for (int b = 0; b < bsz; ++b) {
          hptrs[b] = trie[static_cast<size_t>(parents[i + static_cast<size_t>(b)])].hidden.data();
        }
        ComputeExactLogZBatchLocked(hptrs, bsz, parent_logz.data() + i);
      }
      if (parents.size() == 1 && parents[0] == 0) {
        cached_prefix_logz_ = parent_logz[0];
        has_cached_prefix_logz_ = true;
      }
    }

    std::vector<int> need_forward;
    for (size_t pi = 0; pi < parents.size(); ++pi) {
      const int u = parents[pi];
      const float lz = parent_logz[pi];
      const auto& pnode = trie[static_cast<size_t>(u)];
      for (int v : pnode.children) {
        auto& cnode = trie[static_cast<size_t>(v)];
        float lp = kUnkTokenPenalty;
        if (cnode.token_id != cfg_.unk_id) {
          lp = ComputeTokenLogitLocked(pnode.hidden.data(), cnode.token_id) - lz;
        }
        cnode.cum_lp = pnode.cum_lp + lp;
        for (size_t ci : cnode.end_cand_indices) {
          results[ci] = cnode.cum_lp;
        }
        if (!cnode.children.empty()) {
          need_forward.push_back(v);
        }
      }
    }

    // Advance trie nodes with zero-copy ancestor KV chain in 4-way batches
    const size_t step_kv_size = static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(kv_dim);
    for (size_t off = 0; off < need_forward.size(); off += 4) {
      if (IsCancelled(gen)) return false;
      const int batch = static_cast<int>(std::min<size_t>(4, need_forward.size() - off));
      std::array<std::vector<float>, 4> x_arr, norm_arr, attn_arr, proj_arr;
      std::array<std::vector<int>, 4> anc_chains;
      const float* norm_ptrs[4] = {};
      float* proj_ptrs[4] = {};
      const float* attn_ptrs[4] = {};
      int node_ids[4] = {};

      for (int b = 0; b < batch; ++b) {
        const int nid = need_forward[off + static_cast<size_t>(b)];
        node_ids[b] = nid;
        auto& node = trie[static_cast<size_t>(nid)];
        node.hidden.resize(static_cast<size_t>(C));
        node.k_step.resize(step_kv_size);
        node.v_step.resize(step_kv_size);
        // Build ancestor chain (depth 1 .. node.depth - 1)
        int cur = node.parent;
        while (cur > 0) {
          anc_chains[b].push_back(cur);
          cur = trie[static_cast<size_t>(cur)].parent;
        }
        std::reverse(anc_chains[b].begin(), anc_chains[b].end());

        x_arr[b].resize(static_cast<size_t>(C));
        norm_arr[b].resize(static_cast<size_t>(C));
        attn_arr[b].resize(static_cast<size_t>(C));
        proj_arr[b].resize(static_cast<size_t>(C));
        norm_ptrs[b] = norm_arr[b].data();
        proj_ptrs[b] = proj_arr[b].data();
        attn_ptrs[b] = attn_arr[b].data();
        const int pos = prefix_len + static_cast<int>(anc_chains[b].size());
        LookupEmbeddingLocked(node.token_id, std::min(pos, cfg_.context - 1), x_arr[b].data());
      }

      if (cfg_.format == ModelFormat::kV2Gpt) {
        std::array<std::vector<float>, 4> qkv_arr, ffn_arr;
        float* qkv_ptrs[4] = {};
        float* ffn_ptrs[4] = {};
        const float* ffn_cptrs[4] = {};
        for (int b = 0; b < batch; ++b) {
          qkv_arr[b].resize(static_cast<size_t>(3 * C));
          ffn_arr[b].resize(static_cast<size_t>(F));
          qkv_ptrs[b] = qkv_arr[b].data();
          ffn_ptrs[b] = ffn_arr[b].data();
          ffn_cptrs[b] = ffn_arr[b].data();
        }
        for (int l = 0; l < cfg_.n_layer; ++l) {
          if (IsCancelled(gen)) return false;
          const auto& blk = v2_blocks_[static_cast<size_t>(l)];
          for (int b = 0; b < batch; ++b) {
            layerNorm(x_arr[b].data(), blk.ln1_w, blk.ln1_b, norm_arr[b].data(), C);
          }
          ApplyLinearBatchLocked(blk.qkv, norm_ptrs, qkv_ptrs, batch);
          const size_t pref_loff = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(C);
          const float* pref_k = cached_prefix_kv_.k.data() + pref_loff;
          const float* pref_v = cached_prefix_kv_.v.data() + pref_loff;
          const size_t step_off = static_cast<size_t>(l) * static_cast<size_t>(C);

          for (int b = 0; b < batch; ++b) {
            auto& node = trie[static_cast<size_t>(node_ids[b])];
            const float* q = qkv_arr[b].data();
            float* nk = node.k_step.data() + step_off;
            float* nv = node.v_step.data() + step_off;
            std::memcpy(nk, q + C, static_cast<size_t>(C) * sizeof(float));
            std::memcpy(nv, q + 2 * C, static_cast<size_t>(C) * sizeof(float));
            const int anc_n = static_cast<int>(anc_chains[b].size());
            const int total_s = prefix_len + anc_n + 1;
            std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
            for (int h = 0; h < H; ++h) {
              const float* qh = q + h * D;
              for (int t = 0; t < prefix_len; ++t) {
                scores[static_cast<size_t>(t)] = dotF32(qh, pref_k + t * C + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
              }
              for (int d = 0; d < anc_n; ++d) {
                const float* ak = trie[static_cast<size_t>(anc_chains[b][static_cast<size_t>(d)])].k_step.data() + step_off;
                scores[static_cast<size_t>(prefix_len + d)] = dotF32(qh, ak + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
              }
              scores[static_cast<size_t>(prefix_len + anc_n)] = dotF32(qh, nk + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
              softmaxInplace(scores.data(), total_s);
              float* oh = attn_arr[b].data() + h * D;
              for (int t = 0; t < prefix_len; ++t) {
                accumScaledF32(oh, pref_v + t * C + h * D, scores[static_cast<size_t>(t)], D);
              }
              for (int d = 0; d < anc_n; ++d) {
                const float* av = trie[static_cast<size_t>(anc_chains[b][static_cast<size_t>(d)])].v_step.data() + step_off;
                accumScaledF32(oh, av + h * D, scores[static_cast<size_t>(prefix_len + d)], D);
              }
              accumScaledF32(oh, nv + h * D, scores[static_cast<size_t>(prefix_len + anc_n)], D);
            }
          }
          ApplyLinearBatchLocked(blk.proj, attn_ptrs, proj_ptrs, batch);
          for (int b = 0; b < batch; ++b) {
            addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
            layerNorm(x_arr[b].data(), blk.ln2_w, blk.ln2_b, norm_arr[b].data(), C);
          }
          ApplyLinearBatchLocked(blk.fc, norm_ptrs, ffn_ptrs, batch);
          for (int b = 0; b < batch; ++b) geluInplace(ffn_arr[b].data(), F, cfg_.gelu_tanh);
          ApplyLinearBatchLocked(blk.out, ffn_cptrs, proj_ptrs, batch);
          for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
        }
        for (int b = 0; b < batch; ++b) {
          layerNorm(x_arr[b].data(), ln_f_w_, ln_f_b_, trie[static_cast<size_t>(node_ids[b])].hidden.data(), C);
        }
      } else {
        // typeneo-lm-v3 ancestor-linked batched step
        std::array<std::vector<float>, 4> q_arr, k_arr, v_arr, gate_arr, up_arr;
        float* q_ptrs[4] = {};
        float* k_ptrs[4] = {};
        float* v_ptrs[4] = {};
        float* gate_ptrs[4] = {};
        float* up_ptrs[4] = {};
        const float* gate_cptrs[4] = {};
        for (int b = 0; b < batch; ++b) {
          q_arr[b].resize(static_cast<size_t>(C));
          k_arr[b].resize(static_cast<size_t>(kv_dim));
          v_arr[b].resize(static_cast<size_t>(kv_dim));
          gate_arr[b].resize(static_cast<size_t>(F));
          up_arr[b].resize(static_cast<size_t>(F));
          q_ptrs[b] = q_arr[b].data();
          k_ptrs[b] = k_arr[b].data();
          v_ptrs[b] = v_arr[b].data();
          gate_ptrs[b] = gate_arr[b].data();
          up_ptrs[b] = up_arr[b].data();
          gate_cptrs[b] = gate_arr[b].data();
        }
        const int half = D / 2;
        for (int l = 0; l < cfg_.n_layer; ++l) {
          if (IsCancelled(gen)) return false;
          const auto& blk = v3_blocks_[static_cast<size_t>(l)];
          for (int b = 0; b < batch; ++b) {
            rmsNorm(x_arr[b].data(), blk.rms1_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
          }
          ApplyLinearBatchLocked(blk.wq, norm_ptrs, q_ptrs, batch);
          ApplyLinearBatchLocked(blk.wk, norm_ptrs, k_ptrs, batch);
          ApplyLinearBatchLocked(blk.wv, norm_ptrs, v_ptrs, batch);
          const size_t pref_loff = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(kv_dim);
          const float* pref_k = cached_prefix_kv_.k.data() + pref_loff;
          const float* pref_v = cached_prefix_kv_.v.data() + pref_loff;
          const size_t step_off = static_cast<size_t>(l) * static_cast<size_t>(kv_dim);

          for (int b = 0; b < batch; ++b) {
            auto& node = trie[static_cast<size_t>(node_ids[b])];
            float* nk = node.k_step.data() + step_off;
            float* nv = node.v_step.data() + step_off;
            std::memcpy(nk, k_arr[b].data(), static_cast<size_t>(kv_dim) * sizeof(float));
            std::memcpy(nv, v_arr[b].data(), static_cast<size_t>(kv_dim) * sizeof(float));
            const int anc_n = static_cast<int>(anc_chains[b].size());
            const int total_s = prefix_len + anc_n + 1;
            const int q_pos = total_s - 1;
            const float* q_cos = rope_cos_.data() + static_cast<size_t>(q_pos) * static_cast<size_t>(half);
            const float* q_sin = rope_sin_.data() + static_cast<size_t>(q_pos) * static_cast<size_t>(half);
            for (int h = 0; h < H; ++h) applyRopeHeadInplace(q_arr[b].data() + h * D, q_cos, q_sin, D);
            std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
            for (int h = 0; h < H; ++h) {
              const int kvh = h / kv_repeat;
              const float* qh = q_arr[b].data() + h * D;
              for (int t = 0; t < prefix_len; ++t) {
                const float* kc = rope_cos_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
                const float* ks = rope_sin_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
                scores[static_cast<size_t>(t)] =
                    dotQRotWithPreRopeK(qh, pref_k + t * kv_dim + kvh * D, kc, ks, D) * inv_sqrt_d;
              }
              for (int d = 0; d < anc_n; ++d) {
                const int ppos = prefix_len + d;
                const float* kc = rope_cos_.data() + static_cast<size_t>(ppos) * static_cast<size_t>(half);
                const float* ks = rope_sin_.data() + static_cast<size_t>(ppos) * static_cast<size_t>(half);
                const float* ak = trie[static_cast<size_t>(anc_chains[b][static_cast<size_t>(d)])].k_step.data() + step_off;
                scores[static_cast<size_t>(ppos)] =
                    dotQRotWithPreRopeK(qh, ak + kvh * D, kc, ks, D) * inv_sqrt_d;
              }
              scores[static_cast<size_t>(q_pos)] =
                  dotQRotWithPreRopeK(qh, nk + kvh * D, q_cos, q_sin, D) * inv_sqrt_d;
              softmaxInplace(scores.data(), total_s);
              float* oh = attn_arr[b].data() + h * D;
              for (int t = 0; t < prefix_len; ++t) {
                accumScaledF32(oh, pref_v + t * kv_dim + kvh * D, scores[static_cast<size_t>(t)], D);
              }
              for (int d = 0; d < anc_n; ++d) {
                const float* av = trie[static_cast<size_t>(anc_chains[b][static_cast<size_t>(d)])].v_step.data() + step_off;
                accumScaledF32(oh, av + kvh * D, scores[static_cast<size_t>(prefix_len + d)], D);
              }
              accumScaledF32(oh, nv + kvh * D, scores[static_cast<size_t>(q_pos)], D);
            }
          }
          ApplyLinearBatchLocked(blk.wo, attn_ptrs, proj_ptrs, batch);
          for (int b = 0; b < batch; ++b) {
            addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
            rmsNorm(x_arr[b].data(), blk.rms2_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
          }
          ApplyLinearBatchLocked(blk.w_gate, norm_ptrs, gate_ptrs, batch);
          ApplyLinearBatchLocked(blk.w_up, norm_ptrs, up_ptrs, batch);
          for (int b = 0; b < batch; ++b) swigluInplace(gate_arr[b].data(), up_arr[b].data(), F);
          ApplyLinearBatchLocked(blk.w_down, gate_cptrs, proj_ptrs, batch);
          for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
        }
        for (int b = 0; b < batch; ++b) {
          rmsNorm(x_arr[b].data(), rms_f_w_, cfg_.rms_norm_eps, trie[static_cast<size_t>(node_ids[b])].hidden.data(), C);
        }
      }
    }

    frontier = std::move(need_forward);
  }

  return true;
}

std::vector<float> NeuralCoreV2::ScoreCandidates(
    const std::string& preceding_context,
    const std::string& after_context,
    const std::vector<std::string>& candidates) {
  std::vector<float> results(candidates.size(), -1e6f);
  if (candidates.empty()) return results;
  const uint64_t gen = cancel_gen_.load(std::memory_order_acquire);
  std::lock_guard<std::mutex> lk(mutex_);
  if (!loaded_.load(std::memory_order_acquire)) return results;

  std::vector<int> ctx_tokens;
  BuildContextTokensLocked(preceding_context, after_context, ctx_tokens);
  if (!EnsurePrefixReadyLocked(ctx_tokens, gen)) {
    return results;
  }
  ScoreCandidatesWithPrefixLocked(candidates, results, gen);
  return results;
}

// ============================================================================
// Ancestor-Linked 4-Way Batched Beam Materialization (28 KB/node, O(1)/syllable)
// ============================================================================
bool NeuralCoreV2::ForwardBeamBatchLocked(
    int level,
    const int* node_indices,
    int batch,
    uint64_t gen) {
  if (batch <= 0) return true;
  if (IsCancelled(gen)) return false;

  const int C = cfg_.n_embd;
  const int H = cfg_.n_head;
  const int H_kv = cfg_.n_kv_head;
  const int D = cfg_.head_dim;
  const int kv_dim = H_kv * D;
  const int kv_repeat = H / H_kv;
  const int F = cfg_.ffn_dim;
  const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(D));
  const int prefix_len = cached_prefix_kv_.len;
  const int total_s = prefix_len + level + 1;
  if (total_s > cfg_.context) return false;

  const size_t step_kv_size = static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(kv_dim);
  std::array<std::vector<float>, 4> x_arr, norm_arr, attn_arr, proj_arr;
  std::array<std::vector<const IncBeamNode*>, 4> anc_chains;
  const float* norm_ptrs[4] = {};
  float* proj_ptrs[4] = {};
  const float* attn_ptrs[4] = {};

  auto& cur_nodes = beam_levels_[static_cast<size_t>(level)].nodes;
  for (int b = 0; b < batch; ++b) {
    auto& node = cur_nodes[static_cast<size_t>(node_indices[b])];
    node.hidden.resize(static_cast<size_t>(C));
    node.k_step.resize(step_kv_size);
    node.v_step.resize(step_kv_size);

    anc_chains[b].resize(static_cast<size_t>(level));
    int pidx = node.parent_idx;
    for (int d = level - 1; d >= 0; --d) {
      const auto& anc = beam_levels_[static_cast<size_t>(d)].nodes[static_cast<size_t>(pidx)];
      anc_chains[b][static_cast<size_t>(d)] = &anc;
      pidx = anc.parent_idx;
    }

    x_arr[b].resize(static_cast<size_t>(C));
    norm_arr[b].resize(static_cast<size_t>(C));
    attn_arr[b].resize(static_cast<size_t>(C));
    proj_arr[b].resize(static_cast<size_t>(C));
    norm_ptrs[b] = norm_arr[b].data();
    proj_ptrs[b] = proj_arr[b].data();
    attn_ptrs[b] = attn_arr[b].data();
    LookupEmbeddingLocked(node.token_id, std::min(prefix_len + level, cfg_.context - 1), x_arr[b].data());
  }

  std::vector<float> scores(static_cast<size_t>(total_s));

  if (cfg_.format == ModelFormat::kV2Gpt) {
    std::array<std::vector<float>, 4> qkv_arr, ffn_arr;
    float* qkv_ptrs[4] = {};
    float* ffn_ptrs[4] = {};
    const float* ffn_cptrs[4] = {};
    for (int b = 0; b < batch; ++b) {
      qkv_arr[b].resize(static_cast<size_t>(3 * C));
      ffn_arr[b].resize(static_cast<size_t>(F));
      qkv_ptrs[b] = qkv_arr[b].data();
      ffn_ptrs[b] = ffn_arr[b].data();
      ffn_cptrs[b] = ffn_arr[b].data();
    }

    for (int l = 0; l < cfg_.n_layer; ++l) {
      if (IsCancelled(gen)) return false;
      const auto& blk = v2_blocks_[static_cast<size_t>(l)];
      for (int b = 0; b < batch; ++b) {
        layerNorm(x_arr[b].data(), blk.ln1_w, blk.ln1_b, norm_arr[b].data(), C);
      }
      ApplyLinearBatchLocked(blk.qkv, norm_ptrs, qkv_ptrs, batch);

      const size_t pref_loff = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(C);
      const float* pref_k = cached_prefix_kv_.k.data() + pref_loff;
      const float* pref_v = cached_prefix_kv_.v.data() + pref_loff;
      const size_t step_off = static_cast<size_t>(l) * static_cast<size_t>(C);

      for (int b = 0; b < batch; ++b) {
        auto& node = cur_nodes[static_cast<size_t>(node_indices[b])];
        const float* q = qkv_arr[b].data();
        float* nk = node.k_step.data() + step_off;
        float* nv = node.v_step.data() + step_off;
        std::memcpy(nk, q + C, static_cast<size_t>(C) * sizeof(float));
        std::memcpy(nv, q + 2 * C, static_cast<size_t>(C) * sizeof(float));

        std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
        for (int h = 0; h < H; ++h) {
          const float* qh = q + h * D;
          for (int t = 0; t < prefix_len; ++t) {
            scores[static_cast<size_t>(t)] = dotF32(qh, pref_k + t * C + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
          }
          for (int d = 0; d < level; ++d) {
            const float* ak = anc_chains[b][static_cast<size_t>(d)]->k_step.data() + step_off;
            scores[static_cast<size_t>(prefix_len + d)] = dotF32(qh, ak + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
          }
          scores[static_cast<size_t>(prefix_len + level)] = dotF32(qh, nk + h * D, static_cast<size_t>(D)) * inv_sqrt_d;
          softmaxInplace(scores.data(), total_s);

          float* oh = attn_arr[b].data() + h * D;
          for (int t = 0; t < prefix_len; ++t) {
            accumScaledF32(oh, pref_v + t * C + h * D, scores[static_cast<size_t>(t)], D);
          }
          for (int d = 0; d < level; ++d) {
            const float* av = anc_chains[b][static_cast<size_t>(d)]->v_step.data() + step_off;
            accumScaledF32(oh, av + h * D, scores[static_cast<size_t>(prefix_len + d)], D);
          }
          accumScaledF32(oh, nv + h * D, scores[static_cast<size_t>(prefix_len + level)], D);
        }
      }

      ApplyLinearBatchLocked(blk.proj, attn_ptrs, proj_ptrs, batch);
      for (int b = 0; b < batch; ++b) {
        addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
        layerNorm(x_arr[b].data(), blk.ln2_w, blk.ln2_b, norm_arr[b].data(), C);
      }
      ApplyLinearBatchLocked(blk.fc, norm_ptrs, ffn_ptrs, batch);
      for (int b = 0; b < batch; ++b) geluInplace(ffn_arr[b].data(), F, cfg_.gelu_tanh);
      ApplyLinearBatchLocked(blk.out, ffn_cptrs, proj_ptrs, batch);
      for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
    }

    for (int b = 0; b < batch; ++b) {
      auto& node = cur_nodes[static_cast<size_t>(node_indices[b])];
      layerNorm(x_arr[b].data(), ln_f_w_, ln_f_b_, node.hidden.data(), C);
      node.materialized = true;
    }
    return true;
  }

  // typeneo-lm-v3 ancestor-linked batched step (RoPE + GQA + SwiGLU)
  std::array<std::vector<float>, 4> q_arr, k_arr, v_arr, gate_arr, up_arr;
  float* q_ptrs[4] = {};
  float* k_ptrs[4] = {};
  float* v_ptrs[4] = {};
  float* gate_ptrs[4] = {};
  float* up_ptrs[4] = {};
  const float* gate_cptrs[4] = {};
  for (int b = 0; b < batch; ++b) {
    q_arr[b].resize(static_cast<size_t>(C));
    k_arr[b].resize(static_cast<size_t>(kv_dim));
    v_arr[b].resize(static_cast<size_t>(kv_dim));
    gate_arr[b].resize(static_cast<size_t>(F));
    up_arr[b].resize(static_cast<size_t>(F));
    q_ptrs[b] = q_arr[b].data();
    k_ptrs[b] = k_arr[b].data();
    v_ptrs[b] = v_arr[b].data();
    gate_ptrs[b] = gate_arr[b].data();
    up_ptrs[b] = up_arr[b].data();
    gate_cptrs[b] = gate_arr[b].data();
  }

  const int half = D / 2;
  const int q_pos = total_s - 1;
  const float* q_cos = rope_cos_.data() + static_cast<size_t>(q_pos) * static_cast<size_t>(half);
  const float* q_sin = rope_sin_.data() + static_cast<size_t>(q_pos) * static_cast<size_t>(half);

  for (int l = 0; l < cfg_.n_layer; ++l) {
    if (IsCancelled(gen)) return false;
    const auto& blk = v3_blocks_[static_cast<size_t>(l)];
    for (int b = 0; b < batch; ++b) {
      rmsNorm(x_arr[b].data(), blk.rms1_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
    }
    ApplyLinearBatchLocked(blk.wq, norm_ptrs, q_ptrs, batch);
    ApplyLinearBatchLocked(blk.wk, norm_ptrs, k_ptrs, batch);
    ApplyLinearBatchLocked(blk.wv, norm_ptrs, v_ptrs, batch);

    const size_t pref_loff = static_cast<size_t>(l) * static_cast<size_t>(cfg_.context) * static_cast<size_t>(kv_dim);
    const float* pref_k = cached_prefix_kv_.k.data() + pref_loff;
    const float* pref_v = cached_prefix_kv_.v.data() + pref_loff;
    const size_t step_off = static_cast<size_t>(l) * static_cast<size_t>(kv_dim);

    for (int b = 0; b < batch; ++b) {
      auto& node = cur_nodes[static_cast<size_t>(node_indices[b])];
      float* nk = node.k_step.data() + step_off;
      float* nv = node.v_step.data() + step_off;
      std::memcpy(nk, k_arr[b].data(), static_cast<size_t>(kv_dim) * sizeof(float));
      std::memcpy(nv, v_arr[b].data(), static_cast<size_t>(kv_dim) * sizeof(float));

      for (int h = 0; h < H; ++h) applyRopeHeadInplace(q_arr[b].data() + h * D, q_cos, q_sin, D);
      std::fill(attn_arr[b].begin(), attn_arr[b].end(), 0.0f);
      for (int h = 0; h < H; ++h) {
        const int kvh = h / kv_repeat;
        const float* qh = q_arr[b].data() + h * D;
        for (int t = 0; t < prefix_len; ++t) {
          const float* kc = rope_cos_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
          const float* ks = rope_sin_.data() + static_cast<size_t>(t) * static_cast<size_t>(half);
          scores[static_cast<size_t>(t)] =
              dotQRotWithPreRopeK(qh, pref_k + t * kv_dim + kvh * D, kc, ks, D) * inv_sqrt_d;
        }
        for (int d = 0; d < level; ++d) {
          const int ppos = prefix_len + d;
          const float* kc = rope_cos_.data() + static_cast<size_t>(ppos) * static_cast<size_t>(half);
          const float* ks = rope_sin_.data() + static_cast<size_t>(ppos) * static_cast<size_t>(half);
          const float* ak = anc_chains[b][static_cast<size_t>(d)]->k_step.data() + step_off;
          scores[static_cast<size_t>(ppos)] =
              dotQRotWithPreRopeK(qh, ak + kvh * D, kc, ks, D) * inv_sqrt_d;
        }
        scores[static_cast<size_t>(q_pos)] =
            dotQRotWithPreRopeK(qh, nk + kvh * D, q_cos, q_sin, D) * inv_sqrt_d;
        softmaxInplace(scores.data(), total_s);

        float* oh = attn_arr[b].data() + h * D;
        for (int t = 0; t < prefix_len; ++t) {
          accumScaledF32(oh, pref_v + t * kv_dim + kvh * D, scores[static_cast<size_t>(t)], D);
        }
        for (int d = 0; d < level; ++d) {
          const float* av = anc_chains[b][static_cast<size_t>(d)]->v_step.data() + step_off;
          accumScaledF32(oh, av + kvh * D, scores[static_cast<size_t>(prefix_len + d)], D);
        }
        accumScaledF32(oh, nv + kvh * D, scores[static_cast<size_t>(q_pos)], D);
      }
    }

    ApplyLinearBatchLocked(blk.wo, attn_ptrs, proj_ptrs, batch);
    for (int b = 0; b < batch; ++b) {
      addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
      rmsNorm(x_arr[b].data(), blk.rms2_w, cfg_.rms_norm_eps, norm_arr[b].data(), C);
    }
    ApplyLinearBatchLocked(blk.w_gate, norm_ptrs, gate_ptrs, batch);
    ApplyLinearBatchLocked(blk.w_up, norm_ptrs, up_ptrs, batch);
    for (int b = 0; b < batch; ++b) swigluInplace(gate_arr[b].data(), up_arr[b].data(), F);
    ApplyLinearBatchLocked(blk.w_down, gate_cptrs, proj_ptrs, batch);
    for (int b = 0; b < batch; ++b) addVecF32(x_arr[b].data(), proj_arr[b].data(), C);
  }

  for (int b = 0; b < batch; ++b) {
    auto& node = cur_nodes[static_cast<size_t>(node_indices[b])];
    rmsNorm(x_arr[b].data(), rms_f_w_, cfg_.rms_norm_eps, node.hidden.data(), C);
    node.materialized = true;
  }
  return true;
}

bool NeuralCoreV2::MaterializeBeamLevelLocked(int level, uint64_t gen) {
  auto& nodes = beam_levels_[static_cast<size_t>(level)].nodes;
  std::vector<int> unmat;
  unmat.reserve(nodes.size());
  for (int i = 0; i < static_cast<int>(nodes.size()); ++i) {
    if (!nodes[static_cast<size_t>(i)].materialized) unmat.push_back(i);
  }
  for (size_t off = 0; off < unmat.size(); off += 4) {
    if (IsCancelled(gen)) return false;
    const int bsz = static_cast<int>(std::min<size_t>(4, unmat.size() - off));
    if (!ForwardBeamBatchLocked(level, unmat.data() + off, bsz, gen)) return false;
  }
  // Batch exact logZ for any materialized nodes lacking cached_logz
  std::vector<int> need_lz;
  need_lz.reserve(nodes.size());
  for (int i = 0; i < static_cast<int>(nodes.size()); ++i) {
    if (nodes[static_cast<size_t>(i)].materialized && !nodes[static_cast<size_t>(i)].has_logz) {
      need_lz.push_back(i);
    }
  }
  for (size_t off = 0; off < need_lz.size(); off += 4) {
    if (IsCancelled(gen)) return false;
    const int bsz = static_cast<int>(std::min<size_t>(4, need_lz.size() - off));
    const float* hptrs[4] = {};
    float lzs[4] = {};
    for (int b = 0; b < bsz; ++b) {
      hptrs[b] = nodes[static_cast<size_t>(need_lz[off + static_cast<size_t>(b)])].hidden.data();
    }
    ComputeExactLogZBatchLocked(hptrs, bsz, lzs);
    for (int b = 0; b < bsz; ++b) {
      auto& n = nodes[static_cast<size_t>(need_lz[off + static_cast<size_t>(b)])];
      n.cached_logz = lzs[b];
      n.has_logz = true;
    }
  }
  return true;
}

// ============================================================================
// Incremental Word-Guided A* Lookahead Neural Beam Decoder (O(1) per syllable!)
// ============================================================================
std::vector<V2Candidate> NeuralCoreV2::DecodeNeuralBeam(
    const LayeredDatLexicon& lexicon,
    const SessionCacheLM& session_cache,
    const ScoringWeights& weights,
    const V2DecodeRequest& req,
    const LatticeBuildResult& lattice) {
  if (!IsLoaded() || lattice.num_complete_slots <= 0) {
    return lattice.pass1_candidates;
  }

  const uint64_t gen = cancel_gen_.load(std::memory_order_acquire);
  std::lock_guard<std::mutex> lk(mutex_);
  if (!loaded_.load(std::memory_order_acquire)) {
    return lattice.pass1_candidates;
  }

  const int T = lattice.num_complete_slots;
  std::vector<int> ctx_tokens;
  BuildContextTokensLocked(req.preceding_context, req.after_context, ctx_tokens);
  if (!EnsurePrefixReadyLocked(ctx_tokens, gen)) {
    return lattice.pass1_candidates;
  }
  if (cached_prefix_kv_.len + T > cfg_.context) {
    return lattice.pass1_candidates;
  }

  // Extract right-context Hanzi for supplemental PMI bonus (especially helpful on v2 without FIM)
  std::vector<uint32_t> after_hanzi;
  if (!req.after_context.empty()) {
    std::vector<uint32_t> all;
    DecodeUtf8Codepoints(req.after_context, all);
    for (uint32_t cp : all) {
      if (after_hanzi.size() >= 32) break;
      if ((cp >= 0x4E00u && cp <= 0x9FFFu) || (cp >= 0x3400u && cp <= 0x4DBFu)) {
        after_hanzi.push_back(cp);
      } else {
        break;
      }
    }
  }

  auto hasHanziAndAscii = [](const std::string& text) noexcept -> bool {
    bool has_ascii = false;
    bool has_hanzi = false;
    std::vector<uint32_t> cps;
    DecodeUtf8Codepoints(text, cps);
    for (uint32_t cp : cps) {
      if ((cp >= '0' && cp <= '9') || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
        has_ascii = true;
      } else if ((cp >= 0x4E00u && cp <= 0x9FFFu) || (cp >= 0x3400u && cp <= 0x4DBFu)) {
        has_hanzi = true;
      }
      if (has_ascii && has_hanzi) return true;
    }
    return false;
  };

  // Fast batched neural rescoring path for odd-length / embedded-version full-stream inline mixed
  // CN-EN sentences (e.g. `导出PDF文件`, `调用API接口`, `检查GPU显存占用`, `去B站看教程`,
  // `去医院拍X光片`, `优化LLM推理延迟`, `下载APK安装包`, `部署Qwen3.5模型`) where pure Chinese
  // cannot cover all keys. Runs 1 batched forward pass (~2-4ms, zero Chinese beam work).
  int max_p1_consumed = T * 2;
  for (const auto& p1 : lattice.pass1_candidates) {
    if (p1.consumed_keys > max_p1_consumed) max_p1_consumed = p1.consumed_keys;
  }
  if (max_p1_consumed > T * 2) {
    auto hasAnyHanzi = [](const std::string& s) -> bool {
      std::vector<uint32_t> cps;
      DecodeUtf8Codepoints(s, cps);
      for (uint32_t cp : cps) {
        if (cp >= 0x4E00u && cp <= 0x9FFFu) return true;
      }
      return false;
    };

    // Context-aware 3-key odd-prefix lookahead neural rescoring (e.g. `北京都季` + `UGl` -> `商旅`,
    // `我也` + `BUC` -> `不知` over `B超`), gated to non-empty context and Hanzi-bearing top-1 so
    // pure ASCII tokens (`TGE -> the`) and cold-start `BCJ -> B站` stay untouched.
    if (req.raw_code.size() == 3 && max_p1_consumed == 3 &&
        !req.preceding_context.empty() && lattice.locked_slots == 0 &&
        !lattice.pass1_candidates.empty() &&
        lattice.pass1_candidates[0].consumed_keys == 3 &&
        hasAnyHanzi(lattice.pass1_candidates[0].text) &&
        !IsCancelled(gen)) {
      std::vector<const V2Candidate*> odd_cn;
      std::vector<std::string> odd_cn_texts;
      for (const auto& p1 : lattice.pass1_candidates) {
        if (odd_cn.size() >= 24) break;
        if (p1.consumed_keys == 3 && hasAnyHanzi(p1.text)) {
          odd_cn.push_back(&p1);
          odd_cn_texts.push_back(p1.text);
        }
      }
      if (odd_cn_texts.size() >= 2) {
        std::vector<float> nn_scores;
        if (ScoreCandidatesWithPrefixLocked(odd_cn_texts, nn_scores, gen)) {
          std::vector<V2Candidate> rescored;
          rescored.reserve(odd_cn.size());
          std::unordered_set<std::string> rescored_set;
          for (size_t i = 0; i < odd_cn.size(); ++i) {
            V2Candidate c = *odd_cn[i];
            std::vector<uint32_t> cps;
            DecodeUtf8Codepoints(c.text, cps);
            int ascii_cnt = 0;
            for (uint32_t cp : cps) {
              if ((cp >= '0' && cp <= '9') || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
                ++ascii_cnt;
              }
            }
            float f_sp = c.features[0];
            float f_nn = nn_scores[i] + 0.80f * static_cast<float>(ascii_cnt);
            float f_lex = c.features[2];
            float f_pr = c.features[3];
            float f_cache = c.features[4];
            float f_user = c.features[5];
            float f_dom = c.features[6];
            int32_t cflags = c.flags;
            if (!after_hanzi.empty()) {
              f_cache += UnifiedFlypy14Lattice::ComputeAfterContextBonus(lexicon, cps, after_hanzi);
            }
            const float full_cb = session_cache.ScoreTextBoost(c.text, req.incognito);
            if (full_cb > 0.0f && (cflags & kCandFlagCacheBoost) == 0) {
              f_cache += full_cb;
              cflags |= kCandFlagCacheBoost;
            }
            c.neural_log_prob = nn_scores[i];
            c.flags = cflags;
            c.features[0] = f_sp;
            c.features[1] = f_nn;
            c.features[2] = f_lex;
            c.features[3] = f_pr;
            c.features[4] = f_cache;
            c.features[5] = f_user;
            c.features[6] = f_dom;
            c.score = f_sp * weights.w_sp + f_nn * weights.w_nn + f_lex * weights.w_lex +
                      f_pr * weights.w_pr + f_cache * weights.w_cache +
                      f_user * weights.w_user + f_dom * weights.w_dom;
            if ((c.flags & kCandFlagUser) != 0 && odd_cn[i]->score > 50.0f) {
              c.score = std::max(c.score, odd_cn[i]->score);
            }
            rescored_set.insert(c.text);
            rescored.push_back(std::move(c));
          }
          std::sort(rescored.begin(), rescored.end(), [](const V2Candidate& a, const V2Candidate& b) {
            if (a.score != b.score) return a.score > b.score;
            return a.text < b.text;
          });
          const float tail_anchor = rescored.empty() ? 0.0f : (rescored.back().score - 1.0f);
          int tail_idx = 0;
          for (const auto& p1 : lattice.pass1_candidates) {
            if (rescored_set.find(p1.text) != rescored_set.end()) continue;
            V2Candidate c = p1;
            if (!((c.flags & kCandFlagUser) != 0 && c.score > 50.0f)) {
              c.score = tail_anchor - static_cast<float>(tail_idx++) * 0.05f;
            }
            rescored.push_back(std::move(c));
          }
          const int limit = std::max(1, std::min(128, req.max_candidates));
          if (static_cast<int>(rescored.size()) > limit) rescored.resize(static_cast<size_t>(limit));
          return rescored;
        }
      }
    }

    // If Pass-1 top-1 is a pure ASCII/version token with no Hanzi (e.g. `Qwen3.5`, `project`,
    // `release`), do not let Hanzi-ASCII fragments like `QQ嗯3.5` hijack it.
    if (!lattice.pass1_candidates.empty() &&
        lattice.pass1_candidates[0].consumed_keys == max_p1_consumed &&
        !hasHanziAndAscii(lattice.pass1_candidates[0].text)) {
      return lattice.pass1_candidates;
    }
    std::vector<const V2Candidate*> odd_mix;
    std::vector<std::string> odd_texts;
    for (const auto& p1 : lattice.pass1_candidates) {
      if (odd_mix.size() >= 20) break;
      if (p1.consumed_keys == max_p1_consumed &&
          (p1.flags & kCandFlagMixedEn) != 0 &&
          hasHanziAndAscii(p1.text)) {
        // Keep only competitive Pass-1 mixed candidates (within 3.3 pts of Pass-1 top-1) so
        // lower-freq homophone variants (e.g. 内存泄露 -4.5 pts, 变异参数 -3.8 pts) never hijack
        // attested 4-char/2+2 tech terms while still recalling `去B站看教程` (-2.4 pts).
        if (!odd_mix.empty() && p1.score < odd_mix[0]->score - 3.3f) continue;
        odd_mix.push_back(&p1);
        odd_texts.push_back(p1.text);
      }
    }
    if (odd_texts.size() >= 2 && !IsCancelled(gen)) {
      std::vector<float> nn_scores;
      if (ScoreCandidatesWithPrefixLocked(odd_texts, nn_scores, gen)) {
        std::vector<V2Candidate> rescored;
        rescored.reserve(odd_mix.size());
        std::unordered_set<std::string> rescored_set;
        for (size_t i = 0; i < odd_mix.size(); ++i) {
          V2Candidate c = *odd_mix[i];
          std::vector<uint32_t> cps;
          DecodeUtf8Codepoints(c.text, cps);
          int ascii_cnt = 0;
          for (uint32_t cp : cps) {
            if ((cp >= '0' && cp <= '9') || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
              ++ascii_cnt;
            }
          }
          float f_sp = c.features[0];
          float f_nn = nn_scores[i] + 0.80f * static_cast<float>(ascii_cnt);
          float f_lex = c.features[2];
          float f_pr = c.features[3];
          float f_cache = c.features[4];
          float f_user = c.features[5];
          float f_dom = c.features[6];
          int32_t cflags = c.flags | kCandFlagSentence;
          if (!after_hanzi.empty()) {
            f_cache += UnifiedFlypy14Lattice::ComputeAfterContextBonus(lexicon, cps, after_hanzi);
          }
          const float full_cb = session_cache.ScoreTextBoost(c.text, req.incognito);
          if (full_cb > 0.0f && (cflags & kCandFlagCacheBoost) == 0) {
            f_cache += full_cb;
            cflags |= kCandFlagCacheBoost;
          }
          c.neural_log_prob = nn_scores[i];
          c.flags = cflags;
          c.features[0] = f_sp;
          c.features[1] = f_nn;
          c.features[2] = f_lex;
          c.features[3] = f_pr;
          c.features[4] = f_cache;
          c.features[5] = f_user;
          c.features[6] = f_dom;
          c.score = f_sp * weights.w_sp + f_nn * weights.w_nn + f_lex * weights.w_lex +
                    f_pr * weights.w_pr + f_cache * weights.w_cache +
                    f_user * weights.w_user + f_dom * weights.w_dom;
          if ((c.flags & kCandFlagUser) != 0 && odd_mix[i]->score > 50.0f) {
            c.score = std::max(c.score, odd_mix[i]->score);
          }
          rescored_set.insert(c.text);
          rescored.push_back(std::move(c));
        }
        std::sort(rescored.begin(), rescored.end(), [](const V2Candidate& a, const V2Candidate& b) {
          if (a.score != b.score) return a.score > b.score;
          return a.text < b.text;
        });
        const float tail_anchor = rescored.empty() ? 0.0f : (rescored.back().score - 1.0f);
        int tail_idx = 0;
        for (const auto& p1 : lattice.pass1_candidates) {
          if (rescored_set.find(p1.text) != rescored_set.end()) continue;
          V2Candidate c = p1;
          if (!((c.flags & kCandFlagUser) != 0 && c.score > 50.0f)) {
            c.score = tail_anchor - static_cast<float>(tail_idx++) * 0.05f;
          }
          rescored.push_back(std::move(c));
        }
        const int limit = std::max(1, std::min(128, req.max_candidates));
        if (static_cast<int>(rescored.size()) > limit) rescored.resize(static_cast<size_t>(limit));
        return rescored;
      }
    }
    return lattice.pass1_candidates;
  }

  const int32_t eff_domain =
      (req.app_domain_id != kDomainGeneral) ? req.app_domain_id : session_cache.CurrentDomainId();

  // Pre-index word macro-edges ending at slot `s` AND continuing/starting at slot `s`
  // so beam expansion awards frequency-calibrated word cohesion + user/hotword/cache/domain
  // signals AND zero-cost prefix-word lookahead at ZERO extra Transformer forward cost!
  std::vector<std::vector<const LatticeWordEdge*>> words_ending_at(static_cast<size_t>(T));
  std::vector<std::vector<const LatticeWordEdge*>> words_active_at(static_cast<size_t>(T));
  for (int st = 0; st < T; ++st) {
    for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(st)]) {
      if (we.end_slot >= 2 && we.end_slot <= T) {
        words_ending_at[static_cast<size_t>(we.end_slot - 1)].push_back(&we);
        const int wlen = we.end_slot - we.start_slot;
        const bool is_user_edge = (we.layer_id == kLayerUser || (we.entry_flags & kEntryIsUser) != 0);
        // Bound non-user lookahead span to <= 4 so incremental key-by-key cache invalidation stays O(1)
        const int max_la_len = is_user_edge ? 8 : 4;
        if (wlen <= max_la_len && static_cast<int>(we.codepoints.size()) == wlen) {
          for (int s = we.start_slot; s < we.end_slot - 1; ++s) {
            words_active_at[static_cast<size_t>(s)].push_back(&we);
          }
        }
      }
    }
  }

  struct WordFeatContrib {
    float lex = 0.0f;
    float user = 0.0f;
    float cache = 0.0f;
    float dom = 0.0f;
    float wlp_delta = 0.0f;
    int32_t flags = 0;
  };

  auto computeWordEdgeFeatures = [&](const LatticeWordEdge& we) -> WordFeatContrib {
    WordFeatContrib out;
    const int wlen = we.end_slot - we.start_slot;
    const bool is_user = (we.layer_id == kLayerUser || (we.entry_flags & kEntryIsUser) != 0);
    // Continuous frequency-calibrated lexical strength (no flat > -9.0 cliff):
    //   -7.6 (汽车/参观/深圳/电池) -> freq=2.56; -9.0 (餐馆) -> 2.00;
    //   -10.4 (商旅/固态) -> 1.44; -12.6 (护国寺) -> 0.56; rare -> 0.20
    const float freq_term = std::max(0.20f, (we.word_log_freq + 14.0f) * 0.40f);
    const float len_term = (wlen == 2) ? 0.55f
                         : (wlen == 3) ? 1.55f
                         : (2.65f + 0.90f * static_cast<float>(wlen - 4));
    // Multi-char curated hotword/entity cohesion: 4-7 char entities (8-14 keys) have negligible
    // accidental collision risk and compensate for pre-2024 neural LM OOD surprise on modern POIs/IPs.
    float hot_term = 0.0f;
    if ((we.entry_flags & kEntryIsHotword) != 0) {
      if (wlen <= 2) hot_term = 1.20f;
      else if (wlen == 3) hot_term = 3.20f;
      else if (wlen == 4) hot_term = 13.50f;
      else hot_term = 18.50f + 5.50f * static_cast<float>(wlen - 5);
    }
    out.lex = freq_term + len_term + hot_term;
    if (is_user) {
      const float uboost = std::max(0.0f, we.word_log_freq + 8.0f);
      out.user += 3.20f + uboost * 0.85f;
    }
    if (we.pinned) out.user += 16.0f;
    if (we.cache_boosted) out.cache += 1.25f;
    out.wlp_delta = we.word_log_freq * 0.25f;
    out.flags = kCandFlagWord |
                (is_user ? kCandFlagUser : 0) |
                ((we.entry_flags & kEntryIsHotword) != 0 ? kCandFlagHotword : 0) |
                (we.is_fuzzy ? kCandFlagFuzzy : 0) |
                (we.cache_boosted ? kCandFlagCacheBoost : 0);
    out.dom = UnifiedFlypy14Lattice::ComputeDomainBonus(we.entry_flags, out.flags, eff_domain);
    return out;
  };

  auto scoreWordContrib = [&](const WordFeatContrib& wf) -> float {
    return wf.lex * weights.w_lex +
           wf.user * weights.w_user +
           wf.cache * weights.w_cache +
           wf.dom * weights.w_dom;
  };

  auto computeCharLexFloor = [](float char_log_freq) -> float {
    // Avoid double-counting normal char unigram frequencies against the neural LM;
    // only softly dampen genuinely rare/archaic chars (< -9.5).
    return (char_log_freq < -9.5f) ? ((char_log_freq + 9.5f) * 0.25f) : 0.0f;
  };

  // Precompute per-slot prefix-word lookahead (for beam pruning priority ONLY, never added to final score).
  // Keep lookahead conservative and gated to strong words (freq > -10.5 or len >= 3 or user) so
  // standalone sentence-initial verbs/function chars (e.g. 请 in 请财务部门/请各业务线) are never crowded out.
  std::vector<std::unordered_map<uint32_t, float>> start_lookahead(static_cast<size_t>(T));
  for (int s = 0; s < T - 1; ++s) {
    auto& la = start_lookahead[static_cast<size_t>(s)];
    for (const LatticeWordEdge* we : words_active_at[static_cast<size_t>(s)]) {
      if (we->start_slot != s || we->codepoints.empty()) continue;
      const int wlen = we->end_slot - we->start_slot;
      const bool is_user = (we->layer_id == kLayerUser || (we->entry_flags & kEntryIsUser) != 0);
      if (!is_user && wlen == 2 && we->word_log_freq < -10.5f) continue;
      const float scale = is_user ? 0.45f : 0.24f;
      const float contrib = scoreWordContrib(computeWordEdgeFeatures(*we)) * scale;
      if (contrib > 0.0f) {
        auto& slot_val = la[we->codepoints[0]];
        if (contrib > slot_val) slot_val = contrib;
      }
    }
  }

  // Build per-slot cache keys for incremental cross-keystroke beam reuse
  // Quantize weights into key so SetScoringWeights / calibration sweeps stay 100% consistent.
  char w_sig[64];
  std::snprintf(w_sig, sizeof(w_sig), "%d,%d,%d,%d,%d,%d,%d",
                static_cast<int>(std::lround(weights.w_sp * 100.0f)),
                static_cast<int>(std::lround(weights.w_nn * 100.0f)),
                static_cast<int>(std::lround(weights.w_lex * 100.0f)),
                static_cast<int>(std::lround(weights.w_pr * 100.0f)),
                static_cast<int>(std::lround(weights.w_cache * 100.0f)),
                static_cast<int>(std::lround(weights.w_user * 100.0f)),
                static_cast<int>(std::lround(weights.w_dom * 100.0f)));
  std::vector<std::string> slot_keys(static_cast<size_t>(T));
  for (int s = 0; s < T; ++s) {
    std::string key;
    key.reserve(96);
    if (static_cast<size_t>(s * 2 + 1) < lattice.effective_code.size()) {
      key.push_back(lattice.effective_code[static_cast<size_t>(s * 2)]);
      key.push_back(lattice.effective_code[static_cast<size_t>(s * 2 + 1)]);
    }
    key.push_back('|');
    key.append(std::to_string(req.fuzzy_mask));
    key.push_back(req.enable_spatial ? '1' : '0');
    key.push_back(req.incognito ? '1' : '0');
    key.push_back(':');
    key.append(std::to_string(eff_domain));
    key.push_back('|');
    key.append(w_sig);
    key.push_back('|');
    key.append(std::to_string(words_ending_at[static_cast<size_t>(s)].size()));
    key.push_back('/');
    key.append(std::to_string(words_active_at[static_cast<size_t>(s)].size()));
    const auto& sc_list = lattice.slot_chars[static_cast<size_t>(s)];
    const size_t fp_n = std::min<size_t>(6, sc_list.size());
    for (size_t i = 0; i < fp_n; ++i) {
      key.push_back(':');
      key.append(std::to_string(sc_list[i].codepoint));
    }
    slot_keys[static_cast<size_t>(s)] = std::move(key);
  }

  // Reuse matching prefix beam levels across consecutive keystrokes!
  if (beam_cache_ctx_tokens_ != ctx_tokens) {
    beam_cache_ctx_tokens_ = ctx_tokens;
    beam_levels_.clear();
  }
  int cached_match = 0;
  const int max_match = std::min(T, static_cast<int>(beam_levels_.size()));
  while (cached_match < max_match) {
    const int expected_bw = (cached_match < 2) ? 12 : 8;
    const auto& lvl = beam_levels_[static_cast<size_t>(cached_match)];
    if (lvl.slot_key == slot_keys[static_cast<size_t>(cached_match)] &&
        lvl.beam_width == expected_bw && !lvl.nodes.empty()) {
      ++cached_match;
    } else {
      break;
    }
  }
  if (static_cast<int>(beam_levels_.size()) > cached_match) {
    beam_levels_.resize(static_cast<size_t>(cached_match));
  }

  auto computePrefixLookahead = [&](int slot_idx, const std::vector<uint32_t>& cand_cps) -> float {
    if (slot_idx >= T - 1 || cand_cps.empty()) return 0.0f;
    float best_la = 0.0f;
    const uint32_t cur_cp = cand_cps.back();
    const auto& la_map = start_lookahead[static_cast<size_t>(slot_idx)];
    auto it = la_map.find(cur_cp);
    if (it != la_map.end()) best_la = it->second;
    // Also reward staying on-track in the middle of a 3+ char dictionary/user word (start_slot < slot_idx)
    for (const LatticeWordEdge* we : words_active_at[static_cast<size_t>(slot_idx)]) {
      if (we->start_slot >= slot_idx) continue;
      const int matched_len = slot_idx - we->start_slot + 1;
      if (static_cast<int>(cand_cps.size()) < matched_len) continue;
      bool match = true;
      const size_t base = cand_cps.size() - static_cast<size_t>(matched_len);
      for (int k = 0; k < matched_len; ++k) {
        if (cand_cps[base + static_cast<size_t>(k)] != we->codepoints[static_cast<size_t>(k)]) {
          match = false;
          break;
        }
      }
      if (match) {
        const bool is_user = (we->layer_id == kLayerUser || (we->entry_flags & kEntryIsUser) != 0);
        const float frac = static_cast<float>(matched_len) / static_cast<float>(we->end_slot - we->start_slot);
        const float la_sc = scoreWordContrib(computeWordEdgeFeatures(*we)) *
                            (is_user ? (0.40f + 0.35f * frac) : (0.22f + 0.25f * frac));
        if (la_sc > best_la) best_la = la_sc;
      }
    }
    return best_la;
  };

  // Note: Level T-1 is NEVER materialized (0 Transformer passes on the last syllable!)
  for (int s = cached_match; s < T; ++s) {
    if (IsCancelled(gen)) return lattice.pass1_candidates;

    const int beam_width = (s < 2) ? 12 : 8;
    const auto& sc_list = lattice.slot_chars[static_cast<size_t>(s)];
    const size_t max_chars = std::min<size_t>(88, sc_list.size());
    const auto& ending_words = words_ending_at[static_cast<size_t>(s)];

    std::vector<IncBeamNode> next_nodes;

    if (s == 0) {
      if (!has_cached_prefix_logz_) {
        cached_prefix_logz_ = ComputeExactLogZLocked(cached_prefix_last_hidden_.data());
        has_cached_prefix_logz_ = true;
      }
      const float root_lz = cached_prefix_logz_;
      next_nodes.reserve(max_chars);
      for (size_t ci = 0; ci < max_chars; ++ci) {
        const auto& ce = sc_list[ci];
        auto tid_it = cp_to_id_.find(ce.codepoint);
        const int tid = (tid_it != cp_to_id_.end()) ? tid_it->second : cfg_.unk_id;
        const float nn_lp = (tid == cfg_.unk_id)
                                ? kUnkTokenPenalty
                                : (ComputeTokenLogitLocked(cached_prefix_last_hidden_.data(), tid) - root_lz);
        const float cb = session_cache.ScoreCharBoost(ce.codepoint, req.incognito);

        IncBeamNode n;
        n.parent_idx = -1;
        n.token_id = tid;
        n.g_neural = nn_lp;
        n.f_sp = ce.spatial_penalty;
        n.f_lex = computeCharLexFloor(ce.char_log_freq);
        n.f_pr = ce.polyphone_prior;
        n.f_cache = cb * 0.45f;
        n.f_user = ce.pinned ? 14.0f : 0.0f;
        n.f_dom = 0.0f;
        n.g_lex = n.f_sp * weights.w_sp + n.f_lex * weights.w_lex + n.f_pr * weights.w_pr +
                  n.f_cache * weights.w_cache + n.f_user * weights.w_user + n.f_dom * weights.w_dom;
        n.word_lp = ce.char_log_freq;
        n.cps.push_back(ce.codepoint);
        const float la = (T > 1) ? computePrefixLookahead(0, n.cps) : 0.0f;
        n.f_priority = n.g_neural * weights.w_nn + n.g_lex + la;
        n.flags = kCandFlagChar | (ce.is_fuzzy ? kCandFlagFuzzy : 0) | (cb > 0.0f ? kCandFlagCacheBoost : 0);
        n.text = ce.utf8_char;
        n.xiaohe = ce.exact_xiaohe;
        next_nodes.push_back(std::move(n));
      }
    } else {
      if (!MaterializeBeamLevelLocked(s - 1, gen)) {
        return lattice.pass1_candidates;
      }
      const auto& parents = beam_levels_[static_cast<size_t>(s - 1)].nodes;
      next_nodes.reserve(parents.size() * max_chars);

      for (int pi = 0; pi < static_cast<int>(parents.size()); ++pi) {
        const auto& p = parents[static_cast<size_t>(pi)];
        const float lz = p.cached_logz;
        for (size_t ci = 0; ci < max_chars; ++ci) {
          const auto& ce = sc_list[ci];
          auto tid_it = cp_to_id_.find(ce.codepoint);
          const int tid = (tid_it != cp_to_id_.end()) ? tid_it->second : cfg_.unk_id;
          const float nn_lp = (tid == cfg_.unk_id)
                                  ? kUnkTokenPenalty
                                  : (ComputeTokenLogitLocked(p.hidden.data(), tid) - lz);
          const float cb = session_cache.ScoreCharBoost(ce.codepoint, req.incognito);
          std::string cand_text = p.text + ce.utf8_char;

          // Non-overlapping Viterbi word segmentation over word-level features (f_lex, f_user, f_cache, f_dom):
          // Option 0: extend parent `p` with single character `ce` (no new word ending at `s`).
          float best_lex = p.f_lex + computeCharLexFloor(ce.char_log_freq);
          float best_cache = p.f_cache + cb * 0.40f;
          float best_user = p.f_user + (ce.pinned ? 14.0f : 0.0f);
          float best_dom = p.f_dom;
          float best_wlp = p.word_lp + ce.char_log_freq;
          int32_t best_wflags = p.flags | kCandFlagChar;
          float best_seg_sc = best_lex * weights.w_lex + best_cache * weights.w_cache +
                              best_user * weights.w_user + best_dom * weights.w_dom;

          // Option `we`: complete a dictionary/user word spanning [st .. s], inheriting word features
          // from the non-overlapping ancestor BEFORE `st` (`anc` at level `st - 1`) to prevent
          // double-counting overlapping words (e.g. 长[老酒]店 vs 商旅|酒店, 不[知]道 vs 不知道).
          for (const LatticeWordEdge* we : ending_words) {
            const size_t wbytes = we->utf8_word.size();
            if (cand_text.size() >= wbytes &&
                std::memcmp(cand_text.data() + (cand_text.size() - wbytes), we->utf8_word.data(), wbytes) == 0) {
              const int st = we->start_slot;
              const IncBeamNode* anc = nullptr;
              if (st > 0) {
                int lvl = s - 2;
                int idx = p.parent_idx;
                while (lvl > st - 1 && idx >= 0) {
                  idx = beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(idx)].parent_idx;
                  --lvl;
                }
                if (lvl == st - 1 && idx >= 0) {
                  anc = &beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(idx)];
                }
              }
              const WordFeatContrib wf = computeWordEdgeFeatures(*we);
              const float c_lex = (anc ? anc->f_lex : 0.0f) + wf.lex;
              const float c_cache = (anc ? anc->f_cache : 0.0f) + wf.cache + cb * 0.40f;
              const float c_user = (anc ? anc->f_user : 0.0f) + wf.user + (ce.pinned ? 14.0f : 0.0f);
              const float c_dom = (anc ? anc->f_dom : 0.0f) + wf.dom;
              const float c_sc = c_lex * weights.w_lex + c_cache * weights.w_cache +
                                 c_user * weights.w_user + c_dom * weights.w_dom;
              if (c_sc > best_seg_sc) {
                best_seg_sc = c_sc;
                best_lex = c_lex;
                best_cache = c_cache;
                best_user = c_user;
                best_dom = c_dom;
                best_wlp = (anc ? anc->word_lp : 0.0f) + we->word_log_freq;
                best_wflags = (anc ? anc->flags : 0) | kCandFlagChar | wf.flags;
              }
            }
          }

          IncBeamNode n;
          n.parent_idx = pi;
          n.token_id = tid;
          n.g_neural = p.g_neural + nn_lp;
          n.f_sp = p.f_sp + ce.spatial_penalty;
          n.f_lex = best_lex;
          n.f_pr = p.f_pr + ce.polyphone_prior;
          n.f_cache = best_cache;
          n.f_user = best_user;
          n.f_dom = best_dom;
          n.g_lex = n.f_sp * weights.w_sp + n.f_lex * weights.w_lex + n.f_pr * weights.w_pr +
                    n.f_cache * weights.w_cache + n.f_user * weights.w_user + n.f_dom * weights.w_dom;
          n.word_lp = best_wlp;
          n.cps = p.cps;
          n.cps.push_back(ce.codepoint);
          const float la = (s < T - 1) ? computePrefixLookahead(s, n.cps) : 0.0f;
          n.f_priority = n.g_neural * weights.w_nn + n.g_lex + la;
          n.flags = best_wflags | (ce.is_fuzzy ? kCandFlagFuzzy : 0) |
                    (cb > 0.0f ? kCandFlagCacheBoost : 0);
          n.text = std::move(cand_text);
          n.xiaohe = p.xiaohe + ce.exact_xiaohe;
          next_nodes.push_back(std::move(n));
        }
      }
    }

    // Deduplicate by full text and prune to `beam_width`
    std::sort(next_nodes.begin(), next_nodes.end(), [](const IncBeamNode& a, const IncBeamNode& b) {
      return a.f_priority > b.f_priority;
    });
    std::vector<IncBeamNode> pruned;
    pruned.reserve(static_cast<size_t>(beam_width));
    std::unordered_set<std::string> seen_text;
    seen_text.reserve(static_cast<size_t>(beam_width) * 2u);
    for (auto& n : next_nodes) {
      if (seen_text.insert(n.text).second) {
        pruned.push_back(std::move(n));
        if (static_cast<int>(pruned.size()) >= beam_width) break;
      }
    }

    IncBeamLevel lvl;
    lvl.slot_key = slot_keys[static_cast<size_t>(s)];
    lvl.beam_width = beam_width;
    lvl.nodes = std::move(pruned);
    beam_levels_.push_back(std::move(lvl));
  }

  // Merge Beam completions at beam_levels_[T-1] with Pass-1 candidates
  std::unordered_map<std::string, V2Candidate> merged;
  for (const auto& h : beam_levels_[static_cast<size_t>(T - 1)].nodes) {
    float f_sp = h.f_sp;
    float f_nn = h.g_neural;
    float f_lex = h.f_lex;
    float f_pr = h.f_pr;
    float f_cache = h.f_cache;
    float f_user = h.f_user;
    float f_dom = h.f_dom;

    if (!after_hanzi.empty()) {
      f_cache += UnifiedFlypy14Lattice::ComputeAfterContextBonus(lexicon, h.cps, after_hanzi);
    }
    const float full_cb = session_cache.ScoreTextBoost(h.text, req.incognito);
    int32_t cflags = h.flags | (T >= 2 ? kCandFlagSentence : kCandFlagChar);
    if (full_cb > 0.0f && (cflags & kCandFlagCacheBoost) == 0) {
      f_cache += full_cb;
      cflags |= kCandFlagCacheBoost;
    }
    const float final_sc = f_sp * weights.w_sp + f_nn * weights.w_nn + f_lex * weights.w_lex +
                           f_pr * weights.w_pr + f_cache * weights.w_cache +
                           f_user * weights.w_user + f_dom * weights.w_dom;

    V2Candidate c;
    c.text = h.text;
    c.reading = lexicon.ConvertXiaoheSequenceToPinyin(h.xiaohe);
    if (c.reading.empty()) c.reading = h.xiaohe;
    c.score = final_sc;
    c.word_log_prob = h.word_lp;
    c.neural_log_prob = h.g_neural;
    c.flags = cflags;
    c.consumed_keys = T * 2;
    c.features[0] = f_sp;
    c.features[1] = f_nn;
    c.features[2] = f_lex;
    c.features[3] = f_pr;
    c.features[4] = f_cache;
    c.features[5] = f_user;
    c.features[6] = f_dom;
    auto it = merged.find(c.text);
    if (it == merged.end() || c.score > it->second.score) {
      merged[c.text] = std::move(c);
    }
  }

  // Exact 7-feature scorer for any full-span pure-CN sentence (exact same Viterbi word segmentation
  // and feature weights as the incremental beam, used by both Pass-1 rescue and Post-Beam Local Repair).
  auto buildExactPureCnCandidate = [&](const std::string& text,
                                       const std::vector<uint32_t>& cps,
                                       float f_nn,
                                       int32_t base_flags,
                                       float base_wlp,
                                       float base_score_floor) -> V2Candidate {
    V2Candidate c;
    c.text = text;
    c.consumed_keys = T * 2;
    c.word_log_prob = base_wlp;
    float f_sp = 0.0f, f_lex = 0.0f, f_pr = 0.0f, f_cache = 0.0f, f_user = 0.0f, f_dom = 0.0f;
    int32_t cflags = base_flags | (T >= 2 ? kCandFlagSentence : kCandFlagChar);
    std::string xiaohe_seq;
    xiaohe_seq.reserve(static_cast<size_t>(T) * 2u);
    if (static_cast<int>(cps.size()) == T) {
      struct SegNode {
        float real_sp = 0.0f, dp_sp = 0.0f;
        float lex = 0.0f, cache = 0.0f, user = 0.0f, dom = 0.0f;
        float wlp = 0.0f;
        int32_t flags = 0;
      };
      std::vector<SegNode> seg(static_cast<size_t>(T) + 1u);
      std::string prefix_str;
      prefix_str.reserve(text.size());
      for (int s = 0; s < T; ++s) {
        AppendUtf8(cps[static_cast<size_t>(s)], prefix_str);
        const auto& sc_list = lattice.slot_chars[static_cast<size_t>(s)];
        const LatticeCharEdge* matched_ce = nullptr;
        for (const auto& ce : sc_list) {
          if (ce.codepoint == cps[static_cast<size_t>(s)]) {
            matched_ce = &ce;
            break;
          }
        }
        float c_floor = 0.0f;
        float c_pin = 0.0f;
        float c_lp = -10.5f;
        float c_real_sp = 0.0f;
        float c_dp_sp = -20.0f;
        if (matched_ce) {
          c_real_sp = matched_ce->spatial_penalty;
          c_dp_sp = matched_ce->spatial_penalty;
          c_floor = computeCharLexFloor(matched_ce->char_log_freq);
          f_pr += matched_ce->polyphone_prior;
          c_lp = matched_ce->char_log_freq;
          if (matched_ce->pinned) c_pin = 14.0f;
          xiaohe_seq += matched_ce->exact_xiaohe;
        }
        const float cb = session_cache.ScoreCharBoost(cps[static_cast<size_t>(s)], req.incognito);
        const float cb_step = cb * (s == 0 ? 0.45f : 0.40f);
        SegNode best = seg[static_cast<size_t>(s)];
        best.real_sp += c_real_sp;
        best.dp_sp += c_dp_sp;
        best.lex += c_floor;
        best.cache += cb_step;
        best.user += c_pin;
        best.wlp += c_lp;
        float best_sc = best.dp_sp * weights.w_sp + best.lex * weights.w_lex +
                        best.cache * weights.w_cache + best.user * weights.w_user +
                        best.dom * weights.w_dom;
        if (s > 0) {
          for (const LatticeWordEdge* we : words_ending_at[static_cast<size_t>(s)]) {
            const size_t wbytes = we->utf8_word.size();
            if (prefix_str.size() >= wbytes &&
                std::memcmp(prefix_str.data() + (prefix_str.size() - wbytes), we->utf8_word.data(), wbytes) == 0) {
              const WordFeatContrib wf = computeWordEdgeFeatures(*we);
              const SegNode& base = seg[static_cast<size_t>(we->start_slot)];
              SegNode cand;
              cand.real_sp = base.real_sp + we->spatial_penalty;
              cand.dp_sp = base.dp_sp + we->spatial_penalty;
              cand.lex = base.lex + wf.lex;
              cand.cache = base.cache + wf.cache + cb_step;
              cand.user = base.user + wf.user + c_pin;
              cand.dom = base.dom + wf.dom;
              cand.wlp = base.wlp + we->word_log_freq;
              cand.flags = base.flags | wf.flags;
              const float c_sc = cand.dp_sp * weights.w_sp + cand.lex * weights.w_lex +
                                 cand.cache * weights.w_cache + cand.user * weights.w_user +
                                 cand.dom * weights.w_dom;
              if (c_sc > best_sc) {
                best_sc = c_sc;
                best = cand;
              }
            }
          }
        }
        seg[static_cast<size_t>(s + 1)] = best;
      }
      f_sp = seg[static_cast<size_t>(T)].real_sp;
      f_lex = seg[static_cast<size_t>(T)].lex;
      f_cache = seg[static_cast<size_t>(T)].cache;
      f_user = seg[static_cast<size_t>(T)].user;
      f_dom = seg[static_cast<size_t>(T)].dom;
      cflags |= seg[static_cast<size_t>(T)].flags;
      if (base_wlp == 0.0f) c.word_log_prob = seg[static_cast<size_t>(T)].wlp;
    }
    if ((base_flags & kCandFlagUser) != 0 && f_user < 3.0f) {
      f_user += 3.5f + std::max(0.0f, base_wlp + 8.0f) * 0.85f;
    }
    if (!after_hanzi.empty()) {
      f_cache += UnifiedFlypy14Lattice::ComputeAfterContextBonus(lexicon, cps, after_hanzi);
    }
    const float full_cb = session_cache.ScoreTextBoost(text, req.incognito);
    if (full_cb > 0.0f && (cflags & kCandFlagCacheBoost) == 0) {
      f_cache += full_cb;
      cflags |= kCandFlagCacheBoost;
    }
    c.reading = lexicon.ConvertXiaoheSequenceToPinyin(xiaohe_seq);
    if (c.reading.empty()) c.reading = xiaohe_seq;
    c.neural_log_prob = f_nn;
    c.flags = cflags;
    c.features[0] = f_sp;
    c.features[1] = f_nn;
    c.features[2] = f_lex;
    c.features[3] = f_pr;
    c.features[4] = f_cache;
    c.features[5] = f_user;
    c.features[6] = f_dom;
    c.score = f_sp * weights.w_sp + f_nn * weights.w_nn + f_lex * weights.w_lex +
              f_pr * weights.w_pr + f_cache * weights.w_cache +
              f_user * weights.w_user + f_dom * weights.w_dom;
    if ((base_flags & kCandFlagUser) != 0 && base_score_floor > 50.0f) {
      c.score = std::max(c.score, base_score_floor);
    }
    return c;
  };

  // Unified rescue rescoring for missing full-span candidates (exact same 7-feature scale as beam!):
  //   1) Always rescue top missing learned user entry (`kCandFlagUser`, T <= 10) for Axis 7 multi-turn recall.
  //   2) Rescue top missing Pass-1 lexical winners up to T <= 24 (0ms when already present in beam).
  //   3) Rescue inline mixed CN-EN candidates (containing BOTH Hanzi and ASCII alnum).
  if (!IsCancelled(gen)) {
    std::vector<const V2Candidate*> missing_p1;
    std::vector<bool> missing_is_inline_mix;
    std::vector<std::string> missing_texts;
    bool added_user = false;
    int added_top_p1 = 0;
    int added_fuzzy_p1 = 0;
    int added_inline_mix = 0;
    const bool beam_empty = beam_levels_[static_cast<size_t>(T - 1)].nodes.empty();
    float best_cn_p1_score = -1e9f;
    for (const auto& p1 : lattice.pass1_candidates) {
      if (p1.consumed_keys == T * 2 && (p1.flags & kCandFlagMixedEn) == 0) {
        if (p1.score > best_cn_p1_score) best_cn_p1_score = p1.score;
      }
    }
    const int max_inline_mix = beam_empty ? 24 : ((T <= 10) ? 22 : ((T <= 12) ? 6 : 0));
    for (const auto& p1 : lattice.pass1_candidates) {
      if (p1.consumed_keys != T * 2) continue;
      if (merged.find(p1.text) != merged.end()) continue;
      if ((p1.flags & kCandFlagMixedEn) != 0) {
        if (added_inline_mix < max_inline_mix &&
            (beam_empty || best_cn_p1_score < -1e8f || p1.score >= best_cn_p1_score - 3.5f) &&
            hasHanziAndAscii(p1.text)) {
          missing_p1.push_back(&p1);
          missing_is_inline_mix.push_back(true);
          missing_texts.push_back(p1.text);
          ++added_inline_mix;
        }
        continue;
      }
      const bool is_user_cand = (p1.flags & kCandFlagUser) != 0;
      if (is_user_cand && !added_user && T <= 10) {
        missing_p1.push_back(&p1);
        missing_is_inline_mix.push_back(false);
        missing_texts.push_back(p1.text);
        added_user = true;
      } else if (!is_user_cand && added_top_p1 < 1 && (T <= 8 || T >= 14) && T <= 24) {
        missing_p1.push_back(&p1);
        missing_is_inline_mix.push_back(false);
        missing_texts.push_back(p1.text);
        ++added_top_p1;
      } else if (!is_user_cand && added_fuzzy_p1 < 6 && T <= 3 &&
                 (p1.flags & kCandFlagWord) != 0 && (p1.flags & kCandFlagFuzzy) != 0) {
        missing_p1.push_back(&p1);
        missing_is_inline_mix.push_back(false);
        missing_texts.push_back(p1.text);
        ++added_fuzzy_p1;
      }
    }
    if (!missing_texts.empty()) {
      std::vector<float> p1_nn_scores;
      if (ScoreCandidatesWithPrefixLocked(missing_texts, p1_nn_scores, gen)) {
        for (size_t i = 0; i < missing_p1.size(); ++i) {
          V2Candidate c = *missing_p1[i];
          std::vector<uint32_t> cps;
          DecodeUtf8Codepoints(c.text, cps);
          if (missing_is_inline_mix[i]) {
            int ascii_cnt = 0;
            for (uint32_t cp : cps) {
              if ((cp >= '0' && cp <= '9') || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
                ++ascii_cnt;
              }
            }
            float f_sp = c.features[0];
            // Token-length parity compensation: every 2 keys of English produces 2 single-letter
            // ASCII tokens vs 1 Hanzi token on a Chinese char-LM. Keep <=3 ASCII chars conservative
            // (0.80/char) so short acronyms (IP/AI) never hijack pure Chinese, while compensating
            // multi-letter curated EN spans (Cursor+PR, Docker, Python, WiFi) accurately.
            const float ascii_parity =
                (ascii_cnt <= 3)
                    ? (0.80f * static_cast<float>(ascii_cnt))
                    : (2.40f + 2.70f * static_cast<float>(ascii_cnt - 3));
            float f_nn = p1_nn_scores[i] + ascii_parity;
            float f_lex = c.features[2];
            float f_pr = c.features[3];
            float f_cache = c.features[4];
            float f_user = c.features[5];
            float f_dom = c.features[6];
            int32_t cflags = c.flags | (T >= 2 ? kCandFlagSentence : 0);
            if (!after_hanzi.empty()) {
              f_cache += UnifiedFlypy14Lattice::ComputeAfterContextBonus(lexicon, cps, after_hanzi);
            }
            const float full_cb = session_cache.ScoreTextBoost(c.text, req.incognito);
            if (full_cb > 0.0f && (cflags & kCandFlagCacheBoost) == 0) {
              f_cache += full_cb;
              cflags |= kCandFlagCacheBoost;
            }
            c.neural_log_prob = p1_nn_scores[i];
            c.flags = cflags;
            c.features[0] = f_sp;
            c.features[1] = f_nn;
            c.features[2] = f_lex;
            c.features[3] = f_pr;
            c.features[4] = f_cache;
            c.features[5] = f_user;
            c.features[6] = f_dom;
            c.score = f_sp * weights.w_sp + f_nn * weights.w_nn + f_lex * weights.w_lex +
                      f_pr * weights.w_pr + f_cache * weights.w_cache +
                      f_user * weights.w_user + f_dom * weights.w_dom;
            if ((c.flags & kCandFlagUser) != 0 && missing_p1[i]->score > 50.0f) {
              c.score = std::max(c.score, missing_p1[i]->score);
            }
            merged[c.text] = std::move(c);
            continue;
          }
          V2Candidate scored = buildExactPureCnCandidate(
              c.text, cps, p1_nn_scores[i], c.flags, c.word_log_prob, missing_p1[i]->score);
          if (scored.reading.empty()) scored.reading = c.reading;
          merged[scored.text] = std::move(scored);
        }
      }
    }

    // Post-Beam Bidirectional Lexical-Neural Splice & High-Surprisal Local Word Repair (T >= 6):
    // Left-to-right neural beam cannot see the right half of a long sentence when deciding an
    // ambiguous 2-char word (`地温` vs `低温` before `超导`, `坚固` vs `兼顾` before `安全性`,
    // `以前出席` vs `提前熟悉` before `会议议程`, `晚才...` vs Pass-1 `请财务部门...`).
    // Using the exact per-slot surprisal already computed by the beam + Pass-1 global Viterbi DP,
    // propose targeted dictionary-word patches & boundary splices and evaluate them in 1-2 compact
    // Prefix-Trie batched calls under the EXACT same 7-feature objective (mathematically zero scoring regression).
    if (!IsCancelled(gen) && !beam_empty && T >= 14 && T <= 24 && lattice.locked_slots == 0) {
      auto encodeCps = [](const std::vector<uint32_t>& v) -> std::string {
        std::string s;
        s.reserve(v.size() * 3u);
        for (uint32_t cp : v) AppendUtf8(cp, s);
        return s;
      };

      // Locate best pure-CN full-span candidate in `merged` and top pure-CN Pass-1 candidate
      const V2Candidate* best_ptr = nullptr;
      for (const auto& kv : merged) {
        if (kv.second.consumed_keys != T * 2 || (kv.second.flags & kCandFlagMixedEn) != 0) continue;
        if (!best_ptr || kv.second.score > best_ptr->score) best_ptr = &kv.second;
      }
      std::vector<uint32_t> p1_cps;
      for (const auto& p1 : lattice.pass1_candidates) {
        if (p1.consumed_keys == T * 2 && (p1.flags & kCandFlagMixedEn) == 0) {
          std::vector<uint32_t> tmp;
          DecodeUtf8Codepoints(p1.text, tmp);
          if (static_cast<int>(tmp.size()) == T) {
            p1_cps = std::move(tmp);
            break;
          }
        }
      }

      if (best_ptr) {
        std::vector<uint32_t> cur_cps;
        DecodeUtf8Codepoints(best_ptr->text, cur_cps);
        float cur_best_score = best_ptr->score;
        if (static_cast<int>(cur_cps.size()) == T) {
          const auto& last_nodes = beam_levels_[static_cast<size_t>(T - 1)].nodes;
          std::vector<uint32_t> beam0_cps;
          if (!last_nodes.empty() && static_cast<int>(last_nodes[0].cps.size()) == T) {
            beam0_cps = last_nodes[0].cps;
          }
          std::vector<uint32_t> alt_cps =
              (static_cast<int>(p1_cps.size()) == T && p1_cps != cur_cps) ? p1_cps : beam0_cps;

          auto estimateCharLmSlots = [&](const std::vector<uint32_t>& seq, std::vector<float>& out_nn) {
            out_nn.assign(static_cast<size_t>(T), -3.8f);
            for (int s = 0; s < T; ++s) {
              const uint16_t cur16 = seq[static_cast<size_t>(s)] <= 0xFFFFu
                                         ? static_cast<uint16_t>(seq[static_cast<size_t>(s)])
                                         : 0;
              const uint16_t p1 = (s >= 1 && seq[static_cast<size_t>(s - 1)] <= 0xFFFFu)
                                      ? static_cast<uint16_t>(seq[static_cast<size_t>(s - 1)])
                                      : 0;
              const uint16_t p0 = (s >= 2 && seq[static_cast<size_t>(s - 2)] <= 0xFFFFu)
                                      ? static_cast<uint16_t>(seq[static_cast<size_t>(s - 2)])
                                      : 0;
              out_nn[static_cast<size_t>(s)] =
                  (cur16 != 0) ? (-static_cast<float>(lexicon.CharLmStepCost(p0, p1, cur16)) / 6.0f) : -5.5f;
            }
          };

          std::vector<float> slot_nn(static_cast<size_t>(T), -3.8f);
          int match_idx = -1;
          for (size_t ni = 0; ni < last_nodes.size(); ++ni) {
            if (last_nodes[ni].text == best_ptr->text) {
              match_idx = static_cast<int>(ni);
              break;
            }
          }
          if (match_idx >= 0) {
            int idx = match_idx;
            for (int lvl = T - 1; lvl >= 0 && idx >= 0; --lvl) {
              const auto& node = beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(idx)];
              float prev_g = 0.0f;
              if (lvl > 0 && node.parent_idx >= 0) {
                prev_g = beam_levels_[static_cast<size_t>(lvl - 1)]
                             .nodes[static_cast<size_t>(node.parent_idx)]
                             .g_neural;
              }
              slot_nn[static_cast<size_t>(lvl)] = node.g_neural - prev_g;
              idx = node.parent_idx;
            }
          } else {
            estimateCharLmSlots(cur_cps, slot_nn);
          }

          auto spanLexStrength = [&](const std::vector<uint32_t>& seq, int ds, int de) -> float {
            float score = 0.0f;
            for (int st = ds; st < de; ++st) {
              for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(st)]) {
                const int wlen = we.end_slot - we.start_slot;
                if (wlen < 2 || we.end_slot > de || static_cast<int>(we.codepoints.size()) != wlen) continue;
                bool ok = true;
                for (int k = 0; k < wlen; ++k) {
                  if (seq[static_cast<size_t>(st + k)] != we.codepoints[static_cast<size_t>(k)]) {
                    ok = false;
                    break;
                  }
                }
                if (ok) {
                  score += std::max(0.2f, (we.word_log_freq + 14.0f) * 0.4f) + static_cast<float>(wlen);
                  break;
                }
              }
            }
            return score;
          };

          std::vector<uint32_t> pending_union_cps;
          auto runRepairRound = [&](int round_idx, int max_splices, int max_patches) -> float {
            std::vector<std::string> prop_texts;
            std::vector<std::vector<uint32_t>> prop_cps;
            std::vector<std::pair<int, int>> prop_spans;  // edited [st, en) interval for disjoint union
            std::unordered_set<std::string> prop_seen;
            const int hard_cap = max_splices + max_patches + 1;
            auto tryPush = [&](const std::vector<uint32_t>& cand_cps, int cap, int p_st, int p_en) -> bool {
              if (static_cast<int>(prop_texts.size()) >= cap) return false;
              std::string t = encodeCps(cand_cps);
              if (merged.find(t) != merged.end() || !prop_seen.insert(t).second) return false;
              prop_texts.push_back(std::move(t));
              prop_cps.push_back(cand_cps);
              prop_spans.emplace_back(p_st, p_en);
              return true;
            };

            if (!pending_union_cps.empty()) {
              tryPush(pending_union_cps, hard_cap, 0, T);
              pending_union_cps.clear();
            }

            // (a) Round 0: Bidirectional Pass-1 <-> Beam boundary splices FIRST (so left_alt/right_alt
            // are never dropped by seg_pushed), followed by lexical-arbitrated merge & top diff segments.
            if (round_idx == 0 && max_splices > 0 && static_cast<int>(alt_cps.size()) == T) {
              int diff_cnt = 0;
              for (int s = 0; s < T; ++s) {
                if (cur_cps[static_cast<size_t>(s)] != alt_cps[static_cast<size_t>(s)]) ++diff_cnt;
              }
              if (diff_cnt > 0 && diff_cnt < T) {
                for (int a = 2; a <= T - 2; ++a) {
                  if (cur_cps[static_cast<size_t>(a)] == alt_cps[static_cast<size_t>(a)] &&
                      cur_cps[static_cast<size_t>(a + 1)] == alt_cps[static_cast<size_t>(a + 1)]) {
                    std::vector<uint32_t> left_alt = cur_cps;
                    for (int k = 0; k < a; ++k) left_alt[static_cast<size_t>(k)] = alt_cps[static_cast<size_t>(k)];
                    tryPush(left_alt, max_splices, 0, a);
                    std::vector<uint32_t> right_alt = cur_cps;
                    for (int k = a; k < T; ++k) right_alt[static_cast<size_t>(k)] = alt_cps[static_cast<size_t>(k)];
                    tryPush(right_alt, max_splices, a, T);
                    break;
                  }
                }
                std::vector<uint32_t> merged_lex = cur_cps;
                bool any_lex_swap = false;
                std::vector<std::pair<int, int>> diff_segs;
                int s = 0;
                while (s < T) {
                  if (cur_cps[static_cast<size_t>(s)] == alt_cps[static_cast<size_t>(s)]) {
                    ++s;
                    continue;
                  }
                  int e = s + 1;
                  while (e < T && cur_cps[static_cast<size_t>(e)] != alt_cps[static_cast<size_t>(e)]) ++e;
                  if (spanLexStrength(alt_cps, s, e) > spanLexStrength(cur_cps, s, e) + 0.5f) {
                    for (int k = s; k < e; ++k) merged_lex[static_cast<size_t>(k)] = alt_cps[static_cast<size_t>(k)];
                    any_lex_swap = true;
                  }
                  diff_segs.emplace_back(s, e);
                  s = e;
                }
                if (any_lex_swap) tryPush(merged_lex, max_splices, 0, T);
                int seg_pushed = 0;
                for (const auto& ds : diff_segs) {
                  if (seg_pushed >= 2) break;
                  std::vector<uint32_t> patched = cur_cps;
                  for (int k = ds.first; k < ds.second; ++k) patched[static_cast<size_t>(k)] = alt_cps[static_cast<size_t>(k)];
                  if (tryPush(patched, max_splices, ds.first, ds.second)) ++seg_pushed;
                }
              }
            }

            // (b) High-surprisal & right-boundary local dictionary-word + non-word char repairs
            const int patch_cap = static_cast<int>(prop_texts.size()) + max_patches;
            std::vector<float> lm_slot;
            estimateCharLmSlots(cur_cps, lm_slot);
            std::vector<float> susp(static_cast<size_t>(T), 0.0f);
            float max_susp = 0.0f;
            for (int s = 0; s < T; ++s) {
              float sv = std::max(-slot_nn[static_cast<size_t>(s)], -lm_slot[static_cast<size_t>(s)] * 0.85f);
              if (s + 1 < T) {
                const float nxt_s = std::max(-slot_nn[static_cast<size_t>(s + 1)],
                                             -lm_slot[static_cast<size_t>(s + 1)] * 0.85f);
                sv += 0.75f * std::max(0.0f, nxt_s - 2.2f);
              }
              if (round_idx == 0 && static_cast<int>(alt_cps.size()) == T &&
                  cur_cps[static_cast<size_t>(s)] != alt_cps[static_cast<size_t>(s)]) {
                sv += 1.5f;
              }
              if (round_idx == 0 && s == 0 && req.preceding_context.empty()) sv += 2.6f;
              susp[static_cast<size_t>(s)] = sv;
              if (sv > max_susp) max_susp = sv;
            }

            // Mark slots covered by attested >=2-char dictionary words in `cur_cps`
            std::vector<bool> covered_by_word(static_cast<size_t>(T), false);
            auto isCurrentSpanWord = [&](int st, int en) -> bool {
              const int len = en - st;
              if (len < 2) return false;
              for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(st)]) {
                if (we.end_slot != en || static_cast<int>(we.codepoints.size()) != len) continue;
                if (we.word_log_freq < -10.8f && (we.entry_flags & kEntryIsHotword) == 0) continue;
                bool ok = true;
                for (int k = 0; k < len; ++k) {
                  if (cur_cps[static_cast<size_t>(st + k)] != we.codepoints[static_cast<size_t>(k)]) {
                    ok = false;
                    break;
                  }
                }
                if (ok) return true;
              }
              return false;
            };
            for (int st = 0; st < T; ++st) {
              for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(st)]) {
                const int wlen = we.end_slot - we.start_slot;
                if (wlen < 2 || we.end_slot > T || static_cast<int>(we.codepoints.size()) != wlen) continue;
                if (we.word_log_freq < -10.8f && (we.entry_flags & kEntryIsHotword) == 0) continue;
                bool ok = true;
                for (int k = 0; k < wlen; ++k) {
                  if (cur_cps[static_cast<size_t>(st + k)] != we.codepoints[static_cast<size_t>(k)]) {
                    ok = false;
                    break;
                  }
                }
                if (ok) {
                  for (int k = st; k < we.end_slot; ++k) covered_by_word[static_cast<size_t>(k)] = true;
                }
              }
            }

            auto boundaryLmDelta = [&](int st, int en, const std::vector<uint32_t>& repl) -> float {
              float delta = 0.0f;
              if (st > 0 && cur_cps[static_cast<size_t>(st - 1)] <= 0xFFFFu &&
                  cur_cps[static_cast<size_t>(st)] <= 0xFFFFu && repl[0] <= 0xFFFFu) {
                const uint16_t lp = static_cast<uint16_t>(cur_cps[static_cast<size_t>(st - 1)]);
                const uint16_t lpp = (st >= 2 && cur_cps[static_cast<size_t>(st - 2)] <= 0xFFFFu)
                                         ? static_cast<uint16_t>(cur_cps[static_cast<size_t>(st - 2)])
                                         : 0;
                const int old_c = lexicon.CharLmStepCost(lpp, lp, static_cast<uint16_t>(cur_cps[static_cast<size_t>(st)]));
                const int new_c = lexicon.CharLmStepCost(lpp, lp, static_cast<uint16_t>(repl[0]));
                delta += static_cast<float>(old_c - new_c) / 6.0f;
              }
              if (en < T && cur_cps[static_cast<size_t>(en)] <= 0xFFFFu &&
                  cur_cps[static_cast<size_t>(en - 1)] <= 0xFFFFu && repl.back() <= 0xFFFFu) {
                const uint16_t rc = static_cast<uint16_t>(cur_cps[static_cast<size_t>(en)]);
                const uint16_t old_p = static_cast<uint16_t>(cur_cps[static_cast<size_t>(en - 1)]);
                const uint16_t old_pp = (en >= 2 && cur_cps[static_cast<size_t>(en - 2)] <= 0xFFFFu)
                                            ? static_cast<uint16_t>(cur_cps[static_cast<size_t>(en - 2)])
                                            : 0;
                const uint16_t new_p = static_cast<uint16_t>(repl.back());
                const uint16_t new_pp = (repl.size() >= 2 && repl[repl.size() - 2] <= 0xFFFFu)
                                            ? static_cast<uint16_t>(repl[repl.size() - 2])
                                            : ((st > 0 && cur_cps[static_cast<size_t>(st - 1)] <= 0xFFFFu)
                                                   ? static_cast<uint16_t>(cur_cps[static_cast<size_t>(st - 1)])
                                                   : 0);
                const int old_c = lexicon.CharLmStepCost(old_pp, old_p, rc);
                const int new_c = lexicon.CharLmStepCost(new_pp, new_p, rc);
                // Emphasize right-boundary improvement since left-to-right beam is blind to right context
                delta += (static_cast<float>(old_c - new_c) / 6.0f) * 1.25f;
              }
              return std::max(-3.0f, std::min(7.5f, delta));
            };

            const float min_trigger = (round_idx == 0) ? 4.2f : 2.8f;
            const float min_span_susp = (round_idx == 0) ? 3.0f : 2.3f;
            if (max_susp >= min_trigger || !prop_texts.empty()) {
              struct PatchCand {
                int st = 0;
                int en = 0;
                float prio = -1e9f;
                std::vector<uint32_t> repl;
              };
              std::vector<PatchCand> patches;
              patches.reserve(96);

              // Sentence-initial char swap (unanchored s=0) + high-surprisal uncovered single-char swap (与->于, 显->线)
              for (int cs = 0; cs < T; ++cs) {
                const bool is_unanchored_head = (cs == 0 && req.preceding_context.empty());
                const bool is_uncovered_bad = (!covered_by_word[static_cast<size_t>(cs)] && susp[static_cast<size_t>(cs)] >= 4.2f);
                if (!is_unanchored_head && !is_uncovered_bad) continue;
                const auto& sc_c = lattice.slot_chars[static_cast<size_t>(cs)];
                const size_t lim = std::min<size_t>(is_unanchored_head ? 8u : 5u, sc_c.size());
                for (size_t ci = 0; ci < lim; ++ci) {
                  if (sc_c[ci].codepoint == cur_cps[static_cast<size_t>(cs)] || sc_c[ci].char_log_freq < -7.8f) continue;
                  std::vector<uint32_t> repl = {sc_c[ci].codepoint};
                  const float bdelta = boundaryLmDelta(cs, cs + 1, repl);
                  if (!is_unanchored_head && bdelta < 0.8f) continue;
                  PatchCand pc;
                  pc.st = cs;
                  pc.en = cs + 1;
                  pc.prio = susp[static_cast<size_t>(cs)] + (sc_c[ci].char_log_freq + 8.0f) * 0.45f +
                            bdelta * 0.85f + (is_unanchored_head ? 0.3f : -0.4f);
                  pc.repl = std::move(repl);
                  patches.push_back(std::move(pc));
                }
              }

              for (int st = 0; st < T; ++st) {
                const auto& we_list = lattice.word_edges_by_start[static_cast<size_t>(st)];
                int q2 = 0, q3 = 0, q4 = 0;
                for (const auto& we : we_list) {
                  const int wlen = we.end_slot - we.start_slot;
                  if (wlen < 2 || wlen > 4 || we.end_slot > T || static_cast<int>(we.codepoints.size()) != wlen) {
                    continue;
                  }
                  if (wlen == 2 && q2 >= 16) continue;
                  if (wlen == 3 && q3 >= 4) continue;
                  if (wlen == 4 && q4 >= 2) continue;
                  const bool is_hot = (we.entry_flags & kEntryIsHotword) != 0;
                  if (!is_hot && wlen == 2 && we.word_log_freq < -12.0f) continue;
                  if (!is_hot && wlen >= 3 && we.word_log_freq < -13.0f) continue;
                  bool same = true;
                  bool matches_alt = (static_cast<int>(alt_cps.size()) == T);
                  float span_susp = 0.0f;
                  for (int k = 0; k < wlen; ++k) {
                    if (cur_cps[static_cast<size_t>(st + k)] != we.codepoints[static_cast<size_t>(k)]) same = false;
                    if (matches_alt && alt_cps[static_cast<size_t>(st + k)] != we.codepoints[static_cast<size_t>(k)]) {
                      matches_alt = false;
                    }
                    span_susp = std::max(span_susp, susp[static_cast<size_t>(st + k)]);
                  }
                  if (same) continue;
                  const float bdelta = boundaryLmDelta(st, we.end_slot, we.codepoints);
                  const bool cur_is_word = isCurrentSpanWord(st, we.end_slot);
                  const float right_surp =
                      (we.end_slot < T) ? std::max(0.0f, -slot_nn[static_cast<size_t>(we.end_slot)] - 2.0f) : 0.0f;
                  if (span_susp < min_span_susp && right_surp < 2.0f && bdelta < 1.0f &&
                      cur_is_word && !matches_alt && !is_hot) {
                    continue;
                  }
                  PatchCand pc;
                  pc.st = st;
                  pc.en = we.end_slot;
                  // Only award `matches_alt` when replacing a non-word (e.g. `进会 -> 尽快`) so wrong
                  // Pass-1 words never crowd out true repairs on attested words (e.g. `回归` vs `好好`).
                  pc.prio = span_susp + right_surp * 0.55f + bdelta * 1.05f +
                            (we.word_log_freq + 10.5f) * 0.22f +
                            (we.word_log_freq >= -8.8f ? 0.45f : 0.0f) +
                            (!cur_is_word ? 2.10f : 0.0f) +
                            ((matches_alt && !cur_is_word) ? 2.40f : 0.0f) +
                            (wlen >= 3 ? 0.50f : 0.0f) + (is_hot ? 1.2f : 0.0f);
                  pc.repl = we.codepoints;
                  patches.push_back(std::move(pc));
                  if (wlen == 2) ++q2;
                  else if (wlen == 3) ++q3;
                  else ++q4;
                }
              }

              // Adjacent 2+2 word pair repair at top-2 non-overlapping high-surprisal word-aligned 4-slot windows
              // (recovers coupled drift like `以及数字` -> `预计持续` where neither 2-char patch alone wins)
              if (round_idx <= 1 && T >= 6) {
                struct Win4 {
                  int st = 0;
                  float sc = 0.0f;
                };
                std::vector<Win4> wins4;
                for (int st = 0; st + 4 <= T; ++st) {
                  // Require word-aligned boundary (both [st,st+2) and [st+2,st+4) have common 2-char words)
                  if (st > 0 && isCurrentSpanWord(st - 1, st + 1)) continue;
                  float s4 = susp[static_cast<size_t>(st)] + susp[static_cast<size_t>(st + 1)] +
                             susp[static_cast<size_t>(st + 2)] + susp[static_cast<size_t>(st + 3)];
                  if (st + 4 < T) {
                    s4 += std::max(0.0f, -slot_nn[static_cast<size_t>(st + 4)] - 2.0f);
                  }
                  if (s4 > 4.5f) wins4.push_back({st, s4});
                }
                std::sort(wins4.begin(), wins4.end(),
                          [](const Win4& a, const Win4& b) { return a.sc > b.sc; });
                int tried_w4 = 0;
                int prev_w4_st = -10;
                for (const auto& w4 : wins4) {
                  if (tried_w4 >= 2) break;
                  if (std::abs(w4.st - prev_w4_st) < 4) continue;
                  const int best_w4 = w4.st;
                  std::vector<const LatticeWordEdge*> w1s, w2s;
                  for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(best_w4)]) {
                    if (we.end_slot - we.start_slot == 2 && we.word_log_freq >= -9.5f &&
                        we.codepoints.size() == 2) {
                      w1s.push_back(&we);
                      if (w1s.size() >= 6) break;
                    }
                  }
                  for (const auto& we : lattice.word_edges_by_start[static_cast<size_t>(best_w4 + 2)]) {
                    if (we.end_slot - we.start_slot == 2 && we.word_log_freq >= -9.5f &&
                        we.codepoints.size() == 2) {
                      w2s.push_back(&we);
                      if (w2s.size() >= 6) break;
                    }
                  }
                  if (w1s.size() < 2 || w2s.size() < 2) continue;
                  struct Pair4 {
                    float sc = -1e9f;
                    std::vector<uint32_t> repl;
                  };
                  std::vector<Pair4> pairs;
                  for (const auto* a : w1s) {
                    const bool same_a = (a->codepoints[0] == cur_cps[static_cast<size_t>(best_w4)] &&
                                         a->codepoints[1] == cur_cps[static_cast<size_t>(best_w4 + 1)]);
                    for (const auto* b : w2s) {
                      const bool same_b = (b->codepoints[0] == cur_cps[static_cast<size_t>(best_w4 + 2)] &&
                                           b->codepoints[1] == cur_cps[static_cast<size_t>(best_w4 + 3)]);
                      if (same_a || same_b) continue;
                      std::vector<uint32_t> repl = {a->codepoints[0], a->codepoints[1],
                                                    b->codepoints[0], b->codepoints[1]};
                      float psc = boundaryLmDelta(best_w4, best_w4 + 4, repl);
                      if (repl[0] <= 0xFFFFu && repl[1] <= 0xFFFFu && repl[2] <= 0xFFFFu) {
                        const int mid_c = lexicon.CharLmStepCost(
                            static_cast<uint16_t>(repl[0]), static_cast<uint16_t>(repl[1]),
                            static_cast<uint16_t>(repl[2]));
                        const int mid_u = lexicon.CharLmUnigramCost(static_cast<uint16_t>(repl[2]));
                        psc += static_cast<float>(mid_u - mid_c) / 6.0f * 1.25f;
                      }
                      psc += (a->word_log_freq + b->word_log_freq + 18.0f) * 0.25f;
                      pairs.push_back({psc, std::move(repl)});
                    }
                  }
                  std::sort(pairs.begin(), pairs.end(),
                            [](const Pair4& x, const Pair4& y) { return x.sc > y.sc; });
                  if (!pairs.empty()) {
                    PatchCand pc;
                    pc.st = best_w4;
                    pc.en = best_w4 + 4;
                    pc.prio = (w4.sc * 0.35f) + pairs[0].sc + 2.5f;
                    pc.repl = std::move(pairs[0].repl);
                    patches.push_back(std::move(pc));
                    ++tried_w4;
                    prev_w4_st = best_w4;
                  }
                }
              }

              std::sort(patches.begin(), patches.end(), [](const PatchCand& a, const PatchCand& b) {
                return a.prio > b.prio;
              });
              // Diversity-first 2-pass selection: Pass 1 gives every distinct start slot `st` its
              // #1 patch so no noisy slot can starve other positions (`坚固->兼顾`, `全你->全部`, `进会->尽快`);
              // Pass 2 fills remaining budget with 2nd/3rd homophones at the hottest slots.
              std::vector<int> span_used(static_cast<size_t>(T), 0);
              for (int pass = 0; pass < 2; ++pass) {
                for (const auto& pc : patches) {
                  if (static_cast<int>(prop_texts.size()) >= patch_cap) break;
                  const int cap_here = (pass == 0) ? 1 : ((!isCurrentSpanWord(pc.st, pc.en)) ? 3 : 2);
                  if (span_used[static_cast<size_t>(pc.st)] >= cap_here) continue;
                  std::vector<uint32_t> patched = cur_cps;
                  for (int k = pc.st; k < pc.en; ++k) {
                    patched[static_cast<size_t>(k)] = pc.repl[static_cast<size_t>(k - pc.st)];
                  }
                  if (tryPush(patched, patch_cap, pc.st, pc.en)) {
                    ++span_used[static_cast<size_t>(pc.st)];
                  }
                }
              }
            }

            if (prop_texts.empty() || IsCancelled(gen)) return 0.0f;
            std::vector<float> r_nn;
            if (!ScoreCandidatesWithPrefixLocked(prop_texts, r_nn, gen)) return 0.0f;
            int best_pi = -1;
            const float prev_best = cur_best_score;
            struct GainItem {
              size_t idx = 0;
              float gain = 0.0f;
              int st = 0;
              int en = 0;
            };
            std::vector<GainItem> positive_gains;
            for (size_t i = 0; i < prop_texts.size(); ++i) {
              V2Candidate sc = buildExactPureCnCandidate(prop_texts[i], prop_cps[i], r_nn[i], 0, 0.0f, 0.0f);
              const float new_sc = sc.score;
              auto it = merged.find(sc.text);
              if (it == merged.end() || new_sc > it->second.score) {
                merged[sc.text] = std::move(sc);
              }
              if (new_sc > prev_best + 0.15f && prop_spans[i].second - prop_spans[i].first <= 4) {
                positive_gains.push_back({i, new_sc - prev_best, prop_spans[i].first, prop_spans[i].second});
              }
              if (new_sc > cur_best_score + 0.05f) {
                cur_best_score = new_sc;
                best_pi = static_cast<int>(i);
              }
            }
            // Synthesize greedy disjoint union when >= 2 independent local patches improved in the same round
            if (positive_gains.size() >= 2) {
              std::sort(positive_gains.begin(), positive_gains.end(),
                        [](const GainItem& a, const GainItem& b) { return a.gain > b.gain; });
              std::vector<uint32_t> u_cps = cur_cps;
              std::vector<bool> used_slot(static_cast<size_t>(T), false);
              int applied = 0;
              for (const auto& g : positive_gains) {
                bool overlap = false;
                for (int k = g.st; k < g.en; ++k) {
                  if (used_slot[static_cast<size_t>(k)]) {
                    overlap = true;
                    break;
                  }
                }
                if (overlap) continue;
                for (int k = g.st; k < g.en; ++k) {
                  u_cps[static_cast<size_t>(k)] = prop_cps[g.idx][static_cast<size_t>(k)];
                  used_slot[static_cast<size_t>(k)] = true;
                }
                ++applied;
              }
              if (applied >= 2) {
                pending_union_cps = std::move(u_cps);
              }
            }
            if (best_pi >= 0) {
              const auto& win_cps = prop_cps[static_cast<size_t>(best_pi)];
              int changed_cnt = 0;
              for (int s = 0; s < T; ++s) {
                if (win_cps[static_cast<size_t>(s)] != cur_cps[static_cast<size_t>(s)]) ++changed_cnt;
              }
              if (changed_cnt <= 4) {
                for (int s = 0; s < T; ++s) {
                  if (win_cps[static_cast<size_t>(s)] != cur_cps[static_cast<size_t>(s)]) {
                    slot_nn[static_cast<size_t>(s)] = -1.5f;
                  }
                }
              } else {
                // Multi-slot splice changed large regions (e.g. right_alt bringing `进会`):
                // refresh slot surprisal via CharLM and swap `alt_cps` back to `p1_cps` so
                // Round 1 still knows Pass-1 attested words (`尽快`) at newly spliced non-words!
                estimateCharLmSlots(win_cps, slot_nn);
                if (static_cast<int>(p1_cps.size()) == T && p1_cps != win_cps) {
                  alt_cps = p1_cps;
                }
              }
              cur_cps = win_cps;
              return cur_best_score - prev_best;
            }
            return 0.0f;
          };

          const float gain0 = runRepairRound(0, 4, 8);
          if (gain0 > 0.80f || !pending_union_cps.empty()) {
            runRepairRound(1, 0, 6);
            if (!pending_union_cps.empty()) {
              runRepairRound(2, 0, 0);
            }
          }
        }
      }
    }
  }

  if (beam_levels_[static_cast<size_t>(T - 1)].nodes.empty() && merged.empty()) {
    // Pure Chinese beam had zero valid syllable paths (e.g. invalid Xiaohe pairs inside an
    // even-length mixed/English stream) and neural rescue did not produce results: keep Pass-1.
    return lattice.pass1_candidates;
  }

  // Preserve pinned / mixed EN / odd-prefix / partial Pass-1 candidates seamlessly
  const bool multi_syl_locked = (lattice.locked_slots >= 2 && T >= 2 && !lattice.has_trailing_odd);
  if (multi_syl_locked) {
    // Multi-syllable Pinyin confirmed: front keeps ONLY high-frequency multi-char combinations
    // (top beam winner + high-frequency dictionary words, max 5..6), immediately followed by
    // slot-0 single characters ranked with exact prefix neural logits (0 extra Transformer steps).
    std::vector<V2Candidate> beam_multi;
    beam_multi.reserve(merged.size());
    for (auto& kv : merged) {
      // Carry forward word/user/hotword flags from Pass-1 if matched
      for (const auto& p1 : lattice.pass1_candidates) {
        if (p1.text == kv.second.text) {
          kv.second.flags |= p1.flags;
          if ((p1.flags & kCandFlagWord) != 0 && p1.word_log_prob > kv.second.word_log_prob) {
            kv.second.word_log_prob = p1.word_log_prob;
          }
          break;
        }
      }
      beam_multi.push_back(std::move(kv.second));
    }
    std::sort(beam_multi.begin(), beam_multi.end(), [](const V2Candidate& a, const V2Candidate& b) {
      if (a.score != b.score) return a.score > b.score;
      return a.text < b.text;
    });

    std::vector<V2Candidate> shaped;
    shaped.reserve(34);
    std::unordered_set<std::string> seen_out;
    const size_t front_cap = (T > lattice.locked_slots) ? 6u : 5u;
    float min_front_score = 0.0f;

    if (!beam_multi.empty()) {
      const float top_sc = beam_multi[0].score;
      seen_out.insert(beam_multi[0].text);
      min_front_score = top_sc;
      shaped.push_back(std::move(beam_multi[0]));
      for (size_t i = 1; i < beam_multi.size() && shaped.size() < front_cap; ++i) {
        const auto& c = beam_multi[i];
        const bool is_dict_word =
            (c.flags & (kCandFlagWord | kCandFlagUser | kCandFlagHotword | kCandFlagCacheBoost)) != 0;
        if (!is_dict_word) continue;
        if ((top_sc - c.score) > 5.0f) continue;
        if (seen_out.insert(c.text).second) {
          min_front_score = std::min(min_front_score, c.score);
          shaped.push_back(std::move(beam_multi[i]));
        }
      }
    }
    // Also retain high-frequency Pass-1 multi-char prefix/pinned words up to front_cap
    for (const auto& p1 : lattice.pass1_candidates) {
      if (shaped.size() >= front_cap) break;
      if (p1.consumed_keys <= 2 || (p1.flags & kCandFlagMixedEn) != 0) continue;
      if (seen_out.insert(p1.text).second) {
        V2Candidate c = p1;
        min_front_score = shaped.empty() ? c.score : (min_front_score - 0.1f);
        c.score = min_front_score;
        shaped.push_back(std::move(c));
      }
    }

    // Score slot-0 single chars with exact cached prefix neural hidden state + lexical + cache + pin
    if (!has_cached_prefix_logz_) {
      cached_prefix_logz_ = ComputeExactLogZLocked(cached_prefix_last_hidden_.data());
      has_cached_prefix_logz_ = true;
    }
    const float root_lz = cached_prefix_logz_;
    const auto& head_chars = lattice.slot_chars[0];
    const size_t max_singles = std::min<size_t>(28, head_chars.size());
    std::vector<V2Candidate> single_cands;
    single_cands.reserve(max_singles);
    for (size_t i = 0; i < max_singles; ++i) {
      const auto& ce = head_chars[i];
      auto tid_it = cp_to_id_.find(ce.codepoint);
      const int tid = (tid_it != cp_to_id_.end()) ? tid_it->second : cfg_.unk_id;
      const float nn_lp = (tid == cfg_.unk_id)
                              ? kUnkTokenPenalty
                              : (ComputeTokenLogitLocked(cached_prefix_last_hidden_.data(), tid) - root_lz);
      const float cb = session_cache.ScoreCharBoost(ce.codepoint, req.incognito);
      V2Candidate sc;
      sc.text = ce.utf8_char;
      sc.reading = ce.pinyin.empty() ? ce.exact_xiaohe : ce.pinyin;
      sc.word_log_prob = ce.char_log_freq;
      sc.neural_log_prob = nn_lp;
      sc.score = nn_lp * weights.w_nn +
                 ce.char_log_freq * (weights.w_lex * 0.45f) +
                 ce.polyphone_prior * weights.w_pr +
                 cb * (weights.w_cache * 0.45f) +
                 (ce.pinned ? 18.0f * weights.w_user : 0.0f);
      sc.flags = kCandFlagChar | (ce.is_fuzzy ? kCandFlagFuzzy : 0) | (cb > 0.0f ? kCandFlagCacheBoost : 0);
      sc.consumed_keys = 2;
      single_cands.push_back(std::move(sc));
    }
    std::sort(single_cands.begin(), single_cands.end(), [](const V2Candidate& a, const V2Candidate& b) {
      if (a.score != b.score) return a.score > b.score;
      return a.text < b.text;
    });
    const float single_anchor = shaped.empty() ? 0.0f : (min_front_score - 0.5f);
    for (size_t i = 0; i < single_cands.size(); ++i) {
      if (seen_out.insert(single_cands[i].text).second) {
        single_cands[i].score = single_anchor - static_cast<float>(i) * 0.05f;
        shaped.push_back(std::move(single_cands[i]));
      }
    }
    const int limit = std::max(1, std::min(128, req.max_candidates));
    if (static_cast<int>(shaped.size()) > limit) shaped.resize(static_cast<size_t>(limit));
    return shaped;
  }

  for (const auto& p1 : lattice.pass1_candidates) {
    auto it = merged.find(p1.text);
    if (it == merged.end()) {
      V2Candidate c = p1;
      if ((c.flags & kCandFlagUser) != 0 && c.score > 50.0f) {
        merged[c.text] = std::move(c);
      } else if ((c.flags & kCandFlagMixedEn) != 0 && c.consumed_keys == T * 2 && T >= 2 &&
                 !hasHanziAndAscii(c.text)) {
        // Exact-length English / Mixed-EN candidate arbitration against Chinese neural beam:
        // Compare against per-syllable natural log-prob equivalence instead of blinding with -T*8.0,
        // so valid English words (keyboard/Citywalk/GitHub/TypeNeo) beat low-confidence CN gibberish
        // without hijacking genuine 2-syllable Chinese words.
        const bool is_user_en = (c.flags & kCandFlagUser) != 0;
        const bool is_lower_en = !req.raw_code.empty() &&
                                 std::all_of(req.raw_code.begin(), req.raw_code.end(),
                                             [](char ch) { return ch >= 'a' && ch <= 'z'; });
        const float per_syl_anchor =
            (T >= 3 || is_user_en || is_lower_en || eff_domain == kDomainTechCode) ? -5.35f : -7.35f;
        const float f_nn = per_syl_anchor * static_cast<float>(T);
        const float f_lex = (c.word_log_prob + 10.0f) * 0.65f + (is_lower_en ? 1.2f : 0.0f);
        const float f_cache = session_cache.ScoreTextBoost(c.text, req.incognito);
        const float f_user = is_user_en ? 4.5f : 0.0f;
        const float f_dom = UnifiedFlypy14Lattice::ComputeDomainBonus(kEntryIsEn, c.flags, eff_domain);
        c.features[0] = 0.0f;
        c.features[1] = f_nn;
        c.features[2] = f_lex;
        c.features[3] = 0.0f;
        c.features[4] = f_cache;
        c.features[5] = f_user;
        c.features[6] = f_dom;
        c.score = f_nn * weights.w_nn + f_lex * weights.w_lex + f_cache * weights.w_cache +
                  f_user * weights.w_user + f_dom * weights.w_dom;
        merged[c.text] = std::move(c);
      } else {
        c.score -= static_cast<float>(T) * 8.0f;
        merged[c.text] = std::move(c);
      }
    } else {
      it->second.flags |= p1.flags;
      if ((p1.flags & kCandFlagUser) != 0 && p1.score > 50.0f) {
        it->second.score = std::max(it->second.score, p1.score);
      }
    }
  }

  std::vector<V2Candidate> out;
  out.reserve(merged.size());
  for (auto& kv : merged) {
    const float undo_pen = session_cache.ScoreUndoPenalty(kv.second.text, req.incognito);
    if (undo_pen < 0.0f) kv.second.score += undo_pen;
    out.push_back(std::move(kv.second));
  }
  std::sort(out.begin(), out.end(), [](const V2Candidate& a, const V2Candidate& b) {
    if (a.score != b.score) return a.score > b.score;
    if (a.consumed_keys != b.consumed_keys) return a.consumed_keys > b.consumed_keys;
    return a.text < b.text;
  });
  const int limit = std::max(1, std::min(128, req.max_candidates));
  if (static_cast<int>(out.size()) > limit) out.resize(static_cast<size_t>(limit));
  return out;
}

// ============================================================================
// PredictNextPhrases: 2..4-char Lexicon-Constrained Neural Continuation
// ============================================================================
std::vector<V2Candidate> NeuralCoreV2::PredictNextPhrases(
    const LayeredDatLexicon& lexicon,
    const SessionCacheLM& session_cache,
    const std::string& preceding_context,
    int max_results,
    bool incognito) {
  std::vector<V2Candidate> out;
  if (preceding_context.empty() || max_results <= 0) return out;
  const int limit = std::min(20, max_results);

  std::vector<uint32_t> ctx_cps;
  DecodeUtf8Codepoints(preceding_context, ctx_cps);
  uint16_t prev1 = 0;
  uint16_t prev0 = 0;
  for (size_t i = ctx_cps.size(); i > 0; --i) {
    const uint32_t cp = ctx_cps[i - 1];
    if (cp >= 0x4E00u && cp <= 0x9FFFu) {
      if (prev1 == 0) prev1 = static_cast<uint16_t>(cp);
      else { prev0 = static_cast<uint16_t>(cp); break; }
    } else if (prev1 != 0) {
      break;
    }
  }

  // Fallback path when no neural model is loaded: 2..3-char beam over CHAR_LM followups
  if (!IsLoaded()) {
    if (prev1 == 0) return out;
    std::vector<CharFollowupHit> f1;
    lexicon.CharLmTopFollowups(prev0, prev1, 10, f1);
    struct Cand {
      std::string text;
      float score;
    };
    std::vector<Cand> cands;
    for (const auto& h1 : f1) {
      std::string s1;
      AppendUtf8(h1.codepoint, s1);
      const float sc1 = -static_cast<float>(h1.cost_q6) / 6.0f +
                        session_cache.ScoreCharBoost(h1.codepoint, incognito) * 0.5f;
      // Extend to 2-char phrase
      std::vector<CharFollowupHit> f2;
      lexicon.CharLmTopFollowups(prev1, h1.codepoint, 4, f2);
      for (const auto& h2 : f2) {
        std::string s2 = s1;
        AppendUtf8(h2.codepoint, s2);
        if (lexicon.IsWordSuppressed("", s2, incognito)) continue;
        const float sc2 = sc1 - static_cast<float>(h2.cost_q6) / 6.0f +
                          session_cache.ScoreTextBoost(s2, incognito) * 0.6f;
        cands.push_back({s2, sc2});
        // Extend top branch to 3-char phrase
        std::vector<CharFollowupHit> f3;
        lexicon.CharLmTopFollowups(h1.codepoint, h2.codepoint, 2, f3);
        for (const auto& h3 : f3) {
          if (h3.cost_q6 > 24) continue;
          std::string s3 = s2;
          AppendUtf8(h3.codepoint, s3);
          if (lexicon.IsWordSuppressed("", s3, incognito)) continue;
          const float sc3 = sc2 - static_cast<float>(h3.cost_q6) / 6.0f + 0.8f;
          cands.push_back({s3, sc3});
        }
      }
      if (cands.size() < static_cast<size_t>(limit)) {
        cands.push_back({s1, sc1 - 2.5f});
      }
    }
    std::sort(cands.begin(), cands.end(), [](const Cand& a, const Cand& b) {
      return a.score > b.score;
    });
    std::unordered_set<std::string> seen;
    for (const auto& c : cands) {
      if (static_cast<int>(out.size()) >= limit) break;
      if (!seen.insert(c.text).second) continue;
      V2Candidate vc;
      vc.text = c.text;
      vc.score = c.score;
      vc.word_log_prob = c.score;
      vc.flags = kCandFlagWord;
      vc.consumed_keys = 0;
      out.push_back(std::move(vc));
    }
    return out;
  }

  // Neural path: 2..4-char lexicon-constrained continuation beam
  const uint64_t gen = cancel_gen_.load(std::memory_order_acquire);
  std::lock_guard<std::mutex> lk(mutex_);
  if (!loaded_.load(std::memory_order_acquire)) return out;

  std::vector<int> ctx_tokens;
  BuildContextTokensLocked(preceding_context, "", ctx_tokens);
  KvState base_kv;
  std::vector<float> h0;
  if (!EnsureContextKvLocked(ctx_tokens, base_kv, h0, gen)) return out;

  // Step 1: get top-K Hanzi next tokens from full vocab logits
  std::vector<float> logits(static_cast<size_t>(cfg_.vocab_size));
  ComputeAllVocabLogitsLocked(h0.data(), logits.data());
  const float lz0 = logSumExpF32(logits.data(), cfg_.vocab_size);

  auto isValidNextTok = [&](int id, uint32_t& out_cp) -> bool {
    if (id < 0 || id >= cfg_.vocab_size) return false;
    if (id == cfg_.bos_id || id == cfg_.unk_id || id == 0 ||
        id == cfg_.fim_pre_id || id == cfg_.fim_suf_id || id == cfg_.fim_mid_id) {
      return false;
    }
    const std::string& t = id_to_token_[static_cast<size_t>(id)];
    if (t.empty() || (t.size() >= 3 && t.front() == '<' && t.back() == '>')) return false;
    uint32_t cp = 0;
    if (decodeSingleUtf8Codepoint(t, &cp)) {
      if (cp >= 0x4E00u && cp <= 0x9FFFu) {
        out_cp = cp;
        return true;
      }
      return false;
    }
    return false;
  };

  struct PredNode {
    int tid = 0;
    uint32_t cp = 0;
    float lp = 0.0f;
    std::string text;
    KvState kv;
    std::vector<float> h;
  };

  std::vector<std::pair<float, int>> top1;
  top1.reserve(static_cast<size_t>(cfg_.vocab_size));
  for (int id = 0; id < cfg_.vocab_size; ++id) {
    uint32_t cp = 0;
    if (!isValidNextTok(id, cp)) continue;
    float sc = logits[static_cast<size_t>(id)] - lz0;
    if (prev1 != 0 && cp <= 0xFFFFu) {
      const int c_lm = lexicon.CharLmStepCost(prev0, prev1, static_cast<uint16_t>(cp));
      sc += -0.15f * static_cast<float>(c_lm) / 6.0f;
    }
    top1.push_back({sc, id});
  }
  const size_t k1 = std::min<size_t>(8, top1.size());
  if (k1 == 0) return out;
  std::partial_sort(top1.begin(), top1.begin() + static_cast<ptrdiff_t>(k1), top1.end(),
                    [](const auto& a, const auto& b) { return a.first > b.first; });

  std::vector<PredNode> beam;
  beam.reserve(k1);
  for (size_t i = 0; i < k1; ++i) {
    PredNode n;
    n.tid = top1[i].second;
    decodeSingleUtf8Codepoint(id_to_token_[static_cast<size_t>(n.tid)], &n.cp);
    n.lp = logits[static_cast<size_t>(n.tid)] - lz0;
    n.text = id_to_token_[static_cast<size_t>(n.tid)];
    n.kv = base_kv;
    n.h.resize(static_cast<size_t>(cfg_.n_embd));
    beam.push_back(std::move(n));
  }

  std::vector<V2Candidate> completed;
  // Advance steps 1 -> 2 -> 3 (emitting 2..4-char continuations)
  for (int depth = 1; depth <= 3; ++depth) {
    if (IsCancelled(gen) || beam.empty()) break;

    for (size_t i = 0; i < beam.size(); i += 4) {
      const int bsz = static_cast<int>(std::min<size_t>(4, beam.size() - i));
      int tids[4] = {};
      KvState* kv_ptrs[4] = {};
      float* h_ptrs[4] = {};
      for (int b = 0; b < bsz; ++b) {
        tids[b] = beam[i + static_cast<size_t>(b)].tid;
        kv_ptrs[b] = &beam[i + static_cast<size_t>(b)].kv;
        h_ptrs[b] = beam[i + static_cast<size_t>(b)].h.data();
      }
      if (!ForwardStepBatchLocked(tids, kv_ptrs, h_ptrs, bsz, gen)) return out;
    }

    std::vector<PredNode> next_beam;
    for (const auto& p : beam) {
      ComputeAllVocabLogitsLocked(p.h.data(), logits.data());
      const float lz = logSumExpF32(logits.data(), cfg_.vocab_size);

      // Find top-3 Hanzi continuations constrained by CHAR_LM plausibility
      std::vector<std::pair<float, int>> cands;
      for (int id = 0; id < cfg_.vocab_size; ++id) {
        uint32_t cp = 0;
        if (!isValidNextTok(id, cp)) continue;
        const float step_lp = logits[static_cast<size_t>(id)] - lz;
        float lm_pen = 0.0f;
        if (p.cp <= 0xFFFFu && cp <= 0xFFFFu) {
          const int c_lm = lexicon.CharLmStepCost(0, static_cast<uint16_t>(p.cp), static_cast<uint16_t>(cp));
          lm_pen = -0.18f * static_cast<float>(c_lm) / 6.0f;
        }
        cands.push_back({step_lp + lm_pen, id});
      }
      const size_t take = std::min<size_t>(3, cands.size());
      if (take == 0) continue;
      std::partial_sort(cands.begin(), cands.begin() + static_cast<ptrdiff_t>(take), cands.end(),
                        [](const auto& a, const auto& b) { return a.first > b.first; });
      for (size_t j = 0; j < take; ++j) {
        const int nid = cands[j].second;
        const std::string txt = p.text + id_to_token_[static_cast<size_t>(nid)];
        if (lexicon.IsWordSuppressed("", txt, incognito)) continue;
        const float step_lp = logits[static_cast<size_t>(nid)] - lz;
        const float total_lp = p.lp + step_lp;
        const float len_norm = total_lp / std::pow(static_cast<float>(depth + 1), 0.72f);
        const float cb = session_cache.ScoreTextBoost(txt, incognito);

        V2Candidate vc;
        vc.text = txt;
        vc.score = len_norm + cb * 0.65f;
        vc.neural_log_prob = total_lp;
        vc.flags = kCandFlagWord | (cb > 0.0f ? kCandFlagCacheBoost : 0);
        vc.consumed_keys = 0;
        completed.push_back(std::move(vc));

        if (depth < 3) {
          PredNode nn;
          nn.tid = nid;
          decodeSingleUtf8Codepoint(id_to_token_[static_cast<size_t>(nid)], &nn.cp);
          nn.lp = total_lp;
          nn.text = txt;
          nn.kv = p.kv;
          nn.h.resize(static_cast<size_t>(cfg_.n_embd));
          next_beam.push_back(std::move(nn));
        }
      }
    }

    std::sort(next_beam.begin(), next_beam.end(), [](const PredNode& a, const PredNode& b) {
      return a.lp > b.lp;
    });
    if (next_beam.size() > 6) next_beam.resize(6);
    beam = std::move(next_beam);
  }

  std::sort(completed.begin(), completed.end(), [](const V2Candidate& a, const V2Candidate& b) {
    return a.score > b.score;
  });
  std::unordered_set<std::string> seen;
  for (auto& c : completed) {
    if (static_cast<int>(out.size()) >= limit) break;
    if (!seen.insert(c.text).second) continue;
    out.push_back(std::move(c));
  }
  return out;
}

}  // namespace typeneo::v2
