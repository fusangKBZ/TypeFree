// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "neural_reranker.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <limits>
#include <map>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace typeneo {

namespace {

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
// UTF-8 decoding & encoding utilities
// ============================================================================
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
  size_t len = s.size();
  uint32_t cp = 0;
  size_t consumed = 0;
  if (p[0] < 0x80u) {
    cp = p[0];
    consumed = 1;
  } else if ((p[0] & 0xE0u) == 0xC0u && len >= 2) {
    cp = ((p[0] & 0x1Fu) << 6) | (p[1] & 0x3Fu);
    consumed = 2;
  } else if ((p[0] & 0xF0u) == 0xE0u && len >= 3) {
    cp = ((p[0] & 0x0Fu) << 12) | ((p[1] & 0x3Fu) << 6) | (p[2] & 0x3Fu);
    consumed = 3;
  } else if ((p[0] & 0xF8u) == 0xF0u && len >= 4) {
    cp = ((p[0] & 0x07u) << 18) | ((p[1] & 0x3Fu) << 12) |
         ((p[2] & 0x3Fu) << 6) | (p[3] & 0x3Fu);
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
// Fast SIMD / multi-accumulator dot product kernels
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

inline void layerNorm(const float* x, const float* w, const float* b, float* out, int n) {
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

NeuralReranker::~NeuralReranker() {
  Unload();
}

bool NeuralReranker::IsLoaded() const {
  std::lock_guard<std::mutex> lock(mutex_);
  return loaded_;
}

void NeuralReranker::Unload() {
  std::lock_guard<std::mutex> lock(mutex_);
  UnloadLocked();
}

void NeuralReranker::UnloadLocked() {
  loaded_ = false;
  loaded_path_.clear();
  cp_to_id_.clear();
  id_to_utf8_.clear();
  blocks_.clear();
  k_cache_.clear();
  v_cache_.clear();
  cached_prefix_ids_.clear();
  cached_prefix_hidden_.clear();
  cached_prefix_log_z_valid_ = false;
  cached_prefix_log_z_ = 0.0f;
  active_cand_ids_.clear();
  cand_step_hidden_.clear();
  cand_step_log_z_.clear();
  cand_step_log_z_valid_.clear();
  beam_cache_prefix_ids_.clear();
  beam_levels_.clear();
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
  fallback_buf_.clear();
  fallback_buf_.shrink_to_fit();
}

bool NeuralReranker::Load(const std::string& file_path, std::string* error_out) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (loaded_ && loaded_path_ == file_path) {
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
  cfg_.gelu_tanh = readBool("gelu_tanh", false);
  cfg_.self_normalized = readBool("self_normalized", false);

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
  active_cand_ids_.clear();
  cand_step_hidden_.clear();

  scratch_x_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_y_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_qkv_.assign(static_cast<size_t>(cfg_.n_embd * 3), 0.0f);
  scratch_attn_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  scratch_att_scores_.assign(static_cast<size_t>(cfg_.context), 0.0f);
  scratch_ffn_.assign(static_cast<size_t>(ffn_dim_), 0.0f);
  scratch_tok_row_.assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
  for (int b = 0; b < 4; ++b) {
    batch_x_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_y_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_qkv_[b].assign(static_cast<size_t>(cfg_.n_embd * 3), 0.0f);
    batch_attn_[b].assign(static_cast<size_t>(cfg_.n_embd), 0.0f);
    batch_ffn_[b].assign(static_cast<size_t>(ffn_dim_), 0.0f);
  }

  loaded_path_ = file_path;
  loaded_ = true;
  return true;
}

void NeuralReranker::EncodeUtf8ToIds(const std::string& text, std::vector<int32_t>& out_ids) const {
  out_ids.clear();
  const auto* p = reinterpret_cast<const uint8_t*>(text.data());
  size_t len = text.size();
  size_t i = 0;
  while (i < len) {
    uint32_t cp = 0;
    if (p[i] < 0x80u) {
      cp = p[i];
      i += 1;
    } else if ((p[i] & 0xE0u) == 0xC0u && i + 1 < len) {
      cp = ((p[i] & 0x1Fu) << 6) | (p[i + 1] & 0x3Fu);
      i += 2;
    } else if ((p[i] & 0xF0u) == 0xE0u && i + 2 < len) {
      cp = ((p[i] & 0x0Fu) << 12) | ((p[i + 1] & 0x3Fu) << 6) | (p[i + 2] & 0x3Fu);
      i += 3;
    } else if ((p[i] & 0xF8u) == 0xF0u && i + 3 < len) {
      cp = ((p[i] & 0x07u) << 18) | ((p[i + 1] & 0x3Fu) << 12) |
           ((p[i + 2] & 0x3Fu) << 6) | (p[i + 3] & 0x3Fu);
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
  int32_t safe_id = (token_id >= 0 && token_id < cfg_.vocab) ? token_id : unk_id_;
  const size_t embd = static_cast<size_t>(cfg_.n_embd);
  if (tok_w_.dtype == TensorDType::kI8) {
    const int8_t* row = reinterpret_cast<const int8_t*>(tok_w_.data) + static_cast<size_t>(safe_id) * embd;
    float sc = tok_scale_[safe_id];
    for (size_t i = 0; i < embd; ++i) {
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

void NeuralReranker::ApplyLinear(const LinearLayer& layer, const float* input, float* output) const {
  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  if (layer.weight.dtype == TensorDType::kI8) {
    const int8_t* w_base = reinterpret_cast<const int8_t*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float val = dotI8F32(w_base + r * cols, input, cols) * layer.scale[r];
      if (layer.bias) val += layer.bias[r];
      output[r] = val;
    }
  } else if (layer.weight.dtype == TensorDType::kF16) {
    const uint16_t* w_base = reinterpret_cast<const uint16_t*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float val = dotF16F32(w_base + r * cols, input, cols);
      if (layer.bias) val += layer.bias[r];
      output[r] = val;
    }
  } else {
    const float* w_base = reinterpret_cast<const float*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float val = dotF32(w_base + r * cols, input, cols);
      if (layer.bias) val += layer.bias[r];
      output[r] = val;
    }
  }
}

void NeuralReranker::ApplyLinearBatch(
    const LinearLayer& layer,
    const float* const* inputs,
    float* const* outputs,
    int batch) const {
  if (batch != 4) {
    for (int b = 0; b < batch; ++b) {
      ApplyLinear(layer, inputs[b], outputs[b]);
    }
    return;
  }
  const size_t rows = layer.weight.rows;
  const size_t cols = layer.weight.cols;
  const float* x0 = inputs[0];
  const float* x1 = inputs[1];
  const float* x2 = inputs[2];
  const float* x3 = inputs[3];
  float* y0 = outputs[0];
  float* y1 = outputs[1];
  float* y2 = outputs[2];
  float* y3 = outputs[3];
  if (layer.weight.dtype == TensorDType::kI8) {
    const int8_t* w_base = reinterpret_cast<const int8_t*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
      dotI8F32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
      const float sc = layer.scale[r];
      const float bias = layer.bias ? layer.bias[r] : 0.0f;
      y0[r] = v0 * sc + bias;
      y1[r] = v1 * sc + bias;
      y2[r] = v2 * sc + bias;
      y3[r] = v3 * sc + bias;
    }
  } else if (layer.weight.dtype == TensorDType::kF16) {
    const uint16_t* w_base = reinterpret_cast<const uint16_t*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
      dotF16F32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
      const float bias = layer.bias ? layer.bias[r] : 0.0f;
      y0[r] = v0 + bias;
      y1[r] = v1 + bias;
      y2[r] = v2 + bias;
      y3[r] = v3 + bias;
    }
  } else {
    const float* w_base = reinterpret_cast<const float*>(layer.weight.data);
    for (size_t r = 0; r < rows; ++r) {
      float v0 = 0.0f, v1 = 0.0f, v2 = 0.0f, v3 = 0.0f;
      dotF32x4(w_base + r * cols, x0, x1, x2, x3, cols, v0, v1, v2, v3);
      const float bias = layer.bias ? layer.bias[r] : 0.0f;
      y0[r] = v0 + bias;
      y1[r] = v1 + bias;
      y2[r] = v2 + bias;
      y3[r] = v3 + bias;
    }
  }
}

void NeuralReranker::StepTokenLocked(int32_t token_id, int pos, float* out_ln_f_hidden) {
  const int embd = cfg_.n_embd;
  DequantTokenRow(token_id, scratch_x_.data());

  // Add positional embedding pos_w_[pos]
  if (pos_w_.dtype == TensorDType::kF32) {
    const float* p_row = reinterpret_cast<const float*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    for (int i = 0; i < embd; ++i) scratch_x_[i] += p_row[i];
  } else if (pos_w_.dtype == TensorDType::kF16) {
    const uint16_t* p_row = reinterpret_cast<const uint16_t*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    for (int i = 0; i < embd; ++i) scratch_x_[i] += fp16ToFp32(p_row[i]);
  }

  const float attn_scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));
  const int seq_len = pos + 1;

  for (int l = 0; l < cfg_.n_layer; ++l) {
    const auto& blk = blocks_[static_cast<size_t>(l)];

    // 1. Pre-LN + QKV projection
    layerNorm(scratch_x_.data(), blk.ln1_w, blk.ln1_b, scratch_y_.data(), embd);
    ApplyLinear(blk.qkv, scratch_y_.data(), scratch_qkv_.data());

    const float* q_all = scratch_qkv_.data();
    const float* k_cur = scratch_qkv_.data() + embd;
    const float* v_cur = scratch_qkv_.data() + embd * 2;

    float* k_layer = k_cache_[static_cast<size_t>(l)].data();
    float* v_layer = v_cache_[static_cast<size_t>(l)].data();
    std::memcpy(k_layer + static_cast<size_t>(pos) * embd, k_cur, static_cast<size_t>(embd) * sizeof(float));
    std::memcpy(v_layer + static_cast<size_t>(pos) * embd, v_cur, static_cast<size_t>(embd) * sizeof(float));

    // 2. Causal Multi-Head Self-Attention
    for (int h = 0; h < cfg_.n_head; ++h) {
      const int h_off = h * head_dim_;
      const float* q_h = q_all + h_off;
      float max_score = -std::numeric_limits<float>::infinity();
      for (int t = 0; t < seq_len; ++t) {
        const float* k_t = k_layer + static_cast<size_t>(t) * embd + h_off;
        float s = dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
        scratch_att_scores_[static_cast<size_t>(t)] = s;
        if (s > max_score) max_score = s;
      }
      float sum_exp = 0.0f;
      for (int t = 0; t < seq_len; ++t) {
        float e = std::exp(scratch_att_scores_[static_cast<size_t>(t)] - max_score);
        scratch_att_scores_[static_cast<size_t>(t)] = e;
        sum_exp += e;
      }
      float inv_sum = 1.0f / sum_exp;
      float* out_h = scratch_attn_.data() + h_off;
      std::memset(out_h, 0, static_cast<size_t>(head_dim_) * sizeof(float));
      for (int t = 0; t < seq_len; ++t) {
        float w_t = scratch_att_scores_[static_cast<size_t>(t)] * inv_sum;
        const float* v_t = v_layer + static_cast<size_t>(t) * embd + h_off;
        for (int d = 0; d < head_dim_; ++d) {
          out_h[d] += w_t * v_t[d];
        }
      }
    }

    // 3. Attention output projection + residual
    ApplyLinear(blk.proj, scratch_attn_.data(), scratch_y_.data());
    for (int i = 0; i < embd; ++i) scratch_x_[i] += scratch_y_[i];

    // 4. Pre-LN + FFN (GELU) + residual
    layerNorm(scratch_x_.data(), blk.ln2_w, blk.ln2_b, scratch_y_.data(), embd);
    ApplyLinear(blk.fc, scratch_y_.data(), scratch_ffn_.data());
    for (int i = 0; i < ffn_dim_; ++i) {
      scratch_ffn_[static_cast<size_t>(i)] = geluScalar(scratch_ffn_[static_cast<size_t>(i)], cfg_.gelu_tanh);
    }
    ApplyLinear(blk.out, scratch_ffn_.data(), scratch_y_.data());
    for (int i = 0; i < embd; ++i) scratch_x_[i] += scratch_y_[i];
  }

  // Final LayerNorm (used directly for tied output dot product)
  layerNorm(scratch_x_.data(), ln_f_w_, ln_f_b_, out_ln_f_hidden, embd);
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
  double max_l = -std::numeric_limits<double>::infinity();
  double sum_e = 0.0;
  for (int v = 0; v < cfg_.vocab; ++v) {
    const double l = static_cast<double>(RawTokenLogitLocked(ln_f_hidden, v));
    if (l > max_l) {
      if (sum_e > 0.0) {
        sum_e *= std::exp(max_l - l);
      }
      max_l = l;
      sum_e += 1.0;
    } else {
      sum_e += std::exp(l - max_l);
    }
  }
  return static_cast<float>(max_l + std::log(sum_e));
}

void NeuralReranker::ComputeVocabLogZBatchPaddedLocked(
    const float* const* hiddens,
    int count,
    float* out_log_z) const {
  if (count <= 0) return;
  if (count == 1 || tok_w_.dtype != TensorDType::kI8) {
    for (int i = 0; i < count; ++i) {
      out_log_z[i] = ComputeVocabLogZLocked(hiddens[i]);
    }
    return;
  }

  const int8_t* w_base = reinterpret_cast<const int8_t*>(tok_w_.data);
  const size_t embd = static_cast<size_t>(cfg_.n_embd);
  for (int offset = 0; offset < count; offset += 4) {
    const int chunk = std::min(4, count - offset);
    if (chunk == 1) {
      out_log_z[offset] = ComputeVocabLogZLocked(hiddens[offset]);
      continue;
    }
    const float* x0 = hiddens[offset + 0];
    const float* x1 = hiddens[offset + 1];
    const float* x2 = (chunk >= 3) ? hiddens[offset + 2] : hiddens[offset + chunk - 1];
    const float* x3 = (chunk >= 4) ? hiddens[offset + 3] : hiddens[offset + chunk - 1];

    double max_l[4] = {
        -std::numeric_limits<double>::infinity(),
        -std::numeric_limits<double>::infinity(),
        -std::numeric_limits<double>::infinity(),
        -std::numeric_limits<double>::infinity()};
    double sum_e[4] = {0.0, 0.0, 0.0, 0.0};

    for (int v = 0; v < cfg_.vocab; ++v) {
      float d0 = 0.0f, d1 = 0.0f, d2 = 0.0f, d3 = 0.0f;
      dotI8F32x4(
          w_base + static_cast<size_t>(v) * embd, x0, x1, x2, x3, embd, d0, d1, d2, d3);
      const float sc = tok_scale_[v];
      const double ls[4] = {
          static_cast<double>(d0 * sc),
          static_cast<double>(d1 * sc),
          static_cast<double>(d2 * sc),
          static_cast<double>(d3 * sc)};
      for (int k = 0; k < chunk; ++k) {
        const double l = ls[k];
        if (l > max_l[k]) {
          if (sum_e[k] > 0.0) {
            sum_e[k] *= std::exp(max_l[k] - l);
          }
          max_l[k] = l;
          sum_e[k] += 1.0;
        } else {
          sum_e[k] += std::exp(l - max_l[k]);
        }
      }
    }

    for (int k = 0; k < chunk; ++k) {
      out_log_z[offset + k] = static_cast<float>(max_l[k] + std::log(sum_e[k]));
    }
  }
}

float NeuralReranker::ScoreTargetTokenLocked(const float* ln_f_hidden, int32_t target_id) {
  int32_t safe_id = (target_id >= 0 && target_id < cfg_.vocab) ? target_id : unk_id_;
  float raw_logit = RawTokenLogitLocked(ln_f_hidden, safe_id);
  if (cfg_.self_normalized) {
    // O(n_embd) single dot product shortcut for self-normalized models!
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

void NeuralReranker::EnsurePrefixCachedLocked(const std::vector<int32_t>& prefix_ids) {
  if (prefix_ids == cached_prefix_ids_ && !cached_prefix_ids_.empty()) {
    return;
  }
  // Prefix changed -> invalidate candidate suffix cache and recompute prefix KV-cache
  active_cand_ids_.clear();
  cand_step_log_z_valid_.clear();
  cached_prefix_log_z_valid_ = false;
  cached_prefix_log_z_ = 0.0f;
  beam_cache_prefix_ids_.clear();
  beam_levels_.clear();
  cached_prefix_ids_ = prefix_ids;
  for (size_t pos = 0; pos < prefix_ids.size(); ++pos) {
    StepTokenLocked(prefix_ids[pos], static_cast<int>(pos), cached_prefix_hidden_.data());
  }
}

void NeuralReranker::ClearBeamCache() {
  std::lock_guard<std::mutex> lock(mutex_);
  beam_cache_prefix_ids_.clear();
  beam_levels_.clear();
}

void NeuralReranker::StepBeamNodeLocked(int level_idx, int node_idx, int prefix_len) {
  BeamNode& node = beam_levels_[static_cast<size_t>(level_idx)].nodes[static_cast<size_t>(node_idx)];
  if (node.kv_computed) return;

  const int embd = cfg_.n_embd;
  const int pos = prefix_len + level_idx;
  const int seq_len = pos + 1;

  // Collect ancestor node pointers along the parent chain (level 0 .. level_idx - 1)
  std::vector<const BeamNode*> ancestors(static_cast<size_t>(level_idx), nullptr);
  int cur_parent = node.parent_idx;
  for (int lvl = level_idx - 1; lvl >= 0; --lvl) {
    ancestors[static_cast<size_t>(lvl)] =
        &beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(cur_parent)];
    cur_parent = ancestors[static_cast<size_t>(lvl)]->parent_idx;
  }

  DequantTokenRow(node.token_id, scratch_x_.data());
  if (pos_w_.dtype == TensorDType::kF32) {
    const float* p_row = reinterpret_cast<const float*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    for (int i = 0; i < embd; ++i) scratch_x_[i] += p_row[i];
  } else if (pos_w_.dtype == TensorDType::kF16) {
    const uint16_t* p_row = reinterpret_cast<const uint16_t*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
    for (int i = 0; i < embd; ++i) scratch_x_[i] += fp16ToFp32(p_row[i]);
  }

  node.k_step.resize(static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(embd));
  node.v_step.resize(static_cast<size_t>(cfg_.n_layer) * static_cast<size_t>(embd));
  node.hidden.resize(static_cast<size_t>(embd));

  const float attn_scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));

