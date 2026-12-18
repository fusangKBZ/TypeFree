// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "layered_dat_lexicon.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <cstring>
#include <mutex>

#if defined(_WIN32)
#ifndef NOMINMAX
#define NOMINMAX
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

constexpr char kTdat2Magic[8] = {'T', 'D', 'A', 'T', '2', '\0', '\0', '\0'};
constexpr uint16_t kTdat2Version = 2;
constexpr uint16_t kTdat2HeaderSize = 64;
constexpr size_t kSectionDescSize = 24;
constexpr size_t kSha256FooterSize = 32;

constexpr uint16_t kFlagHasSha256Footer = 0x0010;

constexpr uint32_t kSecCnWords = 1;
constexpr uint32_t kSecSingleChars = 2;
constexpr uint32_t kSecCharLm = 3;
constexpr uint32_t kSecEnMixed = 4;
constexpr uint32_t kSecDeltaMeta = 5;

constexpr uint8_t kIndexModeDirect14_4 = 1;
constexpr uint8_t kIndexModeDir2Suf16 = 2;
constexpr uint8_t kIndexModeDir4Suf16 = 3;
constexpr uint8_t kIndexModeDir2Suf32 = 4;
[[maybe_unused]] constexpr uint8_t kIndexModeDir2Suf64 = 5;

inline uint16_t readU16(const uint8_t* p) noexcept {
  uint16_t v = 0;
  std::memcpy(&v, p, sizeof(v));
  return v;
}

inline int16_t readI16(const uint8_t* p) noexcept {
  int16_t v = 0;
  std::memcpy(&v, p, sizeof(v));
  return v;
}

inline uint32_t readU32(const uint8_t* p) noexcept {
  uint32_t v = 0;
  std::memcpy(&v, p, sizeof(v));
  return v;
}

inline uint64_t readU64(const uint8_t* p) noexcept {
  uint64_t v = 0;
  std::memcpy(&v, p, sizeof(v));
  return v;
}

inline float q8ToFloat(int16_t q8) noexcept {
  return static_cast<float>(q8) * (1.0f / 256.0f);
}

inline uint64_t packNibbleKey(const uint8_t* digits, size_t count) noexcept {
  uint64_t val = 0;
  for (size_t i = 0; i < count; ++i) {
    val = (val << 4) | static_cast<uint64_t>(digits[i] & 0x0Fu);
  }
  return val;
}

std::string readCStrBounded(const uint8_t* base, size_t max_bytes, size_t off) {
  if (!base || off >= max_bytes) return "";
  const uint8_t* start = base + off;
  const size_t avail = max_bytes - off;
  const void* nul = std::memchr(start, 0, avail);
  const size_t len = nul ? static_cast<size_t>(static_cast<const uint8_t*>(nul) - start) : avail;
  return std::string(reinterpret_cast<const char*>(start), len);
}

std::string toLowerAscii(std::string_view s) {
  std::string out;
  out.reserve(s.size());
  for (char c : s) {
    if (c >= 'A' && c <= 'Z') {
      out.push_back(static_cast<char>(c - 'A' + 'a'));
    } else {
      out.push_back(c);
    }
  }
  return out;
}

std::string extractLowerAlpha(std::string_view s) {
  std::string out;
  out.reserve(s.size());
  for (char c : s) {
    if (c >= 'A' && c <= 'Z') {
      out.push_back(static_cast<char>(c - 'A' + 'a'));
    } else if (c >= 'a' && c <= 'z') {
      out.push_back(c);
    }
  }
  return out;
}

struct Cap14Def {
  char token;
  char left;
  char right;  // 0 if single-letter key
};

constexpr Cap14Def kCaps14[14] = {
    {'A', 'a', 's'},  // 0
    {'B', 'b', 'n'},  // 1
    {'C', 'c', 'v'},  // 2
    {'D', 'd', 'f'},  // 3
    {'E', 'e', 'r'},  // 4
    {'G', 'g', 'h'},  // 5
    {'J', 'j', 'k'},  // 6
    {'O', 'o', 'p'},  // 7
    {'Q', 'q', 'w'},  // 8
    {'T', 't', 'y'},  // 9
    {'U', 'u', 'i'},  // 10
    {'Z', 'z', 'x'},  // 11
    {'l', 'l', 0},    // 12
    {'m', 'm', 0},    // 13
};

const std::array<int8_t, 128>& tokenToDigitTable() {
  static const std::array<int8_t, 128> tbl = []() {
    std::array<int8_t, 128> a{};
    a.fill(-1);
    for (int d = 0; d < 14; ++d) {
      a[static_cast<size_t>(kCaps14[d].token)] = static_cast<int8_t>(d);
      a[static_cast<size_t>(kCaps14[d].left)] = static_cast<int8_t>(d);
      if (kCaps14[d].right != 0) {
        a[static_cast<size_t>(kCaps14[d].right)] = static_cast<int8_t>(d);
      }
    }
    return a;
  }();
  return tbl;
}

const std::array<uint8_t, 128>& rightLetterTable() {
  static const std::array<uint8_t, 128> tbl = []() {
    std::array<uint8_t, 128> a{};
    a.fill(0);
    for (int d = 0; d < 14; ++d) {
      if (kCaps14[d].right != 0) {
        a[static_cast<size_t>(kCaps14[d].right)] = 1;
      }
    }
    return a;
  }();
  return tbl;
}

const std::array<uint32_t, 256>& crc32Table() {
  static const std::array<uint32_t, 256> tbl = []() {
    std::array<uint32_t, 256> t{};
    for (uint32_t i = 0; i < 256; ++i) {
      uint32_t c = i;
      for (int k = 0; k < 8; ++k) {
        c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
      }
      t[i] = c;
    }
    return t;
  }();
  return tbl;
}

}  // namespace

// ============================================================================
// Utility Implementations
// ============================================================================
int TokenToDigit(char ch) noexcept {
  const unsigned char uc = static_cast<unsigned char>(ch);
  if (uc >= 128) return -1;
  return static_cast<int>(tokenToDigitTable()[uc]);
}

bool IsRightLetter(char ch) noexcept {
  const unsigned char uc = static_cast<unsigned char>(ch);
  if (uc >= 128) return false;
  return rightLetterTable()[uc] != 0;
}

char DigitToToken(int d) noexcept {
  if (d < 0 || d >= 14) return '\0';
  return kCaps14[d].token;
}

char DigitToLetter(int d, int right_bit) noexcept {
  if (d < 0 || d >= 14) return '\0';
  if (right_bit && kCaps14[d].right != 0) return kCaps14[d].right;
  return kCaps14[d].left;
}

bool ParseQueryCode(
    std::string_view code,
    uint8_t* digits_out,
    size_t max_len,
    size_t* out_len,
    uint32_t* out_mask,
    uint32_t* out_bits) noexcept {
  if (code.empty() || code.size() > max_len) return false;
  uint32_t mask = 0;
  uint32_t bits = 0;
  for (size_t i = 0; i < code.size(); ++i) {
    const char ch = code[i];
    const int d = TokenToDigit(ch);
    if (d < 0) return false;
    digits_out[i] = static_cast<uint8_t>(d);
    if (ch >= 'a' && ch <= 'z') {
      if (i < 32) {
        mask |= (1u << i);
        if (IsRightLetter(ch)) {
          bits |= (1u << i);
        }
      }
    }
  }
  if (out_len) *out_len = code.size();
  if (out_mask) *out_mask = mask;
  if (out_bits) *out_bits = bits;
  return true;
}

std::string ReconstructXiaohe(const uint8_t* digits, size_t len, uint32_t exact_bits) {
  std::string out;
  out.resize(len);
  for (size_t i = 0; i < len; ++i) {
    const int rbit = (i < 32) ? static_cast<int>((exact_bits >> i) & 1u) : 0;
    out[i] = DigitToLetter(digits[i], rbit);
  }
  return out;
}

std::string DigitsToCode14(const uint8_t* digits, size_t len) {
  std::string out;
  out.resize(len);
  for (size_t i = 0; i < len; ++i) {
    out[i] = DigitToToken(digits[i]);
  }
  return out;
}

uint64_t PackEnKey14U64(std::string_view alpha_lower) noexcept {
  uint64_t val = 0;
  const size_t n = std::min<size_t>(16, alpha_lower.size());
  for (size_t i = 0; i < n; ++i) {
    const int d = TokenToDigit(alpha_lower[i]);
    if (d < 0) return 0;
    val |= static_cast<uint64_t>(d + 1) << (60u - 4u * i);
  }
  return val;
}

std::pair<uint64_t, uint64_t> PackCode14QueryU64(std::string_view code14) noexcept {
  uint64_t val = 0;
  uint64_t mask = 0;
  const size_t n = std::min<size_t>(16, code14.size());
  for (size_t i = 0; i < n; ++i) {
    const int d = TokenToDigit(code14[i]);
    if (d < 0) return {0, 0};
    const unsigned shift = static_cast<unsigned>(60u - 4u * i);
    val |= static_cast<uint64_t>(d + 1) << shift;
    mask |= uint64_t(0xFu) << shift;
  }
  return {val, mask};
}

void AppendUtf8(uint32_t cp, std::string& out) {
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

void Utf16LeToUtf8(const uint8_t* raw_le, size_t num_u16, std::string& out) {
  out.clear();
  out.reserve(num_u16 * 3);
  for (size_t i = 0; i < num_u16; ++i) {
    const uint16_t u = readU16(raw_le + i * 2);
    if (u >= 0xD800u && u <= 0xDBFFu && i + 1 < num_u16) {
      const uint16_t u2 = readU16(raw_le + (i + 1) * 2);
      if (u2 >= 0xDC00u && u2 <= 0xDFFFu) {
        const uint32_t cp = 0x10000u + ((static_cast<uint32_t>(u - 0xD800u) << 10) |
                                        static_cast<uint32_t>(u2 - 0xDC00u));
        AppendUtf8(cp, out);
        ++i;
        continue;
      }
    }
    AppendUtf8(static_cast<uint32_t>(u), out);
  }
}

bool DecodeUtf8Codepoints(std::string_view text, std::vector<uint32_t>& out) {
  out.clear();
  const auto* p = reinterpret_cast<const uint8_t*>(text.data());
  const size_t len = text.size();
  size_t i = 0;
  bool all_valid = true;
  auto isCont = [](uint8_t b) { return (b & 0xC0u) == 0x80u; };
  while (i < len) {
    uint32_t cp = 0;
    if (p[i] < 0x80u) {
      cp = p[i];
      i += 1;
    } else if ((p[i] & 0xE0u) == 0xC0u && i + 1 < len && isCont(p[i + 1])) {
      cp = ((p[i] & 0x1Fu) << 6) | (p[i + 1] & 0x3Fu);
      if (cp < 0x80u) {
        all_valid = false;
        ++i;
        continue;
      }
      i += 2;
    } else if ((p[i] & 0xF0u) == 0xE0u && i + 2 < len && isCont(p[i + 1]) && isCont(p[i + 2])) {
      cp = ((p[i] & 0x0Fu) << 12) | ((p[i + 1] & 0x3Fu) << 6) | (p[i + 2] & 0x3Fu);
      if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) {
        all_valid = false;
        ++i;
        continue;
      }
      i += 3;
    } else if ((p[i] & 0xF8u) == 0xF0u && i + 3 < len &&
               isCont(p[i + 1]) && isCont(p[i + 2]) && isCont(p[i + 3])) {
      cp = ((p[i] & 0x07u) << 18) | ((p[i + 1] & 0x3Fu) << 12) |
           ((p[i + 2] & 0x3Fu) << 6) | (p[i + 3] & 0x3Fu);
      if (cp < 0x10000u || cp > 0x10FFFFu) {
        all_valid = false;
        ++i;
        continue;
      }
      i += 4;
    } else {
      all_valid = false;
      ++i;
      continue;
    }
    out.push_back(cp);
  }
  return all_valid;
}

uint32_t ComputeCrc32(const uint8_t* data, size_t len) noexcept {
  const auto& tbl = crc32Table();
  uint32_t c = 0xFFFFFFFFu;
  for (size_t i = 0; i < len; ++i) {
    c = tbl[(c ^ data[i]) & 0xFFu] ^ (c >> 8);
  }
  return c ^ 0xFFFFFFFFu;
}

// ============================================================================
// Tdat2File Implementation
// ============================================================================
Tdat2File::~Tdat2File() {
  Close();
}

void Tdat2File::Close() {
  if (owns_mmap_) {
#if defined(_WIN32)
    if (base_ != nullptr) {
      UnmapViewOfFile(base_);
    }
    if (win_mapping_ != nullptr) {
      CloseHandle(win_mapping_);
    }
    if (win_file_ != nullptr && win_file_ != INVALID_HANDLE_VALUE) {
      CloseHandle(win_file_);
    }
    win_file_ = nullptr;
    win_mapping_ = nullptr;
#else
    if (base_ != nullptr && size_ > 0) {
      munmap(const_cast<uint8_t*>(base_), size_);
    }
    if (posix_fd_ >= 0) {
      close(posix_fd_);
      posix_fd_ = -1;
    }
#endif
  }
  base_ = nullptr;
  size_ = 0;
  owns_mmap_ = false;
  valid_ = false;
  has_cn_words_ = false;
  has_single_chars_ = false;
  has_char_lm_ = false;
  has_en_mixed_ = false;
  for (auto& t : cn_tables_) t = LenTableView{};
  tombstones_.clear();
  priority_bias_ = 0.0f;
}

bool Tdat2File::Open(const std::string& file_path, std::string* error_out) {
  Close();
#if defined(_WIN32)
  HANDLE hf = CreateFileA(
      file_path.c_str(),
      GENERIC_READ,
      FILE_SHARE_READ,
      nullptr,
      OPEN_EXISTING,
      FILE_ATTRIBUTE_NORMAL,
      nullptr);
  if (hf == INVALID_HANDLE_VALUE) {
    if (error_out) *error_out = "Cannot open TDAT2 file: " + file_path;
    return false;
  }
  LARGE_INTEGER sz{};
  if (!GetFileSizeEx(hf, &sz) || sz.QuadPart < kTdat2HeaderSize) {
    CloseHandle(hf);
    if (error_out) *error_out = "Invalid TDAT2 file size";
    return false;
  }
  HANDLE hm = CreateFileMappingA(hf, nullptr, PAGE_READONLY, 0, 0, nullptr);
  if (!hm) {
    CloseHandle(hf);
    if (error_out) *error_out = "CreateFileMapping failed for TDAT2";
    return false;
  }
  const void* view = MapViewOfFile(hm, FILE_MAP_READ, 0, 0, 0);
  if (!view) {
    CloseHandle(hm);
    CloseHandle(hf);
    if (error_out) *error_out = "MapViewOfFile failed for TDAT2";
    return false;
  }
  win_file_ = hf;
  win_mapping_ = hm;
  base_ = static_cast<const uint8_t*>(view);
  size_ = static_cast<size_t>(sz.QuadPart);
  owns_mmap_ = true;
#else
  const int fd = open(file_path.c_str(), O_RDONLY);
  if (fd < 0) {
    if (error_out) *error_out = "Cannot open TDAT2 file: " + file_path;
    return false;
  }
  struct stat st{};
  if (fstat(fd, &st) != 0 || st.st_size < kTdat2HeaderSize) {
    close(fd);
    if (error_out) *error_out = "Invalid TDAT2 file size";
    return false;
  }
  const size_t fsize = static_cast<size_t>(st.st_size);
  void* view = mmap(nullptr, fsize, PROT_READ, MAP_PRIVATE, fd, 0);
  if (view == MAP_FAILED) {
    close(fd);
    if (error_out) *error_out = "mmap failed for TDAT2";
    return false;
  }
  posix_fd_ = fd;
  base_ = static_cast<const uint8_t*>(view);
  size_ = fsize;
  owns_mmap_ = true;
#endif
  if (!ParseAndVerify(error_out)) {
    Close();
    return false;
  }
  return true;
}

bool Tdat2File::OpenMemory(const uint8_t* data, size_t size, std::string* error_out) {
  Close();
  if (!data || size < kTdat2HeaderSize) {
    if (error_out) *error_out = "Invalid TDAT2 memory buffer";
    return false;
  }
  base_ = data;
  size_ = size;
  owns_mmap_ = false;
  if (!ParseAndVerify(error_out)) {
    Close();
    return false;
  }
  return true;
}

bool Tdat2File::ParseAndVerify(std::string* error_out) {
  auto fail = [&](const std::string& msg) {
    if (error_out) *error_out = msg;
    return false;
  };
  if (size_ < kTdat2HeaderSize) return fail("TDAT2 file smaller than 64B header");
  if (std::memcmp(base_, kTdat2Magic, 8) != 0) return fail("Invalid TDAT2 magic");

  const uint16_t format_version = readU16(base_ + 0x08);
  const uint16_t flags = readU16(base_ + 0x0A);
  layer_id_ = base_[0x0C];
  const uint8_t section_count = base_[0x0D];
  const uint16_t header_size = readU16(base_ + 0x0E);
  const uint32_t file_size = readU32(base_ + 0x10);
  const uint32_t dir_offset = readU32(base_ + 0x14);
  word_entry_count_ = readU32(base_ + 0x18);
  char_entry_count_ = readU32(base_ + 0x1C);
  lm_transition_count_ = readU32(base_ + 0x20);
  en_mixed_entry_count_ = readU32(base_ + 0x24);
  const uint32_t content_crc32 = readU32(base_ + 0x2C);
  const uint32_t header_crc32 = readU32(base_ + 0x38);

  if (format_version != kTdat2Version) return fail("Unsupported TDAT2 version");
  if (header_size != kTdat2HeaderSize) return fail("Unexpected TDAT2 header_size");
  if (file_size != size_) return fail("TDAT2 file_size mismatch");

  if (ComputeCrc32(base_, 0x38) != header_crc32) return fail("TDAT2 header_crc32 mismatch");

  const bool has_sha = (flags & kFlagHasSha256Footer) != 0;
  if (has_sha && size_ < kTdat2HeaderSize + kSha256FooterSize) {
    return fail("TDAT2 truncated before SHA-256 footer");
  }
  const size_t payload_end = has_sha ? (size_ - kSha256FooterSize) : size_;
  if (ComputeCrc32(base_ + kTdat2HeaderSize, payload_end - kTdat2HeaderSize) != content_crc32) {
    return fail("TDAT2 content_crc32 mismatch");
  }
  if (dir_offset + static_cast<size_t>(section_count) * kSectionDescSize > payload_end) {
    return fail("TDAT2 section directory out of bounds");
  }

  for (uint8_t i = 0; i < section_count; ++i) {
    const uint8_t* sd = base_ + dir_offset + static_cast<size_t>(i) * kSectionDescSize;
    const uint32_t sid = readU32(sd + 0);
    const uint32_t off = readU32(sd + 8);
    const uint32_t sz = readU32(sd + 12);
    const uint32_t sec_crc = readU32(sd + 20);
    if ((off & 7u) != 0 || static_cast<size_t>(off) + sz > payload_end) {
      return fail("TDAT2 section bounds/alignment invalid");
    }
    if (ComputeCrc32(base_ + off, sz) != sec_crc) {
      return fail("TDAT2 section CRC32 mismatch");
    }

    const uint8_t* sec = base_ + off;
    if (sid == kSecCnWords) {
      if (sz < 48) return fail("CN_WORDS header truncated");
      for (int idx = 0; idx < 7; ++idx) {
        const uint32_t rel = readU32(sec + idx * 4);
        if (rel == 0) continue;
        if (rel + 40 > sz) return fail("CN_WORDS LengthTable out of bounds");
        const uint8_t* tb = sec + rel;
        const size_t t_avail = sz - rel;
        const uint8_t L = tb[0];
        if (L < 2 || L > 8) return fail("CN_WORDS invalid syl_len");
        LenTableView& v = cn_tables_[L - 2];
        v.present = true;
        v.syl_len = L;
        v.index_mode = tb[1];
        v.meta_stride = tb[2];
        v.num_buckets = readU32(tb + 4);
        v.num_entries = readU32(tb + 8);
        const uint32_t index_off = readU32(tb + 12);
        const uint32_t count_off = readU32(tb + 16);
        const uint32_t meta_off = readU32(tb + 20);
        const uint32_t text_off = readU32(tb + 24);
        const uint32_t utf8_off = readU32(tb + 28);
        if (index_off >= t_avail || meta_off > t_avail || text_off > t_avail) {
          return fail("CN_WORDS sub-table offsets out of bounds");
        }
        v.index_ptr = tb + index_off;
        v.count_ptr = count_off ? (tb + count_off) : nullptr;
        v.meta_ptr = tb + meta_off;
        v.text_ptr = tb + text_off;
        v.utf8_pool_ptr = utf8_off ? (tb + utf8_off) : nullptr;
        v.utf8_pool_max = utf8_off ? (t_avail - utf8_off) : 0;
      }
      has_cn_words_ = true;
    } else if (sid == kSecSingleChars) {
      if (sz < 32) return fail("SINGLE_CHARS header truncated");
      const uint32_t xh_off = readU32(sec + 0);
      const uint32_t s14_off = readU32(sec + 4);
      const uint32_t ent_off = readU32(sec + 8);
      const uint32_t cm_off = readU32(sec + 12);
      const uint32_t py_off = readU32(sec + 16);
      sc_total_entries_ = readU32(sec + 20);
      sc_unique_chars_ = readU32(sec + 24);
      if (xh_off + 676u * 8u > sz || s14_off + 196u * 8u > sz ||
          ent_off + static_cast<size_t>(sc_total_entries_) * 12u > sz ||
          cm_off + static_cast<size_t>(sc_unique_chars_) * 8u > sz ||
          py_off > sz) {
        return fail("SINGLE_CHARS section bounds invalid");
      }
      sc_xiaohe_tbl_ = sec + xh_off;
      sc_slot14_tbl_ = sec + s14_off;
      sc_entries_ = sec + ent_off;
      sc_char_max_ = sec + cm_off;
      sc_pinyin_pool_ = sec + py_off;
      sc_pinyin_pool_max_ = sz - py_off;
      has_single_chars_ = true;
    } else if (sid == kSecCharLm) {
      if (sz < 64) return fail("CHAR_LM header truncated");
      lm_vocab_size_ = readU32(sec + 0);
      lm_bi_trans_count_ = readU32(sec + 4);
      lm_tri_row_count_ = readU32(sec + 8);
      lm_tri_trans_count_ = readU32(sec + 12);
      const uint32_t vocab_off = readU32(sec + 16);
      const uint32_t init_off = readU32(sec + 20);
      const uint32_t uni_off = readU32(sec + 24);
      const uint32_t bi_off_off = readU32(sec + 28);
      const uint32_t bi_tr_off = readU32(sec + 32);
      const uint32_t tri_fd_off = readU32(sec + 36);
      const uint32_t tri_id1_off = readU32(sec + 40);
      const uint32_t tri_blk_off = readU32(sec + 44);
      const uint32_t tri_tr_off = readU32(sec + 48);
      lm_default_init_ = sec[53];
      lm_default_uni_ = sec[54];
      lm_tri_backoff_ = sec[55];
      lm_uni_backoff_ = sec[56];
      if (vocab_off + static_cast<size_t>(lm_vocab_size_) * 2u > sz ||
          bi_off_off + static_cast<size_t>(lm_vocab_size_ + 1) * 4u > sz ||
          bi_tr_off + static_cast<size_t>(lm_bi_trans_count_) * 3u > sz ||
          tri_fd_off + static_cast<size_t>(lm_vocab_size_ + 1) * 4u > sz ||
          tri_tr_off + static_cast<size_t>(lm_tri_trans_count_) * 3u > sz) {
        return fail("CHAR_LM section bounds invalid");
      }
      lm_vocab_ = sec + vocab_off;
      lm_init_cost_ = sec + init_off;
      lm_uni_cost_ = sec + uni_off;
      lm_bi_offsets_ = sec + bi_off_off;
      lm_bi_trans_ = sec + bi_tr_off;
      lm_tri_first_dir_ = sec + tri_fd_off;
      lm_tri_id1_ = sec + tri_id1_off;
      lm_tri_blocks_ = sec + tri_blk_off;
      lm_tri_trans_ = sec + tri_tr_off;
      has_char_lm_ = true;
    } else if (sid == kSecEnMixed) {
      if (sz < 136) return fail("EN_MIXED header truncated");
      en_entry_count_ = readU32(sec + 0);
      const uint32_t entries_off = readU32(sec + 4);
      const uint32_t c14_off = readU32(sec + 8);
      en_code14_count_ = readU32(sec + 12);
      const uint32_t pool_off = readU32(sec + 16);
      en_string_pool_size_ = readU32(sec + 20);
      for (int k = 0; k < 27; ++k) {
        en_first_char_dir_[k] = readU32(sec + 24 + k * 4);
      }
      if (entries_off + static_cast<size_t>(en_entry_count_) * 12u > sz ||
          c14_off + static_cast<size_t>(en_code14_count_) * 12u > sz ||
          pool_off + static_cast<size_t>(en_string_pool_size_) > sz) {
        return fail("EN_MIXED section bounds invalid");
      }
      en_entries_ = sec + entries_off;
      en_code14_idx_ = sec + c14_off;
      en_string_pool_ = sec + pool_off;
      has_en_mixed_ = true;
    } else if (sid == kSecDeltaMeta) {
      if (sz < 32) return fail("DELTA_META header truncated");
      const uint32_t name_off = readU32(sec + 0);
      const uint32_t fmt_off = readU32(sec + 4);
      priority_bias_ = q8ToFloat(readI16(sec + 8));
      const uint32_t ts_cnt = readU32(sec + 12);
      const uint32_t ts_offs_off = readU32(sec + 16);
      const uint32_t pool_off = readU32(sec + 20);
      const uint32_t pool_sz = readU32(sec + 24);
      if (pool_off + pool_sz > sz || ts_offs_off + static_cast<size_t>(ts_cnt) * 4u > sz) {
        return fail("DELTA_META section bounds invalid");
      }
      const uint8_t* pool = sec + pool_off;
      shard_name_ = readCStrBounded(pool, pool_sz, name_off);
      source_format_ = readCStrBounded(pool, pool_sz, fmt_off);
      for (uint32_t t = 0; t < ts_cnt; ++t) {
        const uint32_t toff = readU32(sec + ts_offs_off + t * 4u);
        std::string s = readCStrBounded(pool, pool_sz, toff);
        if (!s.empty()) tombstones_.insert(std::move(s));
      }
    }
  }

  valid_ = true;
  return true;
}