  for (int l = 0; l < cfg_.n_layer; ++l) {
    const auto& blk = blocks_[static_cast<size_t>(l)];
    const size_t layer_off = static_cast<size_t>(l) * static_cast<size_t>(embd);

    // 1. Pre-LN + QKV projection
    layerNorm(scratch_x_.data(), blk.ln1_w, blk.ln1_b, scratch_y_.data(), embd);
    ApplyLinear(blk.qkv, scratch_y_.data(), scratch_qkv_.data());

    const float* q_all = scratch_qkv_.data();
    const float* k_cur = scratch_qkv_.data() + embd;
    const float* v_cur = scratch_qkv_.data() + embd * 2;

    std::memcpy(node.k_step.data() + layer_off, k_cur, static_cast<size_t>(embd) * sizeof(float));
    std::memcpy(node.v_step.data() + layer_off, v_cur, static_cast<size_t>(embd) * sizeof(float));

    const float* k_prefix = k_cache_[static_cast<size_t>(l)].data();
    const float* v_prefix = v_cache_[static_cast<size_t>(l)].data();

    // 2. Causal Multi-Head Self-Attention reading prefix KV + ancestor beam KV + current KV
    for (int h = 0; h < cfg_.n_head; ++h) {
      const int h_off = h * head_dim_;
      const float* q_h = q_all + h_off;
      float max_score = -std::numeric_limits<float>::infinity();

      // (a) Prefix positions [0 .. prefix_len - 1]
      for (int t = 0; t < prefix_len; ++t) {
        const float* k_t = k_prefix + static_cast<size_t>(t) * embd + h_off;
        float s = dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
        scratch_att_scores_[static_cast<size_t>(t)] = s;
        if (s > max_score) max_score = s;
      }
      // (b) Ancestor beam positions [prefix_len .. prefix_len + level_idx - 1]
      for (int j = 0; j < level_idx; ++j) {
        const float* k_t = ancestors[static_cast<size_t>(j)]->k_step.data() + layer_off + h_off;
        float s = dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
        scratch_att_scores_[static_cast<size_t>(prefix_len + j)] = s;
        if (s > max_score) max_score = s;
      }
      // (c) Current position [prefix_len + level_idx]
      {
        float s = dotF32(q_h, k_cur + h_off, static_cast<size_t>(head_dim_)) * attn_scale;
        scratch_att_scores_[static_cast<size_t>(pos)] = s;
        if (s > max_score) max_score = s;
      }

      float sum_exp = 0.0f;
      for (int t = 0; t < seq_len; ++t) {
        float e = std::exp(scratch_att_scores_[static_cast<size_t>(t)] - max_score);
        scratch_att_scores_[static_cast<size_t>(t)] = e;
        sum_exp += e;
      }
      float inv_sum = 1.0f / sum_exp;
      float* out_h = scratch_attn_.data() + h_off;
      std::memset(out_h, 0, static_cast<size_t>(head_dim_) * sizeof(float));

      for (int t = 0; t < prefix_len; ++t) {
        float w_t = scratch_att_scores_[static_cast<size_t>(t)] * inv_sum;
        const float* v_t = v_prefix + static_cast<size_t>(t) * embd + h_off;
        for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
      }
      for (int j = 0; j < level_idx; ++j) {
        float w_t = scratch_att_scores_[static_cast<size_t>(prefix_len + j)] * inv_sum;
        const float* v_t = ancestors[static_cast<size_t>(j)]->v_step.data() + layer_off + h_off;
        for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
      }
      {
        float w_t = scratch_att_scores_[static_cast<size_t>(pos)] * inv_sum;
        const float* v_t = v_cur + h_off;
        for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
      }
    }

    // 3. Attention output projection + residual
    ApplyLinear(blk.proj, scratch_attn_.data(), scratch_y_.data());
    for (int i = 0; i < embd; ++i) scratch_x_[i] += scratch_y_[i];

    // 4. Pre-LN + FFN (GELU) + residual
    layerNorm(scratch_x_.data(), blk.ln2_w, blk.ln2_b, scratch_y_.data(), embd);
    ApplyLinear(blk.fc, scratch_y_.data(), scratch_ffn_.data());
    for (int i = 0; i < ffn_dim_; ++i) {
      scratch_ffn_[static_cast<size_t>(i)] = geluScalar(scratch_ffn_[static_cast<size_t>(i)], cfg_.gelu_tanh);
    }
    ApplyLinear(blk.out, scratch_ffn_.data(), scratch_y_.data());
    for (int i = 0; i < embd; ++i) scratch_x_[i] += scratch_y_[i];
  }