void Tdat2File::BucketRangeNonDirect(
    const LenTableView& tbl,
    uint32_t bucket_idx,
    uint32_t& start,
    uint32_t& end) const noexcept {
  const uint32_t blocks_n = (tbl.num_buckets + 15u) >> 4;
  const uint8_t* counts_arr = tbl.count_ptr + static_cast<size_t>(blocks_n) * 4u;
  uint32_t cur = readU32(tbl.count_ptr + static_cast<size_t>(bucket_idx >> 4) * 4u);
  const uint32_t b_lo = bucket_idx & ~15u;
  for (uint32_t j = b_lo; j < bucket_idx; ++j) {
    cur += counts_arr[j];
  }
  start = cur;
  end = cur + counts_arr[bucket_idx];
}

void Tdat2File::ReadCnEntry(
    const LenTableView& tbl,
    uint32_t entry_idx,
    const uint8_t* digits,
    WordHit& hit) const {
  const uint8_t L = tbl.syl_len;
  uint16_t exact_bits = 0;
  uint8_t flags = 0;
  int16_t lf_q8 = 0;
  if (tbl.meta_stride == 4) {
    const uint8_t* m = tbl.meta_ptr + static_cast<size_t>(entry_idx) * 4u;
    exact_bits = m[0];
    flags = m[1];
    lf_q8 = readI16(m + 2);
  } else {
    const uint8_t* m = tbl.meta_ptr + static_cast<size_t>(entry_idx) * 6u;
    exact_bits = readU16(m + 0);
    lf_q8 = readI16(m + 2);
    flags = m[4];
  }
  const uint8_t* tptr = tbl.text_ptr + static_cast<size_t>(entry_idx) * static_cast<size_t>(L) * 2u;
  if ((flags & kEntryUtf8Overflow) != 0 && tbl.utf8_pool_ptr != nullptr) {
    const uint32_t pool_off = readU32(tptr);
    hit.utf8_word = readCStrBounded(tbl.utf8_pool_ptr, tbl.utf8_pool_max, pool_off);
  } else {
    Utf16LeToUtf8(tptr, L, hit.utf8_word);
  }
  hit.exact_xiaohe = ReconstructXiaohe(digits, static_cast<size_t>(L) * 2u, exact_bits);
  hit.log_freq = q8ToFloat(lf_q8) + priority_bias_;
  hit.flags = flags;
  hit.layer_id = layer_id_;
  hit.pinned = false;
}

void Tdat2File::LookupWords(
    std::string_view code,
    int max_results,
    std::vector<WordHit>& out) const {
  if (!valid_ || !has_cn_words_ || max_results <= 0) return;
  if (code.size() < 4 || (code.size() & 1u) != 0) return;
  const size_t L = code.size() / 2;
  if (L < 2 || L > 8) return;
  const LenTableView& tbl = cn_tables_[L - 2];
  if (!tbl.present || tbl.num_entries == 0) return;

  uint8_t digits[16];
  size_t dlen = 0;
  uint32_t q_mask = 0;
  uint32_t q_bits = 0;
  if (!ParseQueryCode(code, digits, 16, &dlen, &q_mask, &q_bits)) return;

  uint32_t start = 0;
  uint32_t end = 0;
  if (tbl.index_mode == kIndexModeDirect14_4) {
    const uint32_t p4 = ((static_cast<uint32_t>(digits[0]) * 14u + digits[1]) * 14u + digits[2]) * 14u + digits[3];
    start = readU32(tbl.index_ptr + static_cast<size_t>(p4) * 4u);
    end = readU32(tbl.index_ptr + static_cast<size_t>(p4 + 1) * 4u);
  } else {
    uint32_t p = 0;
    size_t dir_bytes = 0;
    uint64_t target_suf = 0;
    size_t suf_sz = 2;
    if (tbl.index_mode == kIndexModeDir4Suf16) {
      p = ((static_cast<uint32_t>(digits[0]) * 14u + digits[1]) * 14u + digits[2]) * 14u + digits[3];
      dir_bytes = (38416u + 1u) * 4u;
      target_suf = packNibbleKey(digits + 4, dlen - 4);
      suf_sz = 2;
    } else {
      p = static_cast<uint32_t>(digits[0]) * 14u + digits[1];
      dir_bytes = (196u + 1u) * 4u;
      target_suf = packNibbleKey(digits + 2, dlen - 2);
      if (tbl.index_mode == kIndexModeDir2Suf16) {
        suf_sz = 2;
      } else if (tbl.index_mode == kIndexModeDir2Suf32) {
        suf_sz = 4;
      } else {
        dir_bytes = (dir_bytes + 7u) & ~size_t(7u);
        suf_sz = 8;
      }
    }
    const uint32_t lo = readU32(tbl.index_ptr + static_cast<size_t>(p) * 4u);
    const uint32_t hi = readU32(tbl.index_ptr + static_cast<size_t>(p + 1) * 4u);
    if (lo >= hi) return;
    const uint8_t* suf_base = tbl.index_ptr + dir_bytes;
    uint32_t l_idx = lo;
    uint32_t r_idx = hi;
    int64_t found = -1;
    while (l_idx < r_idx) {
      const uint32_t mid = (l_idx + r_idx) >> 1;
      uint64_t val = 0;
      if (suf_sz == 2) val = readU16(suf_base + static_cast<size_t>(mid) * 2u);
      else if (suf_sz == 4) val = readU32(suf_base + static_cast<size_t>(mid) * 4u);
      else val = readU64(suf_base + static_cast<size_t>(mid) * 8u);
      if (val == target_suf) {
        found = static_cast<int64_t>(mid);
        break;
      }
      if (val < target_suf) l_idx = mid + 1;
      else r_idx = mid;
    }
    if (found < 0) return;
    BucketRangeNonDirect(tbl, static_cast<uint32_t>(found), start, end);
  }

  int added = 0;
  for (uint32_t eidx = start; eidx < end && added < max_results; ++eidx) {
    uint16_t ebits = 0;
    if (tbl.meta_stride == 4) {
      ebits = tbl.meta_ptr[static_cast<size_t>(eidx) * 4u];
    } else {
      ebits = readU16(tbl.meta_ptr + static_cast<size_t>(eidx) * 6u);
    }
    if ((static_cast<uint32_t>(ebits) & q_mask) != q_bits) continue;
    WordHit hit;
    ReadCnEntry(tbl, eidx, digits, hit);
    out.push_back(std::move(hit));
    ++added;
  }
}

void Tdat2File::LookupOddPrefix(
    std::string_view odd_code,
    int max_results,
    std::vector<WordHit>& out) const {
  if (!valid_ || !has_cn_words_ || max_results <= 0) return;
  if (odd_code.size() < 3 || (odd_code.size() & 1u) == 0) return;
  const size_t L = (odd_code.size() + 1) / 2;
  if (L < 2 || L > 8) return;

  std::string probe;
  probe.reserve(odd_code.size() + 1);
  probe.assign(odd_code.data(), odd_code.size());
  probe.push_back('A');

  std::vector<WordHit> tmp;
  tmp.reserve(static_cast<size_t>(max_results) * 4);
  for (int d = 0; d < 14; ++d) {
    probe.back() = kCaps14[d].token;
    LookupWords(probe, max_results, tmp);
  }
  std::sort(tmp.begin(), tmp.end(), [](const WordHit& a, const WordHit& b) {
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.utf8_word < b.utf8_word;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), tmp.size());
  for (size_t i = 0; i < keep; ++i) {
    out.push_back(std::move(tmp[i]));
  }
}

void Tdat2File::LookupSlotChars(
    char t0,
    char t1,
    int max_chars,
    std::vector<SlotCharHit>& out) const {
  if (!valid_ || !has_single_chars_ || max_chars <= 0) return;
  const int d0 = TokenToDigit(t0);
  const int d1 = TokenToDigit(t1);
  if (d0 < 0 || d1 < 0) return;

  char c0s[2];
  int n0 = 0;
  if (t0 >= 'a' && t0 <= 'z') {
    c0s[n0++] = t0;
  } else {
    c0s[n0++] = kCaps14[d0].left;
    if (kCaps14[d0].right != 0) c0s[n0++] = kCaps14[d0].right;
  }
  char c1s[2];
  int n1 = 0;
  if (t1 >= 'a' && t1 <= 'z') {
    c1s[n1++] = t1;
  } else {
    c1s[n1++] = kCaps14[d1].left;
    if (kCaps14[d1].right != 0) c1s[n1++] = kCaps14[d1].right;
  }

  std::unordered_map<uint32_t, SlotCharHit> best;
  best.reserve(static_cast<size_t>(max_chars) * 2);

  for (int i0 = 0; i0 < n0; ++i0) {
    for (int i1 = 0; i1 < n1; ++i1) {
      const uint32_t idx26 = static_cast<uint32_t>(c0s[i0] - 'a') * 26u +
                             static_cast<uint32_t>(c1s[i1] - 'a');
      const uint8_t* desc = sc_xiaohe_tbl_ + static_cast<size_t>(idx26) * 8u;
      const uint32_t start = readU32(desc + 0);
      const uint16_t cnt = readU16(desc + 4);
      const uint16_t py_off = readU16(desc + 6);
      if (py_off == 0xFFFFu || cnt == 0) continue;
      const std::string py = readCStrBounded(sc_pinyin_pool_, sc_pinyin_pool_max_, py_off);
      std::string xh2;
      xh2.push_back(c0s[i0]);
      xh2.push_back(c1s[i1]);

      for (uint32_t k = 0; k < cnt; ++k) {
        const uint8_t* ent = sc_entries_ + static_cast<size_t>(start + k) * 12u;
        const uint32_t cp = readU32(ent + 0);
        const float lf = q8ToFloat(readI16(ent + 4));
        const float prior = q8ToFloat(readI16(ent + 6));
        const uint16_t att = readU16(ent + 8);
        const uint8_t fl = ent[10];
        auto it = best.find(cp);
        if (it == best.end() || prior > it->second.polyphone_prior ||
            (prior == it->second.polyphone_prior && lf > it->second.log_freq)) {
          SlotCharHit h;
          h.codepoint = cp;
          AppendUtf8(cp, h.utf8_char);
          h.pinyin = py;
          h.exact_xiaohe = xh2;
          h.log_freq = lf;
          h.polyphone_prior = prior;
          h.attested_count = att;
          h.flags = fl;
          best[cp] = std::move(h);
        }
      }
    }
  }

  std::vector<SlotCharHit> ranked;
  ranked.reserve(best.size());
  for (auto& kv : best) {
    ranked.push_back(std::move(kv.second));
  }
  std::sort(ranked.begin(), ranked.end(), [](const SlotCharHit& a, const SlotCharHit& b) {
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    if (a.polyphone_prior != b.polyphone_prior) return a.polyphone_prior > b.polyphone_prior;
    return a.codepoint < b.codepoint;
  });
  const size_t keep = std::min(static_cast<size_t>(max_chars), ranked.size());
  for (size_t i = 0; i < keep; ++i) {
    out.push_back(std::move(ranked[i]));
  }
}

void Tdat2File::LookupOddSlotChars(char t0, int max_chars, std::vector<SlotCharHit>& out) const {
  if (!valid_ || !has_single_chars_ || max_chars <= 0) return;
  const int d0 = TokenToDigit(t0);
  if (d0 < 0) return;
  char c0s[2];
  int n0 = 0;
  if (t0 >= 'a' && t0 <= 'z') {
    c0s[n0++] = t0;
  } else {
    c0s[n0++] = kCaps14[d0].left;
    if (kCaps14[d0].right != 0) c0s[n0++] = kCaps14[d0].right;
  }
  std::unordered_map<uint32_t, SlotCharHit> best;
  best.reserve(static_cast<size_t>(max_chars) * 2);

  for (int i0 = 0; i0 < n0; ++i0) {
    for (int b = 0; b < 26; ++b) {
      const uint32_t idx26 = static_cast<uint32_t>(c0s[i0] - 'a') * 26u + static_cast<uint32_t>(b);
      const uint8_t* desc = sc_xiaohe_tbl_ + static_cast<size_t>(idx26) * 8u;
      const uint32_t start = readU32(desc + 0);
      const uint16_t cnt = readU16(desc + 4);
      const uint16_t py_off = readU16(desc + 6);
      if (py_off == 0xFFFFu || cnt == 0) continue;
      const std::string py = readCStrBounded(sc_pinyin_pool_, sc_pinyin_pool_max_, py_off);
      std::string xh2;
      xh2.push_back(c0s[i0]);
      xh2.push_back(static_cast<char>('a' + b));
      const uint16_t take = std::min<uint16_t>(cnt, 8);
      for (uint16_t k = 0; k < take; ++k) {
        const uint8_t* ent = sc_entries_ + static_cast<size_t>(start + k) * 12u;
        const uint32_t cp = readU32(ent + 0);
        const float lf = q8ToFloat(readI16(ent + 4));
        const float prior = q8ToFloat(readI16(ent + 6));
        const uint16_t att = readU16(ent + 8);
        const uint8_t fl = ent[10];
        auto it = best.find(cp);
        if (it == best.end() || lf > it->second.log_freq) {
          SlotCharHit h;
          h.codepoint = cp;
          AppendUtf8(cp, h.utf8_char);
          h.pinyin = py;
          h.exact_xiaohe = xh2;
          h.log_freq = lf;
          h.polyphone_prior = prior;
          h.attested_count = att;
          h.flags = fl;
          best[cp] = std::move(h);
        }
      }
    }
  }
  std::vector<SlotCharHit> ranked;
  ranked.reserve(best.size());
  for (auto& kv : best) ranked.push_back(std::move(kv.second));
  std::sort(ranked.begin(), ranked.end(), [](const SlotCharHit& a, const SlotCharHit& b) {
    return a.log_freq > b.log_freq;
  });
  const size_t keep = std::min(static_cast<size_t>(max_chars), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(ranked[i]));
}

bool Tdat2File::LookupCharMaxFreq(
    uint32_t cp,
    float* out_log_freq,
    uint16_t* out_primary_xh_idx) const {
  if (!valid_ || !has_single_chars_ || sc_unique_chars_ == 0) return false;
  uint32_t lo = 0;
  uint32_t hi = sc_unique_chars_;
  while (lo < hi) {
    const uint32_t mid = (lo + hi) >> 1;
    const uint8_t* ent = sc_char_max_ + static_cast<size_t>(mid) * 8u;
    const uint32_t v = readU32(ent + 0);
    if (v == cp) {
      if (out_log_freq) *out_log_freq = q8ToFloat(readI16(ent + 4));
      if (out_primary_xh_idx) *out_primary_xh_idx = readU16(ent + 6);
      return true;
    }
    if (v < cp) lo = mid + 1;
    else hi = mid;
  }
  return false;
}

std::string Tdat2File::XiaoheIdxToPinyin(uint16_t idx26) const {
  if (!valid_ || !has_single_chars_ || idx26 >= 676u) return "";
  const uint8_t* desc = sc_xiaohe_tbl_ + static_cast<size_t>(idx26) * 8u;
  const uint16_t py_off = readU16(desc + 6);
  if (py_off == 0xFFFFu) return "";
  return readCStrBounded(sc_pinyin_pool_, sc_pinyin_pool_max_, py_off);
}

int32_t Tdat2File::LmCharId(uint16_t cp) const noexcept {
  if (!has_char_lm_ || lm_vocab_size_ == 0) return -1;
  uint32_t lo = 0;
  uint32_t hi = lm_vocab_size_;
  while (lo < hi) {
    const uint32_t mid = (lo + hi) >> 1;
    const uint16_t v = readU16(lm_vocab_ + static_cast<size_t>(mid) * 2u);
    if (v == cp) return static_cast<int32_t>(mid);
    if (v < cp) lo = mid + 1;
    else hi = mid;
  }
  return -1;
}

int Tdat2File::LmSearchTrans(
    const uint8_t* trans_base,
    uint32_t start,
    uint32_t end,
    uint16_t target_id) const noexcept {
  uint32_t lo = start;
  uint32_t hi = end;
  while (lo < hi) {
    const uint32_t mid = (lo + hi) >> 1;
    const uint8_t* ptr = trans_base + static_cast<size_t>(mid) * 3u;
    const uint16_t nid = static_cast<uint16_t>(ptr[0]) | (static_cast<uint16_t>(ptr[1]) << 8);
    if (nid == target_id) return static_cast<int>(ptr[2]);
    if (nid < target_id) lo = mid + 1;
    else hi = mid;
  }
  return -1;
}

int Tdat2File::CharLmUnigramCost(uint16_t ch) const noexcept {
  if (!valid_ || !has_char_lm_) return 80;
  const int32_t cid = LmCharId(ch);
  if (cid < 0) return static_cast<int>(lm_default_uni_);
  return static_cast<int>(lm_uni_cost_[cid]);
}