  layerNorm(scratch_x_.data(), ln_f_w_, ln_f_b_, node.hidden.data(), embd);
  node.kv_computed = true;
}

void NeuralReranker::StepBeamBatchLocked(
    int level_idx,
    const int* node_indices,
    int count,
    int prefix_len) {
  if (count <= 0) return;
  if (count == 1) {
    StepBeamNodeLocked(level_idx, node_indices[0], prefix_len);
    return;
  }
  const int embd = cfg_.n_embd;
  const int pos = prefix_len + level_idx;
  const int seq_len = pos + 1;
  auto& level_nodes = beam_levels_[static_cast<size_t>(level_idx)].nodes;

  std::vector<const BeamNode*> ancestors[4];
  for (int b = 0; b < count; ++b) {
    BeamNode& node = level_nodes[static_cast<size_t>(node_indices[b])];
    ancestors[b].assign(static_cast<size_t>(level_idx), nullptr);
    int cur_parent = node.parent_idx;
    for (int lvl = level_idx - 1; lvl >= 0; --lvl) {
      ancestors[b][static_cast<size_t>(lvl)] =
          &beam_levels_[static_cast<size_t>(lvl)].nodes[static_cast<size_t>(cur_parent)];
      cur_parent = ancestors[b][static_cast<size_t>(lvl)]->parent_idx;
    }
    DequantTokenRow(node.token_id, batch_x_[b].data());
    if (pos_w_.dtype == TensorDType::kF32) {
      const float* p_row = reinterpret_cast<const float*>(pos_w_.data) + static_cast<size_t>(pos) * embd;
      for (int i = 0; i < embd; ++i) batch_x_[b][i] += p_row[i];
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
    const auto& blk = blocks_[static_cast<size_t>(l)];
    const size_t layer_off = static_cast<size_t>(l) * static_cast<size_t>(embd);

    // 1. Pre-LN + batched QKV projection
    for (int b = 0; b < count; ++b) {
      layerNorm(batch_x_[b].data(), blk.ln1_w, blk.ln1_b, batch_y_[b].data(), embd);
    }
    ApplyLinearBatch(blk.qkv, y_ptrs, qkv_ptrs, count);

    const float* k_prefix = k_cache_[static_cast<size_t>(l)].data();
    const float* v_prefix = v_cache_[static_cast<size_t>(l)].data();

    // 2. Per-beam causal multi-head self-attention
    for (int b = 0; b < count; ++b) {
      BeamNode& node = level_nodes[static_cast<size_t>(node_indices[b])];
      const float* q_all = batch_qkv_[b].data();
      const float* k_cur = q_all + embd;
      const float* v_cur = q_all + embd * 2;
      std::memcpy(node.k_step.data() + layer_off, k_cur, static_cast<size_t>(embd) * sizeof(float));
      std::memcpy(node.v_step.data() + layer_off, v_cur, static_cast<size_t>(embd) * sizeof(float));

      for (int h = 0; h < cfg_.n_head; ++h) {
        const int h_off = h * head_dim_;
        const float* q_h = q_all + h_off;
        float max_score = -std::numeric_limits<float>::infinity();

        for (int t = 0; t < prefix_len; ++t) {
          const float* k_t = k_prefix + static_cast<size_t>(t) * embd + h_off;
          float s = dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
          scratch_att_scores_[static_cast<size_t>(t)] = s;
          if (s > max_score) max_score = s;
        }
        for (int j = 0; j < level_idx; ++j) {
          const float* k_t = ancestors[b][static_cast<size_t>(j)]->k_step.data() + layer_off + h_off;
          float s = dotF32(q_h, k_t, static_cast<size_t>(head_dim_)) * attn_scale;
          scratch_att_scores_[static_cast<size_t>(prefix_len + j)] = s;
          if (s > max_score) max_score = s;
        }
        {
          float s = dotF32(q_h, k_cur + h_off, static_cast<size_t>(head_dim_)) * attn_scale;
          scratch_att_scores_[static_cast<size_t>(pos)] = s;
          if (s > max_score) max_score = s;
        }

        float sum_exp = 0.0f;
        for (int t = 0; t < seq_len; ++t) {
          float e = std::exp(scratch_att_scores_[static_cast<size_t>(t)] - max_score);
          scratch_att_scores_[static_cast<size_t>(t)] = e;
          sum_exp += e;
        }
        float inv_sum = 1.0f / sum_exp;
        float* out_h = batch_attn_[b].data() + h_off;
        std::memset(out_h, 0, static_cast<size_t>(head_dim_) * sizeof(float));

        for (int t = 0; t < prefix_len; ++t) {
          float w_t = scratch_att_scores_[static_cast<size_t>(t)] * inv_sum;
          const float* v_t = v_prefix + static_cast<size_t>(t) * embd + h_off;
          for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
        }
        for (int j = 0; j < level_idx; ++j) {
          float w_t = scratch_att_scores_[static_cast<size_t>(prefix_len + j)] * inv_sum;
          const float* v_t = ancestors[b][static_cast<size_t>(j)]->v_step.data() + layer_off + h_off;
          for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
        }
        {
          float w_t = scratch_att_scores_[static_cast<size_t>(pos)] * inv_sum;
          const float* v_t = v_cur + h_off;
          for (int d = 0; d < head_dim_; ++d) out_h[d] += w_t * v_t[d];
        }
      }
    }

    // 3. Batched attention output projection + residual
    ApplyLinearBatch(blk.proj, attn_ptrs, y_out_ptrs, count);
    for (int b = 0; b < count; ++b) {
      for (int i = 0; i < embd; ++i) batch_x_[b][i] += batch_y_[b][i];
    }

    // 4. Pre-LN + batched FFN (GELU) + residual
    for (int b = 0; b < count; ++b) {
      layerNorm(batch_x_[b].data(), blk.ln2_w, blk.ln2_b, batch_y_[b].data(), embd);
    }
    ApplyLinearBatch(blk.fc, y_ptrs, ffn_out_ptrs, count);
    for (int b = 0; b < count; ++b) {
      for (int i = 0; i < ffn_dim_; ++i) {
        batch_ffn_[b][static_cast<size_t>(i)] =
            geluScalar(batch_ffn_[b][static_cast<size_t>(i)], cfg_.gelu_tanh);
      }
    }
    ApplyLinearBatch(blk.out, ffn_in_ptrs, y_out_ptrs, count);
    for (int b = 0; b < count; ++b) {
      for (int i = 0; i < embd; ++i) batch_x_[b][i] += batch_y_[b][i];
    }
  }

  for (int b = 0; b < count; ++b) {
    BeamNode& node = level_nodes[static_cast<size_t>(node_indices[b])];
    layerNorm(batch_x_[b].data(), ln_f_w_, ln_f_b_, node.hidden.data(), embd);
    node.kv_computed = true;
  }
}

void NeuralReranker::MaterializeBeamLevelLocked(int level_idx, int prefix_len) {
  auto& nodes = beam_levels_[static_cast<size_t>(level_idx)].nodes;
  int pending[4];
  int pending_count = 0;
  for (size_t i = 0; i < nodes.size(); ++i) {
    if (!nodes[i].kv_computed) {
      pending[pending_count++] = static_cast<int>(i);
      if (pending_count == 4) {
        StepBeamBatchLocked(level_idx, pending, 4, prefix_len);
        pending_count = 0;
      }
    }
  }
  if (pending_count > 0) {
    StepBeamBatchLocked(level_idx, pending, pending_count, prefix_len);
  }
}

std::vector<float> NeuralReranker::ScoreCandidatesTryLock(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz) {
  std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
  if (!lock.owns_lock() || !loaded_ || candidates.empty()) {
    return {};
  }
  return ScoreCandidatesLocked(preceding_context, candidates, exact_logz);
}

std::vector<float> NeuralReranker::ScoreCandidates(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!loaded_ || candidates.empty()) {
    return {};
  }
  return ScoreCandidatesLocked(preceding_context, candidates, exact_logz);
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
    const std::vector<std::string>* bridge_words) {
  std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
  if (!lock.owns_lock() || !loaded_ || slot_char_lists.empty()) {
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
      bridge_words);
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
    const std::vector<std::string>* bridge_words) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!loaded_ || slot_char_lists.empty()) {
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
      bridge_words);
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
    const std::vector<std::string>* bridge_words) {
  constexpr float kLocalWordBonus = 1.0f;
  constexpr int kMaxBridgeNodes = 4;

  const int safe_early = std::max(1, std::min(32, early_beam));
  const int safe_late = std::max(1, std::min(32, late_beam));
  const int safe_early_steps = std::max(0, std::min(32, early_steps));
  const int safe_top_k = std::max(1, std::min(32, top_k));

  std::vector<int32_t> prefix_ids = BuildPrefixIdsLocked(preceding_context);
  EnsurePrefixCachedLocked(prefix_ids);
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

  for (int s = cached_match; s < num_slots; ++s) {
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
      if (!cfg_.self_normalized) {
        if (!cached_prefix_log_z_valid_) {
          cached_prefix_log_z_ = ComputeVocabLogZLocked(h0);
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
      MaterializeBeamLevelLocked(s - 1, prefix_len);
      auto& prev_level = beam_levels_[static_cast<size_t>(s - 1)];
      auto& parents = prev_level.nodes;
      const size_t base_parent_count =
          (prev_level.base_node_count > 0 && prev_level.base_node_count <= parents.size())
              ? prev_level.base_node_count
              : parents.size();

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
        const float* ph = parents[p].hidden.data();
        const int32_t p_tid = parents[p].token_id;
        float log_z = 0.0f;
        if (!cfg_.self_normalized) {
          if (!parents[p].log_z_computed) {
            parents[p].cached_log_z = ComputeVocabLogZLocked(ph);
            parents[p].log_z_computed = true;
          }
          log_z = parents[p].cached_log_z;
        }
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

      // Adaptive sparse-start 2-char lexicon bridge rescue (s >= 1, up to 4 nodes = 1 NEON batch4).
      // Recovers garden-path pruned first characters (w0) of high-frequency 2-char words
      // without accumulating local_wb into BeamNode::cum_score.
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
            if (!cfg_.self_normalized) {
              if (!cached_prefix_log_z_valid_) {
                cached_prefix_log_z_ = ComputeVocabLogZLocked(cached_prefix_hidden_.data());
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
            for (size_t gp = 0; gp < gp_limit; ++gp) {
              auto& gp_node = gp_level.nodes[gp];
              if (!gp_node.kv_computed) continue;
              float gp_log_z = 0.0f;
              if (!cfg_.self_normalized) {
                if (!gp_node.log_z_computed) {
                  gp_node.cached_log_z = ComputeVocabLogZLocked(gp_node.hidden.data());
                  gp_node.log_z_computed = true;
                }
                gp_log_z = gp_node.cached_log_z;
              }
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

              // Materialize all <= 4 rescued w0 nodes in one 4-lane NEON batch
              StepBeamBatchLocked(
                  s - 1,
                  rescue_node_indices.data(),
                  static_cast<int>(rescue_node_indices.size()),
                  prefix_len);

              if (!cfg_.self_normalized) {
                std::vector<const float*> rn_hiddens(rescue_node_indices.size(), nullptr);
                std::vector<float> rn_log_z(rescue_node_indices.size(), 0.0f);
                for (size_t ri = 0; ri < rescue_node_indices.size(); ++ri) {
                  rn_hiddens[ri] =
                      parents[static_cast<size_t>(rescue_node_indices[ri])].hidden.data();
                }
                ComputeVocabLogZBatchPaddedLocked(
                    rn_hiddens.data(),
                    static_cast<int>(rn_hiddens.size()),
                    rn_log_z.data());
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
                const float rn_lz = cfg_.self_normalized ? 0.0f : rn.cached_log_z;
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
      return {};
    }
    next_level.base_node_count = next_level.nodes.size();
    beam_levels_.push_back(std::move(next_level));
  }

  const auto& final_level = beam_levels_[static_cast<size_t>(num_slots - 1)];
  const auto& final_nodes = final_level.nodes;
  const size_t base_final_count =
      (final_level.base_node_count > 0 && final_level.base_node_count <= final_nodes.size())
          ? final_level.base_node_count
          : final_nodes.size();
  const size_t out_count = std::min(static_cast<size_t>(safe_top_k), base_final_count);
  const double inv_len = 1.0 / static_cast<double>(num_slots);

  // Pre-sort final beam indices by pure cum_score (without search-only local_wb) so final
  // top-k / top-8 exact logZ rescoring is unbiased and never truncates high-pure beams on len=3.
  std::vector<size_t> pure_order(base_final_count);
  for (size_t i = 0; i < base_final_count; ++i) {
    pure_order[i] = i;
  }
  std::stable_sort(
      pure_order.begin(),
      pure_order.end(),
      [&](size_t a, size_t b) { return final_nodes[a].cum_score > final_nodes[b].cum_score; });

  if (exact_logz && cfg_.self_normalized) {
    const size_t rescore_count =
        std::min(pure_order.size(), static_cast<size_t>(std::max(safe_top_k, 8)));

    // Collect unique uncached ancestor hidden states across the top-rescore_count pure beams.
    // Level 0..(num_slots-2) ancestors are already materialized during beam expansion.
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
      ComputeVocabLogZBatchPaddedLocked(
          pending_hiddens.data(),
          static_cast<int>(pending.size()),
          computed_log_z.data());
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
  return results;
}

std::vector<float> NeuralReranker::ScoreCandidatesLocked(
    const std::string& preceding_context,
    const std::vector<std::string>& candidates,
    bool exact_logz) {
  std::vector<int32_t> prefix_ids = BuildPrefixIdsLocked(preceding_context);
  EnsurePrefixCachedLocked(prefix_ids);
  const int prefix_len = static_cast<int>(prefix_ids.size());
  const bool use_exact_logz = exact_logz || !cfg_.self_normalized;

  std::vector<float> scores(candidates.size(), -1e6f);
  std::vector<int32_t> cand_ids;
  std::vector<int> pending_steps;
  std::vector<const float*> pending_hiddens;
  std::vector<float> computed_log_z;

  for (size_t c_idx = 0; c_idx < candidates.size(); ++c_idx) {
    EncodeUtf8ToIds(candidates[c_idx], cand_ids);
    if (cand_ids.empty()) {
      scores[c_idx] = -1e6f;
      continue;
    }

    // Clamp candidate length if it would exceed model context window
    const int max_cand_len = std::max(1, cfg_.context - prefix_len);
    if (static_cast<int>(cand_ids.size()) > max_cand_len) {
      cand_ids.resize(static_cast<size_t>(max_cand_len));
    }

    const size_t feed_len = cand_ids.size() - 1;  // tokens fed into transformer: cand_ids[0..n-2]
    size_t lcp = 0;
    const size_t max_lcp = std::min(feed_len, active_cand_ids_.size());
    while (lcp < max_lcp && cand_ids[lcp] == active_cand_ids_[lcp]) {
      ++lcp;
    }
    if (cand_step_hidden_.size() < feed_len) {
      cand_step_hidden_.resize(feed_len, std::vector<float>(static_cast<size_t>(cfg_.n_embd), 0.0f));
    }
    if (cand_step_log_z_.size() < feed_len) {
      cand_step_log_z_.resize(feed_len, 0.0f);
    }
    if (cand_step_log_z_valid_.size() < feed_len) {
      cand_step_log_z_valid_.resize(feed_len, 0);
    }

    for (size_t step = lcp; step < feed_len; ++step) {
      StepTokenLocked(cand_ids[step], prefix_len + static_cast<int>(step),
                      cand_step_hidden_[step].data());
      cand_step_log_z_valid_[step] = 0;
    }

    if (use_exact_logz) {
      pending_steps.clear();
      pending_hiddens.clear();
      if (!cached_prefix_log_z_valid_) {
        pending_steps.push_back(-1);
        pending_hiddens.push_back(cached_prefix_hidden_.data());
      }
      for (size_t step = 0; step < feed_len; ++step) {
        if (!cand_step_log_z_valid_[step]) {
          pending_steps.push_back(static_cast<int>(step));
          pending_hiddens.push_back(cand_step_hidden_[step].data());
        }
      }
      if (!pending_steps.empty()) {
        computed_log_z.resize(pending_steps.size());
        ComputeVocabLogZBatchPaddedLocked(
            pending_hiddens.data(),
            static_cast<int>(pending_steps.size()),
            computed_log_z.data());
        for (size_t i = 0; i < pending_steps.size(); ++i) {
          if (pending_steps[i] == -1) {
            cached_prefix_log_z_ = computed_log_z[i];
            cached_prefix_log_z_valid_ = true;
          } else {
            const size_t st = static_cast<size_t>(pending_steps[i]);
            cand_step_log_z_[st] = computed_log_z[i];
            cand_step_log_z_valid_[st] = 1;
          }
        }
      }

      const int32_t id0 = (cand_ids[0] >= 0 && cand_ids[0] < cfg_.vocab) ? cand_ids[0] : unk_id_;
      double total_lp = static_cast<double>(
          RawTokenLogitLocked(cached_prefix_hidden_.data(), id0) - cached_prefix_log_z_);
      for (size_t step = 0; step < feed_len; ++step) {
        const int32_t next_id =
            (cand_ids[step + 1] >= 0 && cand_ids[step + 1] < cfg_.vocab) ? cand_ids[step + 1] : unk_id_;
        total_lp += static_cast<double>(
            RawTokenLogitLocked(cand_step_hidden_[step].data(), next_id) - cand_step_log_z_[step]);
      }
      active_cand_ids_.assign(cand_ids.begin(), cand_ids.begin() + static_cast<ptrdiff_t>(feed_len));
      scores[c_idx] = static_cast<float>(total_lp / static_cast<double>(cand_ids.size()));
    } else {
      double total_lp = static_cast<double>(
          ScoreTargetTokenLocked(cached_prefix_hidden_.data(), cand_ids[0]));
      for (size_t step = 0; step < feed_len; ++step) {
        total_lp += static_cast<double>(
            ScoreTargetTokenLocked(cand_step_hidden_[step].data(), cand_ids[step + 1]));
      }
      active_cand_ids_.assign(cand_ids.begin(), cand_ids.begin() + static_cast<ptrdiff_t>(feed_len));
      scores[c_idx] = static_cast<float>(total_lp / static_cast<double>(cand_ids.size()));
    }
  }

  return scores;
}

}  // namespace typeneo