int Tdat2File::CharLmStepCost(uint16_t prev_prev, uint16_t prev, uint16_t curr) const noexcept {
  if (!valid_ || !has_char_lm_) return 80;
  const int32_t cid = LmCharId(curr);
  if (cid < 0) return static_cast<int>(lm_default_uni_);
  if (prev == 0) return static_cast<int>(lm_init_cost_[cid]);
  const int32_t pid = LmCharId(prev);
  if (pid < 0) return static_cast<int>(lm_uni_cost_[cid]) + static_cast<int>(lm_uni_backoff_);

  const uint32_t bi_lo = readU32(lm_bi_offsets_ + static_cast<size_t>(pid) * 4u);
  const uint32_t bi_hi = readU32(lm_bi_offsets_ + static_cast<size_t>(pid + 1) * 4u);
  const int bi_cost = LmSearchTrans(lm_bi_trans_, bi_lo, bi_hi, static_cast<uint16_t>(cid));

  bool tri_row_exists = false;
  int tri_cost = -1;
  if (prev_prev != 0 && lm_tri_row_count_ > 0) {
    const int32_t ppid = LmCharId(prev_prev);
    if (ppid >= 0) {
      uint32_t r_lo = readU32(lm_tri_first_dir_ + static_cast<size_t>(ppid) * 4u);
      uint32_t r_hi = readU32(lm_tri_first_dir_ + static_cast<size_t>(ppid + 1) * 4u);
      int64_t found_row = -1;
      while (r_lo < r_hi) {
        const uint32_t mid = (r_lo + r_hi) >> 1;
        const uint16_t v = readU16(lm_tri_id1_ + static_cast<size_t>(mid) * 2u);
        if (v == static_cast<uint16_t>(pid)) {
          found_row = static_cast<int64_t>(mid);
          break;
        }
        if (v < static_cast<uint16_t>(pid)) r_lo = mid + 1;
        else r_hi = mid;
      }
      if (found_row >= 0) {
        tri_row_exists = true;
        const uint32_t frow = static_cast<uint32_t>(found_row);
        const uint32_t blocks_n = (lm_tri_row_count_ + 15u) >> 4;
        const uint8_t* counts_arr = lm_tri_blocks_ + static_cast<size_t>(blocks_n) * 4u;
        uint32_t t_start = readU32(lm_tri_blocks_ + static_cast<size_t>(frow >> 4) * 4u);
        for (uint32_t j = (frow & ~15u); j < frow; ++j) {
          t_start += counts_arr[j];
        }
        const uint32_t t_end = t_start + counts_arr[frow];
        tri_cost = LmSearchTrans(lm_tri_trans_, t_start, t_end, static_cast<uint16_t>(cid));
      }
    }
  }

  if (tri_cost >= 0) return tri_cost;
  if (bi_cost >= 0) return bi_cost + (tri_row_exists ? static_cast<int>(lm_tri_backoff_) : 0);
  return static_cast<int>(lm_uni_cost_[cid]) + static_cast<int>(lm_uni_backoff_);
}

void Tdat2File::CharLmTopFollowups(
    uint16_t prev_prev,
    uint16_t prev,
    int max_results,
    std::vector<CharFollowupHit>& out) const {
  if (!valid_ || !has_char_lm_ || max_results <= 0 || prev == 0) return;
  const int32_t pid = LmCharId(prev);
  if (pid < 0) return;

  std::unordered_map<uint16_t, int> best;
  const uint32_t bi_lo = readU32(lm_bi_offsets_ + static_cast<size_t>(pid) * 4u);
  const uint32_t bi_hi = readU32(lm_bi_offsets_ + static_cast<size_t>(pid + 1) * 4u);
  for (uint32_t i = bi_lo; i < bi_hi; ++i) {
    const uint8_t* ptr = lm_bi_trans_ + static_cast<size_t>(i) * 3u;
    const uint16_t nid = static_cast<uint16_t>(ptr[0]) | (static_cast<uint16_t>(ptr[1]) << 8);
    if (nid < lm_vocab_size_) {
      const uint16_t cp = readU16(lm_vocab_ + static_cast<size_t>(nid) * 2u);
      best[cp] = static_cast<int>(ptr[2]);
    }
  }

  if (prev_prev != 0 && lm_tri_row_count_ > 0) {
    const int32_t ppid = LmCharId(prev_prev);
    if (ppid >= 0) {
      uint32_t r_lo = readU32(lm_tri_first_dir_ + static_cast<size_t>(ppid) * 4u);
      uint32_t r_hi = readU32(lm_tri_first_dir_ + static_cast<size_t>(ppid + 1) * 4u);
      while (r_lo < r_hi) {
        const uint32_t mid = (r_lo + r_hi) >> 1;
        const uint16_t v = readU16(lm_tri_id1_ + static_cast<size_t>(mid) * 2u);
        if (v == static_cast<uint16_t>(pid)) {
          const uint32_t blocks_n = (lm_tri_row_count_ + 15u) >> 4;
          const uint8_t* counts_arr = lm_tri_blocks_ + static_cast<size_t>(blocks_n) * 4u;
          uint32_t t_start = readU32(lm_tri_blocks_ + static_cast<size_t>(mid >> 4) * 4u);
          for (uint32_t j = (mid & ~15u); j < mid; ++j) t_start += counts_arr[j];
          const uint32_t t_end = t_start + counts_arr[mid];
          // Apply backoff penalty to bigram-only entries when trigram row exists
          for (auto& kv : best) kv.second += static_cast<int>(lm_tri_backoff_);
          for (uint32_t i = t_start; i < t_end; ++i) {
            const uint8_t* ptr = lm_tri_trans_ + static_cast<size_t>(i) * 3u;
            const uint16_t nid = static_cast<uint16_t>(ptr[0]) | (static_cast<uint16_t>(ptr[1]) << 8);
            if (nid < lm_vocab_size_) {
              const uint16_t cp = readU16(lm_vocab_ + static_cast<size_t>(nid) * 2u);
              best[cp] = static_cast<int>(ptr[2]);
            }
          }
          break;
        }
        if (v < static_cast<uint16_t>(pid)) r_lo = mid + 1;
        else r_hi = mid;
      }
    }
  }

  std::vector<CharFollowupHit> ranked;
  ranked.reserve(best.size());
  for (const auto& kv : best) {
    ranked.push_back(CharFollowupHit{kv.first, kv.second});
  }
  std::sort(ranked.begin(), ranked.end(), [](const CharFollowupHit& a, const CharFollowupHit& b) {
    if (a.cost_q6 != b.cost_q6) return a.cost_q6 < b.cost_q6;
    return a.codepoint < b.codepoint;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(ranked[i]);
}

void Tdat2File::ReadEnEntry(uint32_t idx, EnHit& hit) const {
  const uint8_t* ent = en_entries_ + static_cast<size_t>(idx) * 12u;
  const uint32_t code_off = readU32(ent + 0);
  const uint32_t text_off = readU32(ent + 4);
  const int16_t lf_q8 = readI16(ent + 8);
  const uint8_t flags = ent[11];
  hit.lower_code = readCStrBounded(en_string_pool_, en_string_pool_size_, code_off);
  hit.display_text = readCStrBounded(en_string_pool_, en_string_pool_size_, text_off);
  hit.log_freq = q8ToFloat(lf_q8) + priority_bias_;
  hit.flags = flags;
  hit.layer_id = layer_id_;
  hit.pinned = false;
}

void Tdat2File::LookupEnMixedPrefix(
    std::string_view prefix,
    int max_results,
    std::vector<EnHit>& out) const {
  if (!valid_ || !has_en_mixed_ || prefix.empty() || en_entry_count_ == 0 || max_results <= 0) return;
  const std::string p = toLowerAscii(prefix);
  const char c0 = p[0];
  const int slot = (c0 >= 'a' && c0 <= 'z') ? (c0 - 'a') : 26;
  const uint32_t lo = en_first_char_dir_[slot];
  const uint32_t hi = (slot < 26) ? en_first_char_dir_[slot + 1] : en_entry_count_;

  uint32_t l_idx = lo;
  uint32_t r_idx = hi;
  while (l_idx < r_idx) {
    const uint32_t mid = (l_idx + r_idx) >> 1;
    const uint32_t code_off = readU32(en_entries_ + static_cast<size_t>(mid) * 12u);
    const std::string cstr = readCStrBounded(en_string_pool_, en_string_pool_size_, code_off);
    if (cstr < p) l_idx = mid + 1;
    else r_idx = mid;
  }

  std::vector<EnHit> matches;
  for (uint32_t idx = l_idx; idx < hi && matches.size() < 256; ++idx) {
    EnHit hit;
    ReadEnEntry(idx, hit);
    if (hit.lower_code.size() < p.size() ||
        hit.lower_code.compare(0, p.size(), p) != 0) {
      break;
    }
    matches.push_back(std::move(hit));
  }

  std::sort(matches.begin(), matches.end(), [&](const EnHit& a, const EnHit& b) {
    const bool a_exact = (a.lower_code == p);
    const bool b_exact = (b.lower_code == p);
    if (a_exact != b_exact) return a_exact;
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    if (a.lower_code.size() != b.lower_code.size()) return a.lower_code.size() < b.lower_code.size();
    return a.display_text < b.display_text;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), matches.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(matches[i]));
}

void Tdat2File::LookupEnMixed14Key(
    std::string_view code14,
    int max_results,
    bool exact_len,
    std::vector<EnHit>& out) const {
  if (!valid_ || !has_en_mixed_ || code14.empty() || en_code14_count_ == 0 || max_results <= 0) return;
  const auto [k_val, k_mask] = PackCode14QueryU64(code14);
  if (k_val == 0) return;

  uint32_t lo = 0;
  uint32_t hi = en_code14_count_;
  while (lo < hi) {
    const uint32_t mid = (lo + hi) >> 1;
    const uint64_t v = readU64(en_code14_idx_ + static_cast<size_t>(mid) * 12u);
    if (v < k_val) lo = mid + 1;
    else hi = mid;
  }

  uint8_t q_digits[32];
  size_t q_len = 0;
  uint32_t exact_mask = 0;
  uint32_t exact_bits = 0;
  const bool parsed = ParseQueryCode(code14, q_digits, 32, &q_len, &exact_mask, &exact_bits);
  if (!parsed) q_len = code14.size();

  std::vector<EnHit> matches;
  for (uint32_t idx = lo; idx < en_code14_count_ && matches.size() < 128; ++idx) {
    const uint8_t* ref = en_code14_idx_ + static_cast<size_t>(idx) * 12u;
    const uint64_t v = readU64(ref + 0);
    if ((v & k_mask) != k_val) break;
    const uint32_t eidx = readU32(ref + 8);
    if (eidx >= en_entry_count_) continue;
    EnHit hit;
    ReadEnEntry(eidx, hit);
    const std::string alpha = extractLowerAlpha(hit.lower_code);
    if (alpha.size() < q_len) continue;
    if (exact_len && alpha.size() != q_len) continue;
    bool ok = true;
    if (exact_mask != 0) {
      const size_t lim = std::min<size_t>(q_len, 16);
      for (size_t i = 0; i < lim; ++i) {
        if ((exact_mask >> i) & 1u) {
          const uint32_t rb = IsRightLetter(alpha[i]) ? 1u : 0u;
          if (rb != ((exact_bits >> i) & 1u)) {
            ok = false;
            break;
          }
        }
      }
    }
    if (ok) matches.push_back(std::move(hit));
  }

  std::sort(matches.begin(), matches.end(), [&](const EnHit& a, const EnHit& b) {
    const bool a_exact = (extractLowerAlpha(a.lower_code).size() == q_len);
    const bool b_exact = (extractLowerAlpha(b.lower_code).size() == q_len);
    if (a_exact != b_exact) return a_exact;
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.display_text < b.display_text;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), matches.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(matches[i]));
}

// ============================================================================
// LayeredDatLexicon Implementation
// ============================================================================
LayeredDatLexicon::LayeredDatLexicon() {
  InitBuiltinXiaoheTables();
}

void LayeredDatLexicon::InitBuiltinXiaoheTables() {
  // Complete Xiaohe 2-letter code <-> standard Mandarin Pinyin mapping (423 entries)
  static const std::pair<const char*, const char*> kPairs[] = {
      {"aa","a"},{"ac","ao"},{"ad","ai"},{"ah","ang"},{"ai","ai"},{"aj","an"},{"an","an"},{"ao","ao"},
      {"ba","ba"},{"bb","bin"},{"bc","bao"},{"bd","bai"},{"bf","ben"},{"bg","beng"},{"bh","bang"},{"bi","bi"},
      {"bj","ban"},{"bk","bing"},{"bl","biang"},{"bm","bian"},{"bn","biao"},{"bo","bo"},{"bp","bie"},{"bu","bu"},
      {"bw","bei"},{"ca","ca"},{"cc","cao"},{"cd","cai"},{"ce","ce"},{"cf","cen"},{"cg","ceng"},{"ch","cang"},
      {"ci","ci"},{"cj","can"},{"co","cuo"},{"cr","cuan"},{"cs","cong"},{"cu","cu"},{"cv","cui"},{"cw","cei"},
      {"cy","cun"},{"cz","cou"},{"da","da"},{"dc","dao"},{"dd","dai"},{"de","de"},{"df","den"},{"dg","deng"},
      {"dh","dang"},{"di","di"},{"dj","dan"},{"dk","ding"},{"dm","dian"},{"dn","diao"},{"do","duo"},{"dp","die"},
      {"dq","diu"},{"dr","duan"},{"ds","dong"},{"du","du"},{"dv","dui"},{"dw","dei"},{"dx","dia"},{"dy","dun"},
      {"dz","dou"},{"ee","e"},{"ef","en"},{"eg","eng"},{"ei","ei"},{"en","en"},{"er","er"},{"ew","ei"},
      {"fa","fa"},{"ff","fen"},{"fg","feng"},{"fh","fang"},{"fj","fan"},{"fn","fiao"},{"fo","fo"},{"fu","fu"},
      {"fw","fei"},{"fz","fou"},{"ga","ga"},{"gc","gao"},{"gd","gai"},{"ge","ge"},{"gf","gen"},{"gg","geng"},
      {"gh","gang"},{"gj","gan"},{"gk","guai"},{"gl","guang"},{"go","guo"},{"gr","guan"},{"gs","gong"},{"gu","gu"},
      {"gv","gui"},{"gw","gei"},{"gx","gua"},{"gy","gun"},{"gz","gou"},{"ha","ha"},{"hc","hao"},{"hd","hai"},
      {"he","he"},{"hf","hen"},{"hg","heng"},{"hh","hang"},{"hj","han"},{"hk","huai"},{"hl","huang"},{"ho","huo"},
      {"hr","huan"},{"hs","hong"},{"hu","hu"},{"hv","hui"},{"hw","hei"},{"hx","hua"},{"hy","hun"},{"hz","hou"},
      {"ia","cha"},{"ic","chao"},{"id","chai"},{"ie","che"},{"if","chen"},{"ig","cheng"},{"ih","chang"},{"ii","chi"},
      {"ij","chan"},{"ik","chuai"},{"il","chuang"},{"io","chuo"},{"ir","chuan"},{"is","chong"},{"iu","chu"},{"iv","chui"},
      {"ix","chua"},{"iy","chun"},{"iz","chou"},{"jb","jin"},{"ji","ji"},{"jk","jing"},{"jl","jiang"},{"jm","jian"},
      {"jn","jiao"},{"jp","jie"},{"jq","jiu"},{"jr","juan"},{"js","jiong"},{"jt","jue"},{"ju","ju"},{"jv","ju"},
      {"jx","jia"},{"jy","jun"},{"ka","ka"},{"kc","kao"},{"kd","kai"},{"ke","ke"},{"kf","ken"},{"kg","keng"},
      {"kh","kang"},{"kj","kan"},{"kk","kuai"},{"kl","kuang"},{"ko","kuo"},{"kr","kuan"},{"ks","kong"},{"ku","ku"},
      {"kv","kui"},{"kw","kei"},{"kx","kua"},{"ky","kun"},{"kz","kou"},{"la","la"},{"lb","lin"},{"lc","lao"},
      {"ld","lai"},{"le","le"},{"lg","leng"},{"lh","lang"},{"li","li"},{"lj","lan"},{"lk","ling"},{"ll","liang"},
      {"lm","lian"},{"ln","liao"},{"lo","luo"},{"lp","lie"},{"lq","liu"},{"lr","luan"},{"ls","long"},{"lt","lve"},
      {"lu","lu"},{"lv","lv"},{"lw","lei"},{"lx","lia"},{"ly","lun"},{"lz","lou"},{"ma","ma"},{"mb","min"},
      {"mc","mao"},{"md","mai"},{"me","me"},{"mf","men"},{"mg","meng"},{"mh","mang"},{"mi","mi"},{"mj","man"},
      {"mk","ming"},{"mm","mian"},{"mn","miao"},{"mo","mo"},{"mp","mie"},{"mq","miu"},{"mu","mu"},{"mw","mei"},
      {"mz","mou"},{"na","na"},{"nb","nin"},{"nc","nao"},{"nd","nai"},{"ne","ne"},{"nf","nen"},{"ng","neng"},
      {"nh","nang"},{"ni","ni"},{"nj","nan"},{"nk","ning"},{"nl","niang"},{"nm","nian"},{"nn","niao"},{"no","nuo"},
      {"np","nie"},{"nq","niu"},{"nr","nuan"},{"ns","nong"},{"nt","nve"},{"nu","nu"},{"nv","nv"},{"nw","nei"},
      {"nz","nou"},{"oo","o"},{"ou","ou"},{"oz","ou"},{"pa","pa"},{"pb","pin"},{"pc","pao"},{"pd","pai"},
      {"pf","pen"},{"pg","peng"},{"ph","pang"},{"pi","pi"},{"pj","pan"},{"pk","ping"},{"pm","pian"},{"pn","piao"},
      {"po","po"},{"pp","pie"},{"pu","pu"},{"pw","pei"},{"pz","pou"},{"qb","qin"},{"qi","qi"},{"qk","qing"},
      {"ql","qiang"},{"qm","qian"},{"qn","qiao"},{"qp","qie"},{"qq","qiu"},{"qr","quan"},{"qs","qiong"},{"qt","que"},
      {"qu","qu"},{"qv","qu"},{"qx","qia"},{"qy","qun"},{"rc","rao"},{"re","re"},{"rf","ren"},{"rg","reng"},
      {"rh","rang"},{"ri","ri"},{"rj","ran"},{"ro","ruo"},{"rr","ruan"},{"rs","rong"},{"ru","ru"},{"rv","rui"},
      {"rx","rua"},{"ry","run"},{"rz","rou"},{"sa","sa"},{"sc","sao"},{"sd","sai"},{"se","se"},{"sf","sen"},
      {"sg","seng"},{"sh","sang"},{"si","si"},{"sj","san"},{"so","suo"},{"sr","suan"},{"ss","song"},{"su","su"},
      {"sv","sui"},{"sy","sun"},{"sz","sou"},{"ta","ta"},{"tc","tao"},{"td","tai"},{"te","te"},{"tg","teng"},
      {"th","tang"},{"ti","ti"},{"tj","tan"},{"tk","ting"},{"tm","tian"},{"tn","tiao"},{"to","tuo"},{"tp","tie"},
      {"tr","tuan"},{"ts","tong"},{"tu","tu"},{"tv","tui"},{"tw","tei"},{"ty","tun"},{"tz","tou"},{"ua","sha"},
      {"uc","shao"},{"ud","shai"},{"ue","she"},{"uf","shen"},{"ug","sheng"},{"uh","shang"},{"ui","shi"},{"uj","shan"},
      {"uk","shuai"},{"ul","shuang"},{"uo","shuo"},{"ur","shuan"},{"uu","shu"},{"uv","shui"},{"uw","shei"},{"ux","shua"},
      {"uy","shun"},{"uz","shou"},{"va","zha"},{"vc","zhao"},{"vd","zhai"},{"ve","zhe"},{"vf","zhen"},{"vg","zheng"},
      {"vh","zhang"},{"vi","zhi"},{"vj","zhan"},{"vk","zhuai"},{"vl","zhuang"},{"vo","zhuo"},{"vr","zhuan"},{"vs","zhong"},
      {"vu","zhu"},{"vv","zhui"},{"vw","zhei"},{"vx","zhua"},{"vy","zhun"},{"vz","zhou"},{"wa","wa"},{"wd","wai"},
      {"wf","wen"},{"wg","weng"},{"wh","wang"},{"wj","wan"},{"wo","wo"},{"wu","wu"},{"ww","wei"},{"xb","xin"},
      {"xi","xi"},{"xk","xing"},{"xl","xiang"},{"xm","xian"},{"xn","xiao"},{"xp","xie"},{"xq","xiu"},{"xr","xuan"},
      {"xs","xiong"},{"xt","xue"},{"xu","xu"},{"xv","xu"},{"xx","xia"},{"xy","xun"},{"ya","ya"},{"yb","yin"},
      {"yc","yao"},{"ye","ye"},{"yh","yang"},{"yi","yi"},{"yj","yan"},{"yk","ying"},{"yo","yo"},{"yr","yuan"},
      {"ys","yong"},{"yt","yue"},{"yu","yu"},{"yv","yu"},{"yy","yun"},{"yz","you"},{"za","za"},{"zc","zao"},
      {"zd","zai"},{"ze","ze"},{"zf","zen"},{"zg","zeng"},{"zh","zang"},{"zi","zi"},{"zj","zan"},{"zo","zuo"},
      {"zr","zuan"},{"zs","zong"},{"zu","zu"},{"zv","zui"},{"zw","zei"},{"zy","zun"},{"zz","zou"},
  };
  xh_to_py_.reserve(512);
  py_to_xh_.reserve(512);
  // Iterate backwards for py_to_xh_ to match build_typeneo_dat_v2.py primary codes (e.g. ju over jv)
  const size_t n = sizeof(kPairs) / sizeof(kPairs[0]);
  for (size_t i = 0; i < n; ++i) {
    xh_to_py_[kPairs[i].first] = kPairs[i].second;
  }
  for (size_t i = n; i > 0; --i) {
    py_to_xh_[kPairs[i - 1].second] = kPairs[i - 1].first;
  }
  // Common alternate spellings
  py_to_xh_["lue"] = "lt";
  py_to_xh_["nue"] = "nt";
}

bool LayeredDatLexicon::InitBase(const std::string& base_tdat_path, std::string* error_out) {
  auto file = std::make_shared<Tdat2File>();
  if (!file->Open(base_tdat_path, error_out)) {
    return false;
  }
  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  base_layer_ = std::move(file);
  return true;
}

bool LayeredDatLexicon::MountDeltaShard(
    const std::string& shard_id,
    const std::string& delta_tdat_path,
    std::string* error_out) {
  if (shard_id.empty()) {
    if (error_out) *error_out = "Empty shard_id";
    return false;
  }
  // Open & verify outside write lock so readers never stall
  auto file = std::make_shared<Tdat2File>();
  if (!file->Open(delta_tdat_path, error_out)) {
    return false;
  }
  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  delta_shards_[shard_id] = std::move(file);
  RebuildDeltaTombstonesLocked();
  return true;
}

bool LayeredDatLexicon::UnmountDeltaShard(const std::string& shard_id) {
  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  const size_t erased = delta_shards_.erase(shard_id);
  if (erased > 0) {
    RebuildDeltaTombstonesLocked();
  }
  return erased > 0;
}

void LayeredDatLexicon::RebuildDeltaTombstonesLocked() {
  delta_tombstones_.clear();
  for (const auto& kv : delta_shards_) {
    if (kv.second) {
      for (const auto& t : kv.second->Tombstones()) {
        delta_tombstones_.insert(t);
      }
    }
  }
}

bool LayeredDatLexicon::IsBaseLoaded() const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  return base_layer_ != nullptr && base_layer_->IsValid();
}

std::string LayeredDatLexicon::PinyinToXiaohe(std::string_view syllable) const {
  const std::string low = toLowerAscii(syllable);
  auto it = py_to_xh_.find(low);
  if (it != py_to_xh_.end()) return it->second;
  // Already a valid 2-letter Xiaohe code?
  if (low.size() == 2 && xh_to_py_.find(low) != xh_to_py_.end()) return low;
  return "";
}

std::string LayeredDatLexicon::XiaoheToPinyin(std::string_view xh2) const {
  if (xh2.size() != 2) return "";
  const std::string low = toLowerAscii(xh2);
  auto it = xh_to_py_.find(low);
  return it != xh_to_py_.end() ? it->second : "";
}

std::string LayeredDatLexicon::ConvertPinyinSequenceToXiaohe(std::string_view space_pinyin) const {
  std::string out;
  size_t i = 0;
  const size_t n = space_pinyin.size();
  while (i < n) {
    while (i < n && (space_pinyin[i] == ' ' || space_pinyin[i] == '\'' || space_pinyin[i] == '\t')) ++i;
    if (i >= n) break;
    size_t j = i;
    while (j < n && space_pinyin[j] != ' ' && space_pinyin[j] != '\'' && space_pinyin[j] != '\t') ++j;
    const std::string xh = PinyinToXiaohe(space_pinyin.substr(i, j - i));
    if (xh.empty()) return "";
    out.append(xh);
    i = j;
  }
  return out;
}

std::string LayeredDatLexicon::ConvertXiaoheSequenceToPinyin(std::string_view xh_seq) const {
  std::string out;
  for (size_t i = 0; i + 1 < xh_seq.size(); i += 2) {
    const std::string py = XiaoheToPinyin(xh_seq.substr(i, 2));
    if (!py.empty()) {
      if (!out.empty()) out.push_back(' ');
      out.append(py);
    }
  }
  return out;
}

bool LayeredDatLexicon::UpsertUserEntry(
    const std::string& canonical_pinyin,
    const std::string& text,
    float log_boost,
    int flags) {
  if (text.empty()) return false;
  UserEntry entry;
  entry.canonical_pinyin = canonical_pinyin;
  entry.text = text;
  entry.log_boost = log_boost;
  entry.flags = static_cast<uint8_t>((flags & 0xFF) | kEntryIsUser);

  const std::string xh = ConvertPinyinSequenceToXiaohe(canonical_pinyin);
  if (!xh.empty() && xh.size() <= 16) {
    uint8_t digits[16];
    size_t dlen = 0;
    uint32_t mask = 0;
    uint32_t bits = 0;
    if (ParseQueryCode(xh, digits, 16, &dlen, &mask, &bits)) {
      entry.exact_xiaohe = xh;
      entry.code14 = DigitsToCode14(digits, dlen);
      entry.exact_bits = bits;
    }
  }
  const std::string low_raw = toLowerAscii(canonical_pinyin);
  if (!low_raw.empty()) {
    // Strip spaces for ascii/mixed lookup key (e.g. "deepseek" / "qwen3.5" / "c++")
    for (char c : low_raw) {
      if (c != ' ' && c != '\t') entry.lower_code.push_back(c);
    }
    if (entry.code14.empty()) {
      const std::string alpha = extractLowerAlpha(entry.lower_code);
      if (!alpha.empty() && alpha.size() <= 16) {
        uint8_t digits[16];
        size_t dlen = 0;
        uint32_t mask = 0;
        uint32_t bits = 0;
        if (ParseQueryCode(alpha, digits, 16, &dlen, &mask, &bits)) {
          entry.code14 = DigitsToCode14(digits, dlen);
          entry.exact_bits = bits;
        }
      }
    }
  }

  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  if (!entry.code14.empty()) {
    auto& vec = user_by_code14_[entry.code14];
    bool updated = false;
    for (auto& existing : vec) {
      if (existing.text == entry.text && existing.exact_xiaohe == entry.exact_xiaohe) {
        existing.log_boost = std::max(existing.log_boost, entry.log_boost);
        existing.flags |= entry.flags;
        updated = true;
        break;
      }
    }
    if (!updated) vec.push_back(entry);
  }
  if (!entry.lower_code.empty()) {
    auto& vec = user_by_lower_[entry.lower_code];
    bool updated = false;
    for (auto& existing : vec) {
      if (existing.text == entry.text) {
        existing.log_boost = std::max(existing.log_boost, entry.log_boost);
        existing.flags |= entry.flags;
        updated = true;
        break;
      }
    }
    if (!updated) vec.push_back(std::move(entry));
  }
  return true;
}

bool LayeredDatLexicon::DeleteUserEntry(
    const std::string& canonical_pinyin,
    const std::string& text) {
  if (text.empty()) return false;
  const std::string xh = ConvertPinyinSequenceToXiaohe(canonical_pinyin);
  std::string code14;
  if (!xh.empty() && xh.size() <= 16) {
    uint8_t digits[16];
    size_t dlen = 0;
    if (ParseQueryCode(xh, digits, 16, &dlen, nullptr, nullptr)) {
      code14 = DigitsToCode14(digits, dlen);
    }
  }
  std::string low_code;
  for (char c : toLowerAscii(canonical_pinyin)) {
    if (c != ' ' && c != '\t') low_code.push_back(c);
  }

  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  bool removed = false;
  auto eraseFromMap = [&](std::unordered_map<std::string, std::vector<UserEntry>>& m,
                          const std::string& key) {
    if (key.empty()) {
      for (auto it = m.begin(); it != m.end();) {
        auto& v = it->second;
        const size_t before = v.size();
        v.erase(std::remove_if(v.begin(), v.end(), [&](const UserEntry& e) { return e.text == text; }), v.end());
        if (v.size() != before) removed = true;
        if (v.empty()) it = m.erase(it);
        else ++it;
      }
    } else {
      auto it = m.find(key);
      if (it != m.end()) {
        auto& v = it->second;
        const size_t before = v.size();
        v.erase(std::remove_if(v.begin(), v.end(), [&](const UserEntry& e) { return e.text == text; }), v.end());
        if (v.size() != before) removed = true;
        if (v.empty()) m.erase(it);
      }
    }
  };
  eraseFromMap(user_by_code14_, code14);
  eraseFromMap(user_by_lower_, low_code);
  return removed;
}

bool LayeredDatLexicon::SetPinOrBlock(
    const std::string& canonical_pinyin,
    const std::string& text,
    int state) {
  if (text.empty()) return false;
  const std::string xh = ConvertPinyinSequenceToXiaohe(canonical_pinyin);
  std::string code14;
  if (!xh.empty() && xh.size() <= 16) {
    uint8_t digits[16];
    size_t dlen = 0;
    if (ParseQueryCode(xh, digits, 16, &dlen, nullptr, nullptr)) {
      code14 = DigitsToCode14(digits, dlen);
    }
  } else if (!canonical_pinyin.empty()) {
    // Allow direct 14-key or lowercase code as key too
    uint8_t digits[16];
    size_t dlen = 0;
    if (ParseQueryCode(canonical_pinyin, digits, 16, &dlen, nullptr, nullptr)) {
      code14 = DigitsToCode14(digits, dlen);
    }
  }

  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  const std::string key = code14 + "\t" + text;
  if (state == 0) {
    user_pin_block_.erase(key);
    if (code14.empty()) user_global_blocked_.erase(text);
  } else if (state > 0) {
    user_pin_block_[key] = 1;
    user_global_blocked_.erase(text);
    // Ensure a pinned entry is also searchable in user_by_code14_
    if (!code14.empty()) {
      auto& vec = user_by_code14_[code14];
      bool found = false;
      for (auto& e : vec) {
        if (e.text == text) {
          e.pin_state = 1;
          found = true;
          break;
        }
      }
      if (!found) {
        UserEntry ue;
        ue.canonical_pinyin = canonical_pinyin;
        ue.exact_xiaohe = xh;
        ue.code14 = code14;
        if (!xh.empty()) {
          uint8_t digits[16];
          size_t dlen = 0;
          uint32_t mask = 0;
          uint32_t bits = 0;
          if (ParseQueryCode(xh, digits, 16, &dlen, &mask, &bits)) {
            ue.exact_bits = bits;
          }
        }
        ue.text = text;
        ue.log_boost = 4.0f;
        ue.flags = kEntryIsUser | kEntryIsWord;
        ue.pin_state = 1;
        vec.push_back(std::move(ue));
      }
    }
  } else {
    user_pin_block_[key] = -1;
    if (code14.empty()) user_global_blocked_.insert(text);
  }
  return true;
}

void LayeredDatLexicon::ClearUserLayer() {
  std::unique_lock<std::shared_mutex> lk(rw_mutex_);
  user_by_code14_.clear();
  user_by_lower_.clear();
  user_pin_block_.clear();
  user_global_blocked_.clear();
}

bool LayeredDatLexicon::IsSuppressedLocked(
    std::string_view code14,
    const std::string& text,
    bool incognito) const {
  if (delta_tombstones_.find(text) != delta_tombstones_.end()) return true;
  if (incognito) return false;
  if (user_global_blocked_.find(text) != user_global_blocked_.end()) return true;
  if (!code14.empty()) {
    std::string key;
    key.reserve(code14.size() + 1 + text.size());
    key.append(code14.data(), code14.size());
    key.push_back('\t');
    key.append(text);
    auto it = user_pin_block_.find(key);
    if (it != user_pin_block_.end() && it->second < 0) return true;
  }
  return false;
}

int LayeredDatLexicon::GetPinStateLocked(
    std::string_view code14,
    const std::string& text,
    bool incognito) const {
  if (incognito) return 0;
  if (!code14.empty()) {
    std::string key;
    key.reserve(code14.size() + 1 + text.size());
    key.append(code14.data(), code14.size());
    key.push_back('\t');
    key.append(text);
    auto it = user_pin_block_.find(key);
    if (it != user_pin_block_.end()) return it->second;
  }
  auto git = user_pin_block_.find("\t" + text);
  if (git != user_pin_block_.end()) return git->second;
  return 0;
}

bool LayeredDatLexicon::IsWordSuppressed(
    std::string_view code14,
    const std::string& text,
    bool incognito) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  return IsSuppressedLocked(code14, text, incognito);
}

void LayeredDatLexicon::LookupPinnedForCode(
    std::string_view code,
    bool incognito,
    std::vector<WordHit>& out) const {
  if (incognito || code.empty()) return;
  uint8_t digits[16];
  size_t dlen = 0;
  uint32_t q_mask = 0;
  uint32_t q_bits = 0;
  if (!ParseQueryCode(code, digits, 16, &dlen, &q_mask, &q_bits)) return;
  const std::string c14 = DigitsToCode14(digits, dlen);

  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  auto it = user_by_code14_.find(c14);
  if (it == user_by_code14_.end()) return;
  for (const auto& ue : it->second) {
    if (!ue.exact_xiaohe.empty() && ((ue.exact_bits & q_mask) != q_bits)) continue;
    if (GetPinStateLocked(c14, ue.text, false) > 0) {
      WordHit h;
      h.utf8_word = ue.text;
      h.exact_xiaohe = ue.exact_xiaohe;
      h.log_freq = -4.0f + ue.log_boost;
      h.flags = ue.flags | kEntryIsUser;
      h.layer_id = kLayerUser;
      h.pinned = true;
      out.push_back(std::move(h));
    }
  }
}

void LayeredDatLexicon::LookupWords(
    std::string_view code,
    int max_results,
    bool incognito,
    std::vector<WordHit>& out) const {
  if (code.size() < 4 || (code.size() & 1u) != 0 || max_results <= 0) return;
  uint8_t digits[16];
  size_t dlen = 0;
  uint32_t q_mask = 0;
  uint32_t q_bits = 0;
  if (!ParseQueryCode(code, digits, 16, &dlen, &q_mask, &q_bits)) return;
  const std::string c14 = DigitsToCode14(digits, dlen);

  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  std::unordered_map<std::string, WordHit> merged;
  merged.reserve(static_cast<size_t>(max_results) * 2);

  auto absorb = [&](WordHit&& h) {
    if (h.layer_id < kLayerUser && IsSuppressedLocked(c14, h.utf8_word, incognito)) return;
    if (GetPinStateLocked(c14, h.utf8_word, incognito) > 0) h.pinned = true;
    std::string key = h.exact_xiaohe + "\t" + h.utf8_word;
    auto it = merged.find(key);
    if (it == merged.end()) {
      merged.emplace(std::move(key), std::move(h));
    } else {
      if (h.log_freq > it->second.log_freq) {
        it->second.log_freq = h.log_freq;
        it->second.layer_id = h.layer_id;
      }
      it->second.flags |= h.flags;
      it->second.pinned = it->second.pinned || h.pinned;
    }
  };

  if (base_layer_) {
    std::vector<WordHit> tmp;
    base_layer_->LookupWords(code, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  for (const auto& kv : delta_shards_) {
    if (!kv.second) continue;
    std::vector<WordHit> tmp;
    kv.second->LookupWords(code, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  if (!incognito) {
    auto it = user_by_code14_.find(c14);
    if (it != user_by_code14_.end()) {
      for (const auto& ue : it->second) {
        if (!ue.exact_xiaohe.empty() && ((ue.exact_bits & q_mask) != q_bits)) continue;
        if (GetPinStateLocked(c14, ue.text, false) < 0) continue;
        WordHit h;
        h.utf8_word = ue.text;
        h.exact_xiaohe = ue.exact_xiaohe;
        // User entries start around strong mid-high base prior + calibrated log_boost
        h.log_freq = -8.0f + ue.log_boost;
        h.flags = ue.flags | kEntryIsUser;
        h.layer_id = kLayerUser;
        h.pinned = (GetPinStateLocked(c14, ue.text, false) > 0);
        absorb(std::move(h));
      }
    }
  }

  std::vector<WordHit> ranked;
  ranked.reserve(merged.size());
  for (auto& kv : merged) ranked.push_back(std::move(kv.second));
  std::sort(ranked.begin(), ranked.end(), [](const WordHit& a, const WordHit& b) {
    if (a.pinned != b.pinned) return a.pinned;
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.utf8_word < b.utf8_word;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(ranked[i]));
}

void LayeredDatLexicon::LookupOddPrefix(
    std::string_view odd_code,
    int max_results,
    bool incognito,
    std::vector<WordHit>& out) const {
  if (odd_code.size() < 3 || (odd_code.size() & 1u) == 0 || max_results <= 0) return;
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  std::unordered_map<std::string, WordHit> merged;
  auto absorb = [&](WordHit&& h) {
    if (h.layer_id < kLayerUser && IsSuppressedLocked("", h.utf8_word, incognito)) return;
    auto it = merged.find(h.utf8_word);
    if (it == merged.end() || h.log_freq > it->second.log_freq) {
      merged[h.utf8_word] = std::move(h);
    }
  };
  if (base_layer_) {
    std::vector<WordHit> tmp;
    base_layer_->LookupOddPrefix(odd_code, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  for (const auto& kv : delta_shards_) {
    if (!kv.second) continue;
    std::vector<WordHit> tmp;
    kv.second->LookupOddPrefix(odd_code, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  std::vector<WordHit> ranked;
  ranked.reserve(merged.size());
  for (auto& kv : merged) ranked.push_back(std::move(kv.second));
  std::sort(ranked.begin(), ranked.end(), [](const WordHit& a, const WordHit& b) {
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.utf8_word < b.utf8_word;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(ranked[i]));
}

void LayeredDatLexicon::LookupSlotChars(
    char t0,
    char t1,
    int max_chars,
    bool incognito,
    std::vector<SlotCharHit>& out) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return;
  std::vector<SlotCharHit> raw;
  base_layer_->LookupSlotChars(t0, t1, max_chars + 8, raw);

  char code2[2] = {t0, t1};
  uint8_t d2[2];
  size_t dlen = 0;
  std::string c14;
  if (ParseQueryCode(std::string_view(code2, 2), d2, 2, &dlen, nullptr, nullptr)) {
    c14 = DigitsToCode14(d2, 2);
  }
  for (auto& h : raw) {
    if (IsSuppressedLocked(c14, h.utf8_char, incognito)) continue;
    if (GetPinStateLocked(c14, h.utf8_char, incognito) > 0) h.pinned = true;
    out.push_back(std::move(h));
    if (static_cast<int>(out.size()) >= max_chars) break;
  }
}

void LayeredDatLexicon::LookupOddSlotChars(
    char t0,
    int max_chars,
    std::vector<SlotCharHit>& out) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return;
  base_layer_->LookupOddSlotChars(t0, max_chars, out);
}

int LayeredDatLexicon::CharLmStepCost(uint16_t prev_prev, uint16_t prev, uint16_t curr) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return 80;
  return base_layer_->CharLmStepCost(prev_prev, prev, curr);
}

int LayeredDatLexicon::CharLmUnigramCost(uint16_t ch) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return 80;
  return base_layer_->CharLmUnigramCost(ch);
}

void LayeredDatLexicon::CharLmTopFollowups(
    uint16_t prev_prev,
    uint16_t prev,
    int max_results,
    std::vector<CharFollowupHit>& out) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return;
  base_layer_->CharLmTopFollowups(prev_prev, prev, max_results, out);
}

bool LayeredDatLexicon::LookupCharMaxFreq(uint32_t cp, float* out_log_freq) const {
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  if (!base_layer_) return false;
  return base_layer_->LookupCharMaxFreq(cp, out_log_freq, nullptr);
}

void LayeredDatLexicon::LookupEnMixedPrefix(
    std::string_view prefix,
    int max_results,
    bool incognito,
    std::vector<EnHit>& out) const {
  if (prefix.empty() || max_results <= 0) return;
  const std::string p = toLowerAscii(prefix);

  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  std::unordered_map<std::string, EnHit> merged;
  auto absorb = [&](EnHit&& h) {
    if (h.layer_id < kLayerUser && IsSuppressedLocked("", h.display_text, incognito)) return;
    std::string key = h.lower_code + "\t" + h.display_text;
    auto it = merged.find(key);
    if (it == merged.end() || h.log_freq > it->second.log_freq) {
      merged[key] = std::move(h);
    }
  };

  if (base_layer_) {
    std::vector<EnHit> tmp;
    base_layer_->LookupEnMixedPrefix(p, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  for (const auto& kv : delta_shards_) {
    if (!kv.second) continue;
    std::vector<EnHit> tmp;
    kv.second->LookupEnMixedPrefix(p, max_results, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  if (!incognito) {
    for (const auto& kv : user_by_lower_) {
      if (kv.first.size() >= p.size() && kv.first.compare(0, p.size(), p) == 0) {
        for (const auto& ue : kv.second) {
          if (GetPinStateLocked("", ue.text, false) < 0) continue;
          EnHit h;
          h.lower_code = ue.lower_code;
          h.display_text = ue.text;
          h.log_freq = -6.0f + ue.log_boost;
          h.flags = ue.flags | kEntryIsUser;
          h.layer_id = kLayerUser;
          h.pinned = (GetPinStateLocked("", ue.text, false) > 0);
          absorb(std::move(h));
        }
      }
    }
  }

  std::vector<EnHit> ranked;
  ranked.reserve(merged.size());
  for (auto& kv : merged) ranked.push_back(std::move(kv.second));
  std::sort(ranked.begin(), ranked.end(), [&](const EnHit& a, const EnHit& b) {
    if (a.pinned != b.pinned) return a.pinned;
    const bool a_exact = (a.lower_code == p);
    const bool b_exact = (b.lower_code == p);
    if (a_exact != b_exact) return a_exact;
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.display_text < b.display_text;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(ranked[i]));
}

void LayeredDatLexicon::LookupEnMixed14Key(
    std::string_view code14,
    int max_results,
    bool exact_len,
    bool incognito,
    std::vector<EnHit>& out) const {
  if (code14.empty() || max_results <= 0) return;
  std::shared_lock<std::shared_mutex> lk(rw_mutex_);
  std::unordered_map<std::string, EnHit> merged;
  auto absorb = [&](EnHit&& h) {
    if (h.layer_id < kLayerUser && IsSuppressedLocked("", h.display_text, incognito)) return;
    std::string key = h.lower_code + "\t" + h.display_text;
    auto it = merged.find(key);
    if (it == merged.end() || h.log_freq > it->second.log_freq) {
      merged[key] = std::move(h);
    }
  };
  if (base_layer_) {
    std::vector<EnHit> tmp;
    base_layer_->LookupEnMixed14Key(code14, max_results, exact_len, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  for (const auto& kv : delta_shards_) {
    if (!kv.second) continue;
    std::vector<EnHit> tmp;
    kv.second->LookupEnMixed14Key(code14, max_results, exact_len, tmp);
    for (auto& h : tmp) absorb(std::move(h));
  }
  std::vector<EnHit> ranked;
  ranked.reserve(merged.size());
  for (auto& kv : merged) ranked.push_back(std::move(kv.second));
  std::sort(ranked.begin(), ranked.end(), [](const EnHit& a, const EnHit& b) {
    if (a.log_freq != b.log_freq) return a.log_freq > b.log_freq;
    return a.display_text < b.display_text;
  });
  const size_t keep = std::min(static_cast<size_t>(max_results), ranked.size());
  for (size_t i = 0; i < keep; ++i) out.push_back(std::move(ranked[i]));
}

}  // namespace typeneo::v2
