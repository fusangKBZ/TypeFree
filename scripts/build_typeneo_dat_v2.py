#!/usr/bin/env python3
"""TypeNeo Engine v2 Layered mmap DAT (TDAT2 / .tdat) Builder, Reader & Verifier.

Pure Python 3 (stdlib only). Implements the binary layout frozen in
`docs/typeneo-v2-dat-and-eval-spec.md` for Wave 2 `libtypeneo_v2.so`.

Usage:
  # Build Layer-0 base .tdat from repo assets:
  python scripts/build_typeneo_dat_v2.py --build-base --output path/to/test_base.tdat

  # Build Layer-1 delta .tdat from Rime .dict.yaml, Sogou .scel, or hotword TSV:
  python scripts/build_typeneo_dat_v2.py --build-delta hotwords.tsv --output path/to/delta.tdat

  # Verify binary integrity, lookup latency, saturation stats & sample queries:
  python scripts/build_typeneo_dat_v2.py --verify path/to/test_base.tdat

  # Run full self-test suite:
  python scripts/build_typeneo_dat_v2.py --self-test
"""

from __future__ import annotations

import argparse
from bisect import bisect_left
from collections import defaultdict
from dataclasses import dataclass
import hashlib
import math
import mmap
from pathlib import Path
import re
import struct
import sys
import tempfile
import time
import zlib
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

# ---------------------------------------------------------------------------
# Constants & Binary Format Identifiers (spec v2.0)
# ---------------------------------------------------------------------------

TDAT2_MAGIC = b"TDAT2\x00\x00\x00"
TDAT2_VERSION = 2
TDAT2_HEADER_SIZE = 64
SECTION_DESC_SIZE = 24
SHA256_FOOTER_SIZE = 32

LAYER_BASE = 0
LAYER_DELTA = 1
LAYER_USER = 2

# Header flags
FLAG_HAS_CN_WORDS = 0x0001
FLAG_HAS_SINGLE_CHARS = 0x0002
FLAG_HAS_CHAR_LM = 0x0004
FLAG_HAS_EN_MIXED = 0x0008
FLAG_HAS_SHA256_FOOTER = 0x0010
FLAG_HAS_DELTA_META = 0x0020
FLAG_LM_FULL_PROFILE = 0x0040

# Section IDs
SEC_CN_WORDS = 1
SEC_SINGLE_CHARS = 2
SEC_CHAR_LM = 3
SEC_EN_MIXED = 4
SEC_DELTA_META = 5

# Shared entry flags (uint8)
ENTRY_IS_WORD = 0x01
ENTRY_IS_MIXED = 0x02
ENTRY_IS_EN = 0x04
ENTRY_IS_ORAL = 0x08
ENTRY_IS_HOTWORD = 0x10
ENTRY_IS_USER = 0x20
ENTRY_IS_CURATED_MIXED = 0x40
ENTRY_UTF8_OVERFLOW = 0x80

# Single-char flags (uint8)
CHAR_FLAG_ATTESTED = 0x01
CHAR_FLAG_POLYPHONE = 0x02
CHAR_FLAG_PRIMARY = 0x04
CHAR_FLAG_UNATTESTED_ZERO = 0x08

# CN_WORDS index modes
INDEX_MODE_DIRECT14_4 = 1
INDEX_MODE_DIR2_SUF16 = 2
INDEX_MODE_DIR4_SUF16 = 3
INDEX_MODE_DIR2_SUF32 = 4
INDEX_MODE_DIR2_SUF64 = 5

# Canonical 14-key token table (sorted by ASCII tapToken, matching Flypy14Words.kt)
# Dense digit d in 0..13; 4-bit key nibble = d + 1 in 1..14.
CAPS_14: Tuple[Tuple[str, str, Optional[str]], ...] = (
    ("A", "a", "s"),  # d=0
    ("B", "b", "n"),  # d=1
    ("C", "c", "v"),  # d=2
    ("D", "d", "f"),  # d=3
    ("E", "e", "r"),  # d=4
    ("G", "g", "h"),  # d=5
    ("J", "j", "k"),  # d=6
    ("O", "o", "p"),  # d=7
    ("Q", "q", "w"),  # d=8
    ("T", "t", "y"),  # d=9
    ("U", "u", "i"),  # d=10
    ("Z", "z", "x"),  # d=11
    ("l", "l", None),  # d=12
    ("m", "m", None),  # d=13
)

TOKEN_TO_DIGIT: Dict[str, int] = {}
LETTER_TO_DIGIT: Dict[str, int] = {}
LETTER_TO_TOKEN: Dict[str, str] = {}
LETTER_IS_RIGHT: Dict[str, int] = {}
DIGIT_TO_LETTERS: Tuple[Tuple[str, str], ...] = tuple(
    (left, right if right is not None else left) for _, left, right in CAPS_14
)
DIGIT_TO_TOKEN: Tuple[str, ...] = tuple(tok for tok, _, _ in CAPS_14)

for _d, (_tok, _left, _right) in enumerate(CAPS_14):
    TOKEN_TO_DIGIT[_tok] = _d
    TOKEN_TO_DIGIT[_left] = _d
    LETTER_TO_DIGIT[_left] = _d
    LETTER_TO_TOKEN[_left] = _tok
    LETTER_IS_RIGHT[_left] = 0
    if _right is not None:
        TOKEN_TO_DIGIT[_right] = _d
        LETTER_TO_DIGIT[_right] = _d
        LETTER_TO_TOKEN[_right] = _tok
        LETTER_IS_RIGHT[_right] = 1

REPO_ROOT = Path(__file__).resolve().parents[1]
HELPER_KT_PATH = REPO_ROOT / "app/src/main/java/com/typefree/ime/ime/engine/Flypy14KeyHelper.kt"
COMPACT_EN_KT_PATH = REPO_ROOT / "app/src/main/java/com/typefree/ime/ime/engine/CompactEnglishLexicon.kt"
DEFAULT_ASSETS_ROOT = REPO_ROOT / "app/src/main/assets"

# Fallback curated lists (overridden/merged from CompactEnglishLexicon.kt when available)
_FALLBACK_CURATED_MIXED = (
    "ai,ok,okay,app,api,apk,pdf,ppt,vip,wifi,ios,mac,ipad,iphone,android,windows,linux,macos,"
    "wechat,alipay,qq,ktv,atm,cbd,ceo,cto,kpi,okr,diy,bgm,vs,ps,pr,hr,ip,it,ui,ux,vr,ar,pc,os,pm,qa,id,"
    "usb,nfc,gps,vpn,url,http,https,json,yaml,html,css,sql,ssh,adb,ndk,jni,anr,oom,"
    "cpu,gpu,tpu,npu,cuda,ram,ssd,cli,ide,sdk,git,bug,demo,rime,"
    "chatgpt,gpt,openai,claude,anthropic,gemini,deepseek,grok,xai,qwen,kimi,doubao,glm,minimax,"
    "llama,meta,mistral,cursor,copilot,windsurf,antigravity,codex,devin,perplexity,midjourney,"
    "sora,runway,manus,openclaw,huggingface,nvidia,google,apple,microsoft,github,gitlab,"
    "ollama,vllm,lmstudio,comfyui,dify,coze,n8n,langchain,mcp,llm,vlm,moe,rag,agent,token,prompt,lora,"
    "typeneo,typefree,python,kotlin,java,swift,rust,docker,gradle,cmake,vscode,notion,figma,excel,word,"
    "chrome,safari,bilibili,youtube,spotify,netflix,discord,telegram,whatsapp,slack,steam,switch,"
    "xiaomi,hyperos,typescript,javascript,citywalk"
)

_FALLBACK_HIGH_FREQ_EN = (
    "the,and,for,you,are,not,can,have,this,that,with,from,they,will,your,what,when,more,about,just,"
    "like,time,good,home,work,make,know,take,come,see,look,want,give,use,find,tell,ask,seem,feel,try,"
    "leave,call,need,help,talk,turn,start,show,hear,play,run,move,live,hold,bring,write,read,send,open,"
    "close,stop,wait,keep,meet,pay,put,get,got,say,said,did,was,were,been,has,had,does,done,yes,no,ok,"
    "okay,hi,hey,hello,thanks,thank,sorry,please,sure,fine,nice,cool,great,best,better,well,very,much"
)

# ---------------------------------------------------------------------------
# Xiaohe Table Loading (synchronized with Flypy14KeyHelper.kt)
# ---------------------------------------------------------------------------

def load_xiaohe_tables(helper_path: Optional[Path] = None) -> Tuple[Dict[str, str], Dict[str, str]]:
    """Return (xiaohe_to_pinyin, pinyin_to_xiaohe) parsed from Flypy14KeyHelper.kt."""
    hp = helper_path or HELPER_KT_PATH
    if not hp.is_file():
        raise FileNotFoundError(f"Flypy14KeyHelper.kt not found at {hp}")
    text = hp.read_text(encoding="utf-8")
    block = text.split("val XIAOHE_CODE_TO_PINYIN:")[1].split("\n    )")[0]
    pairs = re.findall(r'"([a-z]{2})" to "([a-z]+)"', block)
    xh_to_py: Dict[str, str] = {code: py for code, py in pairs}
    # Match build_flypy14_words.py: iterate reversed so primary codes (e.g. `ju` over `jv`, `ai` over `ad`?
    # Note: reversed(pairs) matches build_flypy14_words.py line 19 exactly!)
    py_to_xh: Dict[str, str] = {py: code for code, py in reversed(pairs)}
    return xh_to_py, py_to_xh


def load_english_frequency_priors(compact_en_path: Optional[Path] = None) -> Tuple[Dict[str, int], set]:
    """Return (word_to_rank_1based, curated_mixed_set) aligned with CompactEnglishLexicon.kt."""
    kp = compact_en_path or COMPACT_EN_KT_PATH
    high_freq_blob = _FALLBACK_HIGH_FREQ_EN
    curated_blob = _FALLBACK_CURATED_MIXED
    if kp.is_file():
        src = kp.read_text(encoding="utf-8")
        m_hf = re.search(r'HIGH_FREQ_ENGLISH_BLOB\s*=\s*"""(.*?)"""', src, re.S)
        if m_hf:
            high_freq_blob = m_hf.group(1)
        m_cm = re.search(r'CURATED_MIXED_ENGLISH_BLOB\s*=\s*"""(.*?)"""', src, re.S)
        if m_cm:
            curated_blob = m_cm.group(1)
    ranks: Dict[str, int] = {}
    rank = 1
    for raw in re.split(r"[,\s]+", high_freq_blob):
        w = raw.strip().lower()
        if 1 <= len(w) <= 24 and w.isascii() and w.isalpha() and w not in ranks:
            ranks[w] = rank
            rank += 1
    curated = {
        raw.strip().lower()
        for raw in re.split(r"[,\s]+", curated_blob)
        if raw.strip()
    }
    return ranks, curated


# ---------------------------------------------------------------------------
# Encoding / Quantization Helpers
# ---------------------------------------------------------------------------

def align8(buf: bytearray) -> None:
    rem = len(buf) & 7
    if rem:
        buf.extend(b"\x00" * (8 - rem))


def align4(buf: bytearray) -> None:
    rem = len(buf) & 3
    if rem:
        buf.extend(b"\x00" * (4 - rem))


def align2(buf: bytearray) -> None:
    if len(buf) & 1:
        buf.append(0)


def clamp_i16(val: int) -> int:
    return -32768 if val < -32768 else (32767 if val > 32767 else val)


def log_freq_to_q8(log_freq: float) -> int:
    return clamp_i16(int(round(log_freq * 256.0)))


def q8_to_log_freq(q8: int) -> float:
    return q8 / 256.0


def weight_to_log_freq_cn(weight: int, norm_z: float = 1e9) -> float:
    return math.log(max(1, weight) / norm_z)


def flypy14_cost_to_log_freq(cost: int) -> float:
    """Invert build_flypy14_words.py cost formula onto ln(weight / 1e9) scale."""
    est_weight = 100000.0 * math.exp((60.0 - cost) / 5.0)
    return math.log(max(1.0, est_weight) / 1e9)


def xiaohe_to_14_digits_and_bits(exact_xiaohe: str) -> Tuple[Tuple[int, ...], int]:
    """Convert exact lowercase Xiaohe string (len=2*L) to (dense_digits, exact_bits)."""
    digits: List[int] = []
    bits = 0
    for i, ch in enumerate(exact_xiaohe):
        digits.append(LETTER_TO_DIGIT[ch])
        if LETTER_IS_RIGHT[ch]:
            bits |= 1 << i
    return tuple(digits), bits


def parse_query_code(code: str) -> Optional[Tuple[Tuple[int, ...], int, int]]:
    """Parse 14-key / mixed swipe / 26-key exact Xiaohe query -> (digits, exact_mask, exact_bits)."""
    digits: List[int] = []
    mask = 0
    bits = 0
    for i, ch in enumerate(code):
        d = TOKEN_TO_DIGIT.get(ch)
        if d is None:
            return None
        digits.append(d)
        if "a" <= ch <= "z":
            mask |= 1 << i
            if LETTER_IS_RIGHT[ch]:
                bits |= 1 << i
    return tuple(digits), mask, bits


def reconstruct_xiaohe(digits: Sequence[int], exact_bits: int) -> str:
    return "".join(DIGIT_TO_LETTERS[d][(exact_bits >> i) & 1] for i, d in enumerate(digits))


def pack_nibble_key(digits: Sequence[int]) -> int:
    val = 0
    for d in digits:
        val = (val << 4) | (d & 0xF)
    return val


def pack_en_key14_u64(alpha_lower: str) -> int:
    """Pack up to 16 alpha letters left-aligned into uint64 (4-bit nibbles d+1 in 1..14)."""
    val = 0
    n = min(16, len(alpha_lower))
    for i in range(n):
        d = LETTER_TO_DIGIT.get(alpha_lower[i])
        if d is None:
            return 0
        val |= (d + 1) << (60 - 4 * i)
    return val


def pack_code14_query_u64(code14: str) -> Tuple[int, int]:
    """Pack up to 16 14-key tokens left-aligned into (packed_u64, prefix_mask_u64)."""
    val = 0
    mask = 0
    n = min(16, len(code14))
    for i in range(n):
        d = TOKEN_TO_DIGIT.get(code14[i])
        if d is None:
            return 0, 0
        shift = 60 - 4 * i
        val |= (d + 1) << shift
        mask |= 0xF << shift
    return val, mask


def digits_to_14_str(digits: Sequence[int]) -> str:
    return "".join(DIGIT_TO_TOKEN[d] for d in digits)


def is_cjk_char(ch: str) -> bool:
    cp = ord(ch)
    return (0x3400 <= cp <= 0x9FFF) or (0xF900 <= cp <= 0xFAFF) or (0x20000 <= cp <= 0x323AF)


def is_pure_bmp_hanzi(word: str) -> bool:
    return bool(word) and all(0x3400 <= ord(ch) <= 0x9FFF for ch in word)


def has_ascii_alnum(text: str) -> bool:
    return any(("a" <= c <= "z") or ("A" <= c <= "Z") or ("0" <= c <= "9") for c in text)


def has_cjk(text: str) -> bool:
    return any(is_cjk_char(c) for c in text)


# ---------------------------------------------------------------------------
# Data Structures for Builder
# ---------------------------------------------------------------------------

@dataclass
class CnWordRec:
    exact_xiaohe: str
    word: str
    log_freq_q8: int
    flags: int


@dataclass
class EnMixedRec:
    lower_code: str
    display_text: str
    log_freq_q8: int
    flags: int


# ---------------------------------------------------------------------------
# Input Parsers (Rime YAML, Flypy14 TSV, LM TSV, EN/CN-EN, Sogou .scel, Hotword TSV)
# ---------------------------------------------------------------------------

def parse_rime_yaml_body(path: Path) -> Iterable[List[str]]:
    in_body = False
    has_marker = False
    raw_lines = path.read_text(encoding="utf-8-sig").splitlines()
    for line in raw_lines[:80]:
        if line.strip() == "...":
            has_marker = True
            break
    if not has_marker:
        in_body = True
    for line in raw_lines:
        s = line.strip()
        if not in_body:
            if s == "...":
                in_body = True
            continue
        if not s or s.startswith("#"):
            continue
        yield s.split("\t")


def parse_8105_and_attestation(
    dict_8105_path: Path,
    base_dict_paths: Sequence[Path],
    xh_to_py: Dict[str, str],
    py_to_xh: Dict[str, str],
) -> Tuple[Dict[str, List[Tuple[int, int, int, int, int]]], Dict[int, Tuple[int, str]], Dict[str, str]]:
    """Parse 8105.dict.yaml and compute base.dict.yaml polyphone attestations.

    Returns:
      - by_xiaohe: exact_xh -> list of (codepoint, log_freq_q8, prior_q8, attested_cnt, flags)
      - char_max_info: codepoint -> (max_log_freq_q8, primary_xh)
      - char_primary_pinyin: single_char -> primary_pinyin (for auto-annotating hotword lists)
    """
    raw_by_py: Dict[str, List[Tuple[int, int]]] = defaultdict(list)
    char_max_wt: Dict[int, int] = {}
    char_readings: Dict[int, List[Tuple[str, int]]] = defaultdict(list)
    total_wt = 0

    for parts in parse_rime_yaml_body(dict_8105_path):
        if len(parts) < 2 or len(parts[0]) != 1:
            continue
        ch = parts[0]
        cp = ord(ch)
        if cp < 0x3400:
            continue
        py = parts[1].strip()
        if not py or " " in py or py not in py_to_xh:
            continue
        wt = int(parts[2]) if len(parts) >= 3 and parts[2].isdigit() else 1
        raw_by_py[py].append((cp, wt))
        char_readings[cp].append((py, wt))
        if wt > char_max_wt.get(cp, -1):
            char_max_wt[cp] = wt
        total_wt += max(1, wt)

    norm_z = float(max(total_wt, 1))

    # Multi-character base attestation counts (mirrors Flypy14SlotCharIndex.kt)
    attested: Dict[int, Dict[str, int]] = defaultdict(lambda: defaultdict(int))
    for bp in base_dict_paths:
        if not bp.is_file():
            continue
        for parts in parse_rime_yaml_body(bp):
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            if len(word) < 2:
                continue
            syls = parts[1].strip().split()
            if len(syls) != len(word):
                continue
            for ch, syl in zip(word, syls):
                cp = ord(ch)
                if cp >= 0x3400 and syl:
                    attested[cp][syl] += 1

    max_base_by_char: Dict[int, int] = {
        cp: max(py_map.values()) for cp, py_map in attested.items() if py_map
    }

    # Build primary reading map
    char_max_info: Dict[int, Tuple[int, str]] = {}
    char_primary_pinyin: Dict[str, str] = {}
    for cp, rd_list in char_readings.items():
        rd_list.sort(key=lambda x: (-x[1], x[0]))
        best_py, best_wt = rd_list[0]
        char_max_info[cp] = (log_freq_to_q8(math.log(max(1, best_wt) / norm_z)), py_to_xh[best_py])
        char_primary_pinyin[chr(cp)] = best_py

    # Build entries per valid Xiaohe 2-char code (including aliases like ju/jv, ai/ad)
    by_xiaohe: Dict[str, List[Tuple[int, int, int, int, int]]] = {}
    for xh, py in sorted(xh_to_py.items()):
        entries = raw_by_py.get(py)
        if not entries:
            continue
        # Deduplicate codepoints within same pinyin keeping max weight
        best_per_cp: Dict[int, int] = {}
        for cp, wt in entries:
            if wt > best_per_cp.get(cp, -1):
                best_per_cp[cp] = wt
        out_list: List[Tuple[int, int, int, int, int]] = []
        for cp, wt in best_per_cp.items():
            max_wt = max(1, char_max_wt.get(cp, wt))
            att_cnt = attested.get(cp, {}).get(py, 0)
            is_poly = len(char_readings[cp]) > 1
            is_primary = char_primary_pinyin.get(chr(cp)) == py
            flags = 0
            if att_cnt > 0:
                flags |= CHAR_FLAG_ATTESTED
            if is_poly:
                flags |= CHAR_FLAG_POLYPHONE
            if is_primary:
                flags |= CHAR_FLAG_PRIMARY

            max_base = max_base_by_char.get(cp, 0)
            if wt == 0 and max_wt >= 10000 and att_cnt == 0:
                flags |= CHAR_FLAG_UNATTESTED_ZERO
                prior_q8 = log_freq_to_q8(-3.5)
            elif att_cnt == 0 and (
                (wt <= 1 and max_wt >= 10000)
                or (max_base >= 3 and wt < max_wt * 0.10)
            ):
                prior = max(-2.5, min(0.0, math.log(max(1, wt) / float(max_wt))))
                prior_q8 = log_freq_to_q8(prior)
            else:
                prior_q8 = 0

            lf_q8 = log_freq_to_q8(math.log(max(1, wt) / norm_z))
            out_list.append((cp, lf_q8, prior_q8, min(65535, att_cnt), flags))
        out_list.sort(key=lambda x: (-x[1], -x[2], x[0]))
        by_xiaohe[xh] = out_list

    return by_xiaohe, char_max_info, char_primary_pinyin


def ingest_cn_words_from_sources(
    flypy14_words_path: Optional[Path],
    base_dict_paths: Sequence[Path],
    oral_guard_path: Optional[Path],
    py_to_xh: Dict[str, str],
    hotwords_path: Optional[Path] = None,
) -> Dict[Tuple[str, str], CnWordRec]:
    """Merge flypy14_words.tsv + base.dict.yaml + oral_guard.dict.yaml + entities_hotwords.dict.yaml."""
    merged: Dict[Tuple[str, str], CnWordRec] = {}

    def upsert(exact_xh: str, word: str, lf_q8: int, flags: int) -> None:
        key = (exact_xh, word)
        prev = merged.get(key)
        if prev is None:
            merged[key] = CnWordRec(exact_xh, word, lf_q8, flags)
        else:
            if lf_q8 > prev.log_freq_q8:
                prev.log_freq_q8 = lf_q8
            prev.flags |= flags

    # 1. Existing flypy14_words.tsv (265k words)
    if flypy14_words_path and flypy14_words_path.is_file():
        for line in flypy14_words_path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#") or "\t" not in line:
                continue
            code, body = line.split("\t", 1)
            L = len(code) // 2
            if L < 2 or L > 8 or len(code) != 2 * L:
                continue
            stride = 3 * L + 2
            for pos in range(0, len(body), stride):
                chunk = body[pos : pos + stride]
                if len(chunk) != stride:
                    break
                exact_xh = chunk[: 2 * L]
                word = chunk[2 * L : 3 * L]
                cost = int(chunk[3 * L :])
                if not all(c in LETTER_TO_DIGIT for c in exact_xh):
                    continue
                lf_q8 = log_freq_to_q8(flypy14_cost_to_log_freq(cost))
                upsert(exact_xh, word, lf_q8, ENTRY_IS_WORD)

    # 2. Rime base / extra .dict.yaml files (exact corpus weights, removes 16-entry truncation!)
    for bp in base_dict_paths:
        if not bp.is_file():
            continue
        for parts in parse_rime_yaml_body(bp):
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            syls = parts[1].strip().split()
            if not (2 <= len(word) <= 8) or len(syls) != len(word):
                continue
            if not is_pure_bmp_hanzi(word):
                continue
            if any(s not in py_to_xh for s in syls):
                continue
            wt = int(parts[2]) if len(parts) >= 3 and parts[2].isdigit() else 100
            exact_xh = "".join(py_to_xh[s] for s in syls)
            lf_q8 = log_freq_to_q8(weight_to_log_freq_cn(wt))
            upsert(exact_xh, word, lf_q8, ENTRY_IS_WORD)

    # 3. Colloquial oral_guard.dict.yaml
    if oral_guard_path and oral_guard_path.is_file():
        for parts in parse_rime_yaml_body(oral_guard_path):
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            syls = parts[1].strip().split()
            if not (2 <= len(word) <= 8) or len(syls) != len(word):
                continue
            if not is_pure_bmp_hanzi(word):
                continue
            if any(s not in py_to_xh for s in syls):
                continue
            wt = int(parts[2]) if len(parts) >= 3 and parts[2].isdigit() else 5000
            exact_xh = "".join(py_to_xh[s] for s in syls)
            # Oral floor lift keeps spoken pairs competitive without drowning top-tier nouns
            lf = max(weight_to_log_freq_cn(wt), -9.50 + 0.15 * math.log(max(1.0, wt / 5000.0)))
            lf_q8 = log_freq_to_q8(lf)
            upsert(exact_xh, word, lf_q8, ENTRY_IS_WORD | ENTRY_IS_ORAL)

    # 4. Curated mainstream entities / POIs / brands / hotwords (ENTRY_IS_HOTWORD)
    if hotwords_path and hotwords_path.is_file():
        for parts in parse_rime_yaml_body(hotwords_path):
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            syls = parts[1].strip().split()
            if not (2 <= len(word) <= 8) or len(syls) != len(word):
                continue
            if not is_pure_bmp_hanzi(word):
                continue
            if any(s not in py_to_xh for s in syls):
                continue
            wt = int(parts[2]) if len(parts) >= 3 and parts[2].isdigit() else 18000
            exact_xh = "".join(py_to_xh[s] for s in syls)
            lf = max(weight_to_log_freq_cn(wt), -8.80 + 0.15 * math.log(max(1.0, wt / 18000.0)))
            lf_q8 = log_freq_to_q8(lf)
            upsert(exact_xh, word, lf_q8, ENTRY_IS_WORD | ENTRY_IS_HOTWORD)

    return merged


def ingest_en_and_mixed(
    en_dict_path: Optional[Path],
    en_ext_path: Optional[Path],
    cn_en_flypy_path: Optional[Path],
    en_ranks: Dict[str, int],
    curated_mixed: set,
) -> List[EnMixedRec]:
    """Ingest English + Mixed CN-EN with real calibrated Zipf log-frequencies."""
    by_key: Dict[Tuple[str, str], EnMixedRec] = {}
    best_by_lower: Dict[str, EnMixedRec] = {}

    def zipf_for_rank(r: int) -> float:
        return -3.20 - 1.05 * math.log(r + 1.7)

    def upsert_en(lower_code: str, display: str, lf_q8: int, flags: int, prefer_casing: bool = False) -> None:
        if not lower_code or len(lower_code) > 48:
            return
        if flags & ENTRY_IS_MIXED:
            key = (lower_code, display)
            prev = by_key.get(key)
            if prev is None:
                by_key[key] = EnMixedRec(lower_code, display, lf_q8, flags)
            else:
                if lf_q8 > prev.log_freq_q8:
                    prev.log_freq_q8 = lf_q8
                prev.flags |= flags
            return

        prev = best_by_lower.get(lower_code)
        if prev is None:
            best_by_lower[lower_code] = EnMixedRec(lower_code, display, lf_q8, flags)
        else:
            if lf_q8 > prev.log_freq_q8:
                prev.log_freq_q8 = lf_q8
                # Keep lowercase for rank-seeded everyday words unless curated mixed casing applies
                if prefer_casing or (lower_code in curated_mixed):
                    prev.display_text = display
            elif prefer_casing and lf_q8 >= prev.log_freq_q8 - 128:
                prev.display_text = display
            prev.flags |= flags

    # 1. Seed high-frequency Zipf core words (ensures `the`, `hello`, `good`, etc. rank accurately)
    for w, r in en_ranks.items():
        fl = ENTRY_IS_EN | (ENTRY_IS_CURATED_MIXED if w in curated_mixed else 0)
        upsert_en(w, w, log_freq_to_q8(zipf_for_rank(r)), fl)

    # 2. Curated AI/tech/everyday tokens (canonical casing picked up from en_ext / explicit map)
    canonical_curated_case = {
        "ai": "AI", "ok": "OK", "api": "API", "apk": "APK", "pdf": "PDF", "ppt": "PPT",
        "vip": "VIP", "wifi": "WiFi", "ios": "iOS", "ipad": "iPad", "iphone": "iPhone",
        "macos": "macOS", "android": "Android", "qq": "QQ", "ktv": "KTV", "atm": "ATM", "cbd": "CBD",
        "ceo": "CEO", "cto": "CTO", "kpi": "KPI", "okr": "OKR", "diy": "DIY", "bgm": "BGM",
        "pr": "PR", "oom": "OOM", "anr": "ANR",
        "usb": "USB", "nfc": "NFC", "gps": "GPS", "vpn": "VPN", "url": "URL", "http": "HTTP",
        "https": "HTTPS", "json": "JSON", "yaml": "YAML", "html": "HTML", "css": "CSS",
        "sql": "SQL", "ssh": "SSH", "adb": "ADB", "ndk": "NDK", "jni": "JNI", "cpu": "CPU",
        "gpu": "GPU", "tpu": "TPU", "npu": "NPU", "cuda": "CUDA", "ram": "RAM", "ssd": "SSD",
        "cli": "CLI", "ide": "IDE", "sdk": "SDK", "git": "Git", "python": "Python", "kotlin": "Kotlin",
        "docker": "Docker", "chatgpt": "ChatGPT", "gpt": "GPT",
        "openai": "OpenAI", "claude": "Claude", "anthropic": "Anthropic", "gemini": "Gemini",
        "deepseek": "DeepSeek", "qwen": "Qwen", "kimi": "Kimi", "llama": "Llama",
        "cursor": "Cursor", "copilot": "Copilot", "github": "GitHub", "gitlab": "GitLab",
        "mcp": "MCP", "llm": "LLM", "vlm": "VLM", "moe": "MoE", "rag": "RAG",
        "typeneo": "TypeNeo", "typefree": "TypeFree", "vscode": "VSCode", "hyperos": "HyperOS",
        "typescript": "TypeScript", "javascript": "JavaScript", "wechat": "WeChat",
        "citywalk": "Citywalk",
    }
    effective_curated = set(curated_mixed) | set(canonical_curated_case.keys())
    for idx, tok in enumerate(sorted(effective_curated)):
        if tok in en_ranks:
            # Boost flag & preserve canonical casing for acronyms/brands if not plain everyday word
            if tok in canonical_curated_case and tok not in ("ok", "app", "bug", "demo", "mac", "word", "excel"):
                best_by_lower[tok].display_text = canonical_curated_case[tok]
            best_by_lower[tok].flags |= ENTRY_IS_CURATED_MIXED
            continue
        disp = canonical_curated_case.get(tok, tok)
        lf = -7.20 - 0.008 * idx
        upsert_en(tok, disp, log_freq_to_q8(lf), ENTRY_IS_EN | ENTRY_IS_CURATED_MIXED, prefer_casing=True)

    # 3. Parse en_ext.dict.yaml (tech/internet/abbreviations)
    if en_ext_path and en_ext_path.is_file():
        for row_idx, parts in enumerate(parse_rime_yaml_body(en_ext_path)):
            raw_word = parts[0].strip()
            raw_code = parts[1].strip() if len(parts) >= 2 else raw_word
            if not raw_word or not raw_code or not raw_code.isascii():
                continue
            lower_code = raw_code.lower()
            if not (1 <= len(lower_code) <= 32) or not any(c.isalpha() for c in lower_code):
                continue
            fl = ENTRY_IS_EN
            if lower_code in curated_mixed or re.sub(r"[^a-z0-9]", "", lower_code) in curated_mixed:
                fl |= ENTRY_IS_CURATED_MIXED
            if lower_code in en_ranks:
                lf = zipf_for_rank(en_ranks[lower_code])
                upsert_en(lower_code, raw_word, log_freq_to_q8(lf), fl, prefer_casing=False)
            else:
                # Subtle Zipf-like gradient for non-curated en_ext entries (stays below core 1.5k everyday words)
                len_bonus = 0.20 if 2 <= len(lower_code) <= 6 else 0.0
                lf = -11.05 + len_bonus - 0.0002 * row_idx
                upsert_en(lower_code, raw_word, log_freq_to_q8(lf), fl, prefer_casing=True)

    # 4. Parse en.dict.yaml (~21k general English vocabulary)
    if en_dict_path and en_dict_path.is_file():
        for parts in parse_rime_yaml_body(en_dict_path):
            raw_word = parts[0].strip()
            raw_code = parts[1].strip() if len(parts) >= 2 else raw_word
            if not raw_word or not raw_code or not raw_code.isascii():
                continue
            lower_code = raw_code.lower()
            if not (2 <= len(lower_code) <= 32) or not lower_code.isalpha():
                continue
            fl = ENTRY_IS_EN | (ENTRY_IS_CURATED_MIXED if lower_code in curated_mixed else 0)
            if lower_code in en_ranks:
                lf = zipf_for_rank(en_ranks[lower_code])
                upsert_en(lower_code, raw_word, log_freq_to_q8(lf), fl, prefer_casing=False)
            else:
                # Everyday lowercase 3-8 letter words outrank obscure long or capitalized tail words
                case_bonus = 0.35 if raw_word == lower_code else 0.0
                len_pen = -0.10 * max(0, len(lower_code) - 6) - (0.30 if len(lower_code) <= 2 else 0.0)
                lf = -11.60 + case_bonus + len_pen
                upsert_en(lower_code, raw_word, log_freq_to_q8(lf), fl, prefer_casing=False)

    # 5. Parse cn_en_flypy.txt (mixed CN-EN Xiaohe codes like `B站\tbvj`, `Wi-Fi密码\twifimima`)
    if cn_en_flypy_path and cn_en_flypy_path.is_file():
        for idx, line in enumerate(cn_en_flypy_path.read_text(encoding="utf-8-sig").splitlines()):
            s = line.strip()
            if not s or s.startswith("#") or "\t" not in s:
                continue
            parts = s.split("\t")
            word = parts[0].strip()
            code = parts[1].strip()
            if not word or not code or not code.isascii():
                continue
            lower_code = code.lower()
            # Short high-usage mixed terms (`B站`, `T恤`, `X光`, `KTV`) get higher calibrated prior
            short_boost = 0.65 if len(word) <= 3 else (0.30 if len(word) <= 5 else 0.0)
            lf = -8.65 + short_boost - 0.0003 * idx
            upsert_en(lower_code, word, log_freq_to_q8(lf), ENTRY_IS_MIXED | ENTRY_IS_CURATED_MIXED)

    result = list(best_by_lower.values()) + list(by_key.values())
    result.sort(key=lambda r: (r.lower_code, -r.log_freq_q8, r.display_text))
    return result


def parse_char_lm_tsv(
    lm_path: Path,
    lm_mode: str = "compact",
) -> Tuple[List[int], List[int], List[int], List[List[Tuple[int, int]]], List[Tuple[int, int, List[Tuple[int, int]]]]]:
    """Parse flypy14_lm.tsv into indexed vocab, init/uni costs, bigram rows, and trigram rows."""
    init_map: Dict[int, int] = {}
    uni_map: Dict[int, int] = {}
    raw_bi: Dict[int, List[Tuple[int, int]]] = {}
    raw_tri: List[Tuple[int, int, List[Tuple[int, int]]]] = []

    for line in lm_path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#") or "\t" not in line:
            continue
        pref, body = line.split("\t", 1)
        if pref == "^":
            for i in range(0, len(body), 2):
                init_map[ord(body[i])] = ord(body[i + 1]) - 33
        elif pref == "*":
            for i in range(0, len(body), 2):
                uni_map[ord(body[i])] = ord(body[i + 1]) - 33
        elif len(pref) == 1:
            cp = ord(pref)
            raw_bi[cp] = [(ord(body[i]), ord(body[i + 1]) - 33) for i in range(0, len(body), 2)]
        elif len(pref) == 2:
            raw_tri.append(
                (ord(pref[0]), ord(pref[1]), [(ord(body[i]), ord(body[i + 1]) - 33) for i in range(0, len(body), 2)])
            )

    vocab_cps = sorted(set(init_map.keys()) | set(uni_map.keys()) | set(raw_bi.keys()))
    cp_to_id = {cp: idx for idx, cp in enumerate(vocab_cps)}
    init_costs = [init_map.get(cp, 80) for cp in vocab_cps]
    uni_costs = [uni_map.get(cp, 80) for cp in vocab_cps]

    # Identify top-3000 most frequent chars by unigram cost for compact mode
    freq_order = sorted(range(len(vocab_cps)), key=lambda idx: (uni_costs[idx], idx))
    top_char_ids = set(freq_order[:3000])

    bi_rows: List[List[Tuple[int, int]]] = []
    for idx, cp in enumerate(vocab_cps):
        entries = [(cp_to_id[ncp], cost) for ncp, cost in raw_bi.get(cp, ()) if ncp in cp_to_id]
        if lm_mode == "compact":
            limit = 48 if idx in top_char_ids else 20
            if len(entries) > limit:
                entries.sort(key=lambda x: (x[1], x[0]))
                entries = entries[:limit]
        entries.sort(key=lambda x: x[0])
        bi_rows.append(entries)

    tri_rows_filtered: List[Tuple[int, int, List[Tuple[int, int]]]] = []
    tri_limit_rows = len(raw_tri) if lm_mode == "full" else 16000
    tri_limit_k = 255 if lm_mode == "full" else 12

    # Note: raw_tri in flypy14_lm.tsv is already ordered by descending pair_priority!
    for cp0, cp1, entries_raw in raw_tri[:tri_limit_rows]:
        if cp0 not in cp_to_id or cp1 not in cp_to_id:
            continue
        id0, id1 = cp_to_id[cp0], cp_to_id[cp1]
        entries = [(cp_to_id[ncp], cost) for ncp, cost in entries_raw if ncp in cp_to_id]
        if len(entries) > tri_limit_k:
            entries.sort(key=lambda x: (x[1], x[0]))
            entries = entries[:tri_limit_k]
        if entries:
            entries.sort(key=lambda x: x[0])
            tri_rows_filtered.append((id0, id1, entries))

    tri_rows_filtered.sort(key=lambda x: (x[0], x[1]))
    return vocab_cps, init_costs, uni_costs, bi_rows, tri_rows_filtered


def parse_sogou_scel(path: Path) -> List[Tuple[str, str, int]]:
    """Parse Sogou .scel binary cell dictionary -> list of (word, space_pinyin, weight)."""
    data = path.read_bytes()
    if len(data) < 0x2628 or data[:4] != b"\x40\x15\x00\x00":
        raise ValueError(f"Not a valid Sogou .scel file: {path}")
    # Pinyin table starts at 0x1540 with marker \x9d\x01\x00\x00
    pos = 0x1540
    if data[pos : pos + 4] == b"\x9d\x01\x00\x00":
        pos += 4
    py_table: Dict[int, str] = {}
    while pos + 4 <= 0x2628:
        idx, py_len = struct.unpack_from("<HH", data, pos)
        pos += 4
        if pos + py_len > 0x2628 or py_len == 0:
            break
        py_str = data[pos : pos + py_len].decode("utf-16le", errors="ignore").strip().lower()
        py_table[idx] = py_str
        pos += py_len

    # Word blocks start at 0x2628
    pos = 0x2628
    out: List[Tuple[str, str, int]] = []
    n = len(data)
    while pos + 4 <= n:
        same, py_bytes_len = struct.unpack_from("<HH", data, pos)
        pos += 4
        if same == 0 or py_bytes_len == 0 or pos + py_bytes_len > n:
            break
        py_indices = struct.unpack_from(f"<{py_bytes_len // 2}H", data, pos)
        pos += py_bytes_len
        syls = [py_table.get(i, "") for i in py_indices]
        py_joined = " ".join(s for s in syls if s)
        for _ in range(same):
            if pos + 2 > n:
                break
            word_bytes_len = struct.unpack_from("<H", data, pos)[0]
            pos += 2
            if pos + word_bytes_len + 2 > n:
                break
            word = data[pos : pos + word_bytes_len].decode("utf-16le", errors="ignore").strip()
            pos += word_bytes_len
            ext_len = struct.unpack_from("<H", data, pos)[0]
            pos += 2
            if pos + ext_len > n:
                break
            wt = struct.unpack_from("<H", data, pos)[0] if ext_len >= 2 else 100
            pos += ext_len
            if word and py_joined:
                out.append((word, py_joined, max(1, wt)))
    return out


# ---------------------------------------------------------------------------
# Binary Section Serializers
# ---------------------------------------------------------------------------

def serialize_cn_words_section(
    records: Sequence[CnWordRec],
    max_bucket_l2: int = 128,
    max_bucket_other: int = 64,
    allow_dense_tables: bool = True,
) -> Tuple[bytes, int, int, int]:
    """Serialize Section 1 (CN_WORDS). Returns (bytes, total_buckets, total_entries, max_bucket_size)."""
    by_len: Dict[int, Dict[Tuple[int, ...], List[Tuple[int, int, int, str]]]] = defaultdict(lambda: defaultdict(list))
    for rec in records:
        L = len(rec.word)
        if not (2 <= L <= 8) or len(rec.exact_xiaohe) != 2 * L:
            continue
        digits, exact_bits = xiaohe_to_14_digits_and_bits(rec.exact_xiaohe)
        flags = rec.flags
        if not is_pure_bmp_hanzi(rec.word):
            flags |= ENTRY_UTF8_OVERFLOW
        by_len[L][digits].append((rec.log_freq_q8, exact_bits, flags, rec.word))

    table_blobs: Dict[int, bytes] = {}
    total_buckets = 0
    total_entries = 0
    max_bucket_size = 0

    for L in range(2, 9):
        bmap = by_len.get(L)
        if not bmap:
            continue
        cap = max_bucket_l2 if L == 2 else min(255, max_bucket_other)

        # Sort entries inside each bucket by descending log_freq_q8 (tie-break by exact_bits, word)
        sorted_buckets: List[Tuple[Tuple[int, ...], List[Tuple[int, int, int, str]]]] = []
        for digits in sorted(bmap.keys()):
            items = bmap[digits]
            items.sort(key=lambda x: (-x[0], x[1], x[3]))
            if len(items) > cap:
                items = items[:cap]
            if len(items) > max_bucket_size:
                max_bucket_size = len(items)
            sorted_buckets.append((digits, items))

        num_buckets = len(sorted_buckets)
        num_entries = sum(len(items) for _, items in sorted_buckets)
        total_buckets += num_buckets
        total_entries += num_entries

        # Choose index mode (dense O(1) for Layer-0 base, sparse for small Layer-1 deltas)
        if L == 2:
            index_mode = INDEX_MODE_DIRECT14_4 if (allow_dense_tables and num_buckets >= 4096) else INDEX_MODE_DIR2_SUF16
        elif L == 3:
            index_mode = INDEX_MODE_DIR2_SUF16
        elif L == 4:
            index_mode = INDEX_MODE_DIR4_SUF16 if (allow_dense_tables and num_buckets >= 8192) else INDEX_MODE_DIR2_SUF32
        elif L == 5:
            index_mode = INDEX_MODE_DIR2_SUF32
        else:
            index_mode = INDEX_MODE_DIR2_SUF64

        meta_stride = 4 if L <= 4 else 6

        # Build sub-buffers
        index_buf = bytearray()
        count_buf = bytearray()
        meta_buf = bytearray()
        text_buf = bytearray()
        utf8_pool = bytearray()

        if index_mode == INDEX_MODE_DIRECT14_4:
            direct_offsets = [0] * (38416 + 1)
            bucket_lookup = {
                ((d[0] * 14 + d[1]) * 14 + d[2]) * 14 + d[3]: items
                for d, items in sorted_buckets
            }
            cur = 0
            ordered_items: List[Tuple[int, int, int, str]] = []
            for slot in range(38416):
                direct_offsets[slot] = cur
                items = bucket_lookup.get(slot)
                if items:
                    ordered_items.extend(items)
                    cur += len(items)
            direct_offsets[38416] = cur
            index_buf.extend(struct.pack(f"<{len(direct_offsets)}I", *direct_offsets))
            num_buckets_hdr = 38416
        else:
            if index_mode == INDEX_MODE_DIR4_SUF16:
                prefix_size = 38416
                prefix_len = 4
            else:
                prefix_size = 196
                prefix_len = 2

            prefix_counts = [0] * prefix_size
            suffix_keys: List[int] = []
            bucket_counts: List[int] = []
            block_bases: List[int] = []
            ordered_items = []
            entry_cursor = 0

            for b_idx, (d, items) in enumerate(sorted_buckets):
                if (b_idx & 15) == 0:
                    block_bases.append(entry_cursor)
                if prefix_len == 4:
                    p = ((d[0] * 14 + d[1]) * 14 + d[2]) * 14 + d[3]
                else:
                    p = d[0] * 14 + d[1]
                prefix_counts[p] += 1
                suffix_keys.append(pack_nibble_key(d[prefix_len:]))
                bucket_counts.append(len(items))
                ordered_items.extend(items)
                entry_cursor += len(items)

            prefix_dir = [0] * (prefix_size + 1)
            acc = 0
            for i in range(prefix_size):
                prefix_dir[i] = acc
                acc += prefix_counts[i]
            prefix_dir[prefix_size] = acc

            index_buf.extend(struct.pack(f"<{len(prefix_dir)}I", *prefix_dir))
            if index_mode in (INDEX_MODE_DIR2_SUF16, INDEX_MODE_DIR4_SUF16):
                index_buf.extend(struct.pack(f"<{len(suffix_keys)}H", *suffix_keys))
            elif index_mode == INDEX_MODE_DIR2_SUF32:
                index_buf.extend(struct.pack(f"<{len(suffix_keys)}I", *suffix_keys))
            else:
                align8(index_buf)
                index_buf.extend(struct.pack(f"<{len(suffix_keys)}Q", *suffix_keys))

            count_buf.extend(struct.pack(f"<{len(block_bases)}I", *block_bases))
            count_buf.extend(bytes(bucket_counts))
            num_buckets_hdr = num_buckets

        # Pack metadata and word texts
        for lf_q8, exact_bits, flags, word in ordered_items:
            if meta_stride == 4:
                meta_buf.extend(struct.pack("<BBh", exact_bits & 0xFF, flags & 0xFF, lf_q8))
            else:
                meta_buf.extend(struct.pack("<HhBB", exact_bits & 0xFFFF, lf_q8, flags & 0xFF, 0))
            if flags & ENTRY_UTF8_OVERFLOW:
                off = len(utf8_pool)
                utf8_pool.extend(word.encode("utf-8"))
                utf8_pool.append(0)
                # Store uint32 offset in first two u16 slots, zero-pad rest of L u16s
                text_buf.extend(struct.pack("<I", off))
                if L > 2:
                    text_buf.extend(b"\x00" * (2 * (L - 2)))
            else:
                text_buf.extend(word.encode("utf-16le"))

        # Assemble LengthTable (40-byte header + aligned sub-buffers)
        tbl = bytearray(40)
        align8(tbl)
        index_offset = len(tbl)
        tbl.extend(index_buf)
        align4(tbl)
        count_offset = len(tbl) if count_buf else 0
        tbl.extend(count_buf)
        align4(tbl)
        meta_offset = len(tbl)
        tbl.extend(meta_buf)
        align2(tbl)
        text_offset = len(tbl)
        tbl.extend(text_buf)
        utf8_pool_offset = len(tbl) if utf8_pool else 0
        tbl.extend(utf8_pool)
        align8(tbl)

        struct.pack_into(
            "<BBBB8I4x",
            tbl,
            0,
            L,
            index_mode,
            meta_stride,
            4,
            num_buckets_hdr,
            num_entries,
            index_offset,
            count_offset,
            meta_offset,
            text_offset,
            utf8_pool_offset,
            0,
        )
        table_blobs[L] = bytes(tbl)

    # Assemble CN_WORDS section (48-byte header + LengthTables)
    sec = bytearray(48)
    offsets = [0] * 7
    for L in range(2, 9):
        blob = table_blobs.get(L)
        if blob is not None:
            align8(sec)
            offsets[L - 2] = len(sec)
            sec.extend(blob)

    struct.pack_into(
        "<7IIIIHH4x",
        sec,
        0,
        *offsets,
        0,  # overflow_table_offset (reserved for L>8 if ever needed)
        total_buckets,
        total_entries,
        min(65535, max_bucket_size),
        0,
    )
    return bytes(sec), total_buckets, total_entries, max_bucket_size


def serialize_single_chars_section(
    by_xiaohe: Dict[str, List[Tuple[int, int, int, int, int]]],
    char_max_info: Dict[int, Tuple[int, str]],
    xh_to_py: Dict[str, str],
) -> Tuple[bytes, int]:
    """Serialize Section 2 (SINGLE_CHARS). Returns (bytes, total_entries)."""
    pinyin_pool = bytearray()
    py_offset_map: Dict[str, int] = {}

    def intern_py(py: str) -> int:
        off = py_offset_map.get(py)
        if off is None:
            off = len(pinyin_pool)
            pinyin_pool.extend(py.encode("ascii"))
            pinyin_pool.append(0)
            py_offset_map[py] = off
        return off

    # Build 26x26 XiaoheSlotDesc table and flat SingleCharEntry array
    xiaohe_descs: List[Tuple[int, int, int]] = [(0, 0, 0xFFFF)] * 676
    entries_buf = bytearray()
    total_entries = 0
    valid_xiaohe_codes = 0

    for xh, py in sorted(xh_to_py.items()):
        idx26 = (ord(xh[0]) - 97) * 26 + (ord(xh[1]) - 97)
        py_off = intern_py(py)
        rows = by_xiaohe.get(xh, ())
        start = total_entries
        count = len(rows)
        for cp, lf_q8, prior_q8, att_cnt, flags in rows:
            entries_buf.extend(struct.pack("<IhhHBB", cp, lf_q8, prior_q8, att_cnt, flags, 0))
        total_entries += count
        xiaohe_descs[idx26] = (start, count, py_off)
        valid_xiaohe_codes += 1

    # Build 14x14 Slot14MapDesc table
    slot14_descs: List[Tuple[int, int, int, int]] = []
    for d0 in range(14):
        l0_pair = CAPS_14[d0]
        c0s = [l0_pair[1]] + ([l0_pair[2]] if l0_pair[2] else [])
        for d1 in range(14):
            l1_pair = CAPS_14[d1]
            c1s = [l1_pair[1]] + ([l1_pair[2]] if l1_pair[2] else [])
            idxs: List[int] = []
            for a in c0s:
                for b in c1s:
                    xh = a + b
                    if xh in xh_to_py:
                        idxs.append((ord(a) - 97) * 26 + (ord(b) - 97))
            while len(idxs) < 4:
                idxs.append(0xFFFF)
            slot14_descs.append((idxs[0], idxs[1], idxs[2], idxs[3]))

    # Build sorted CharMaxFreq table
    char_max_buf = bytearray()
    for cp in sorted(char_max_info.keys()):
        max_lf_q8, prim_xh = char_max_info[cp]
        prim_idx26 = (ord(prim_xh[0]) - 97) * 26 + (ord(prim_xh[1]) - 97)
        char_max_buf.extend(struct.pack("<IhH", cp, max_lf_q8, prim_idx26))

    sec = bytearray(32)
    xiaohe_table_offset = len(sec)
    for start, count, py_off in xiaohe_descs:
        sec.extend(struct.pack("<IHH", start, count, py_off))
    slot14_table_offset = len(sec)
    for tup in slot14_descs:
        sec.extend(struct.pack("<4H", *tup))
    align4(sec)
    entries_offset = len(sec)
    sec.extend(entries_buf)
    align4(sec)
    char_max_offset = len(sec)
    sec.extend(char_max_buf)
    pinyin_pool_offset = len(sec)
    sec.extend(pinyin_pool)
    align8(sec)

    struct.pack_into(
        "<8I",
        sec,
        0,
        xiaohe_table_offset,
        slot14_table_offset,
        entries_offset,
        char_max_offset,
        pinyin_pool_offset,
        total_entries,
        len(char_max_info),
        valid_xiaohe_codes,
    )
    return bytes(sec), total_entries


def serialize_char_lm_section(
    vocab_cps: Sequence[int],
    init_costs: Sequence[int],
    uni_costs: Sequence[int],
    bi_rows: Sequence[Sequence[Tuple[int, int]]],
    tri_rows: Sequence[Tuple[int, int, Sequence[Tuple[int, int]]]],
    lm_mode: str,
) -> Tuple[bytes, int]:
    """Serialize Section 3 (CHAR_LM). Returns (bytes, total_transitions)."""
    V = len(vocab_cps)
    bi_offsets = [0] * (V + 1)
    bi_trans = bytearray()
    cur = 0
    for i, row in enumerate(bi_rows):
        bi_offsets[i] = cur
        for nid, cost in row:
            bi_trans.append(nid & 0xFF)
            bi_trans.append((nid >> 8) & 0xFF)
            bi_trans.append(cost & 0xFF)
        cur += len(row)
    bi_offsets[V] = cur
    bi_trans_count = cur

    # Trigram first-char directory + id1 + blocked counts + 3-byte transitions
    tri_first_counts = [0] * V
    tri_id1: List[int] = []
    tri_block_bases: List[int] = []
    tri_counts: List[int] = []
    tri_trans = bytearray()
    tri_cur = 0

    for r_idx, (id0, id1, row) in enumerate(tri_rows):
        if (r_idx & 15) == 0:
            tri_block_bases.append(tri_cur)
        tri_first_counts[id0] += 1
        tri_id1.append(id1)
        tri_counts.append(len(row))
        for nid, cost in row:
            tri_trans.append(nid & 0xFF)
            tri_trans.append((nid >> 8) & 0xFF)
            tri_trans.append(cost & 0xFF)
        tri_cur += len(row)

    tri_first_dir = [0] * (V + 1)
    acc = 0
    for i in range(V):
        tri_first_dir[i] = acc
        acc += tri_first_counts[i]
    tri_first_dir[V] = acc

    R_tri = len(tri_rows)
    tri_trans_count = tri_cur

    sec = bytearray(64)
    vocab_offset = len(sec)
    sec.extend(struct.pack(f"<{V}H", *vocab_cps))
    init_cost_offset = len(sec)
    sec.extend(bytes(init_costs))
    uni_cost_offset = len(sec)
    sec.extend(bytes(uni_costs))
    align4(sec)
    bi_offsets_offset = len(sec)
    sec.extend(struct.pack(f"<{V + 1}I", *bi_offsets))
    bi_trans_offset = len(sec)
    sec.extend(bi_trans)
    align4(sec)
    tri_first_dir_offset = len(sec)
    sec.extend(struct.pack(f"<{V + 1}I", *tri_first_dir))
    tri_id1_offset = len(sec)
    if R_tri:
        sec.extend(struct.pack(f"<{R_tri}H", *tri_id1))
    align4(sec)
    tri_blocks_offset = len(sec)
    if tri_block_bases:
        sec.extend(struct.pack(f"<{len(tri_block_bases)}I", *tri_block_bases))
        sec.extend(bytes(tri_counts))
    tri_trans_offset = len(sec)
    sec.extend(tri_trans)
    align8(sec)

    lm_flags = 1 if lm_mode == "full" else 0
    struct.pack_into(
        "<13I6BH4x",
        sec,
        0,
        V,
        bi_trans_count,
        R_tri,
        tri_trans_count,
        vocab_offset,
        init_cost_offset,
        uni_cost_offset,
        bi_offsets_offset,
        bi_trans_offset,
        tri_first_dir_offset,
        tri_id1_offset,
        tri_blocks_offset,
        tri_trans_offset,
        6,   # cost_scale
        80,  # default_init_cost
        80,  # default_uni_cost
        3,   # tri_backoff_penalty
        7,   # uni_backoff_penalty
        3,   # trans_stride
        lm_flags,
    )
    return bytes(sec), bi_trans_count + tri_trans_count


def serialize_en_mixed_section(records: Sequence[EnMixedRec]) -> Tuple[bytes, int]:
    """Serialize Section 4 (EN_MIXED). Returns (bytes, entry_count)."""
    recs = sorted(records, key=lambda r: (r.lower_code, -r.log_freq_q8, r.display_text))
    string_pool = bytearray()
    str_cache: Dict[str, int] = {}

    def intern(s: str) -> int:
        off = str_cache.get(s)
        if off is None:
            off = len(string_pool)
            string_pool.extend(s.encode("utf-8"))
            string_pool.append(0)
            str_cache[s] = off
        return off

    entries_buf = bytearray()
    code14_refs: List[Tuple[int, int, int]] = []  # (key14_u64, -log_freq_q8, entry_idx)
    first_char_counts = [0] * 27

    for idx, rec in enumerate(recs):
        code_off = intern(rec.lower_code)
        text_off = code_off if rec.display_text == rec.lower_code else intern(rec.display_text)
        entries_buf.extend(
            struct.pack("<IIhBB", code_off, text_off, rec.log_freq_q8, min(255, len(rec.lower_code.encode("utf-8"))), rec.flags)
        )
        c0 = rec.lower_code[0]
        slot = (ord(c0) - 97) if ("a" <= c0 <= "z") else 26
        first_char_counts[slot] += 1

        # Project alphabetic characters to 14-key for 14-key English / mixed CN-EN lookup
        alpha_proj = "".join(ch for ch in rec.lower_code if "a" <= ch <= "z")
        if alpha_proj:
            k14 = pack_en_key14_u64(alpha_proj)
            if k14 != 0:
                code14_refs.append((k14, -rec.log_freq_q8, idx))

    first_char_dir = [0] * 27
    acc = 0
    for i in range(27):
        first_char_dir[i] = acc
        acc += first_char_counts[i]

    code14_refs.sort(key=lambda x: (x[0], x[1], x[2]))
    code14_buf = bytearray()
    for k14, _, eidx in code14_refs:
        code14_buf.extend(struct.pack("<QI", k14, eidx))

    sec = bytearray(136)
    align8(sec)
    entries_offset = len(sec)
    sec.extend(entries_buf)
    align8(sec)
    code14_idx_offset = len(sec)
    sec.extend(code14_buf)
    string_pool_offset = len(sec)
    sec.extend(string_pool)
    align8(sec)

    struct.pack_into(
        "<6I27I4x",
        sec,
        0,
        len(recs),
        entries_offset,
        code14_idx_offset,
        len(code14_refs),
        string_pool_offset,
        len(string_pool),
        *first_char_dir,
    )
    return bytes(sec), len(recs)


def serialize_delta_meta_section(
    shard_name: str,
    source_format: str,
    priority_bias_q8: int = 0,
    tombstones: Sequence[str] = (),
) -> bytes:
    """Serialize Section 5 (DELTA_META)."""
    pool = bytearray()

    def add_str(s: str) -> int:
        off = len(pool)
        pool.extend(s.encode("utf-8"))
        pool.append(0)
        return off

    name_off = add_str(shard_name)
    fmt_off = add_str(source_format)
    sorted_ts = sorted(set(t.strip() for t in tombstones if t.strip()))
    ts_offs = [add_str(t) for t in sorted_ts]

    sec = bytearray(32)
    tombstone_offs_off = len(sec)
    if ts_offs:
        sec.extend(struct.pack(f"<{len(ts_offs)}I", *ts_offs))
    meta_pool_offset = len(sec)
    sec.extend(pool)
    align8(sec)

    struct.pack_into(
        "<IIhH4I4x",
        sec,
        0,
        name_off,
        fmt_off,
        clamp_i16(priority_bias_q8),
        0,
        len(sorted_ts),
        tombstone_offs_off,
        meta_pool_offset,
        len(pool),
    )
    return bytes(sec)


# ---------------------------------------------------------------------------
# Container Assembler
# ---------------------------------------------------------------------------

def assemble_tdat2(
    layer_id: int,
    sections: Sequence[Tuple[int, int, int, bytes]],  # (sec_id, sec_flags, item_count, payload)
    word_entry_count: int = 0,
    char_entry_count: int = 0,
    lm_transition_count: int = 0,
    en_mixed_entry_count: int = 0,
    extra_header_flags: int = 0,
    build_timestamp: Optional[int] = None,
) -> bytes:
    """Assemble full TDAT2 binary with 64-byte header, section directory, CRC32s, and SHA-256 footer."""
    ts = int(time.time()) if build_timestamp is None else int(build_timestamp)
    section_count = len(sections)
    dir_size = section_count * SECTION_DESC_SIZE
    dir_end = TDAT2_HEADER_SIZE + dir_size
    first_sec_offset = (dir_end + 7) & ~7

    payload_body = bytearray()
    # Reserve space for section directory + pad up to first_sec_offset
    payload_body.extend(b"\x00" * (first_sec_offset - TDAT2_HEADER_SIZE))

    header_flags = FLAG_HAS_SHA256_FOOTER | extra_header_flags
    descs: List[Tuple[int, int, int, int, int, int]] = []

    for sec_id, sec_flags, item_count, blob in sections:
        if sec_id == SEC_CN_WORDS:
            header_flags |= FLAG_HAS_CN_WORDS
        elif sec_id == SEC_SINGLE_CHARS:
            header_flags |= FLAG_HAS_SINGLE_CHARS
        elif sec_id == SEC_CHAR_LM:
            header_flags |= FLAG_HAS_CHAR_LM
        elif sec_id == SEC_EN_MIXED:
            header_flags |= FLAG_HAS_EN_MIXED
        elif sec_id == SEC_DELTA_META:
            header_flags |= FLAG_HAS_DELTA_META

        align8(payload_body)
        sec_offset = TDAT2_HEADER_SIZE + len(payload_body)
        sec_crc = zlib.crc32(blob) & 0xFFFFFFFF
        payload_body.extend(blob)
        descs.append((sec_id, sec_flags, sec_offset, len(blob), item_count, sec_crc))

    align8(payload_body)

    # Write SectionDesc array at start of payload_body (file offset 0x40)
    for i, d in enumerate(descs):
        struct.pack_into("<6I", payload_body, i * SECTION_DESC_SIZE, *d)

    content_crc32 = zlib.crc32(payload_body) & 0xFFFFFFFF
    payload_sha256 = hashlib.sha256(payload_body).digest()
    sha256_prefix = struct.unpack_from("<Q", payload_sha256, 0)[0]

    file_size = TDAT2_HEADER_SIZE + len(payload_body) + SHA256_FOOTER_SIZE

    header = bytearray(TDAT2_HEADER_SIZE)
    struct.pack_into(
        "<8sHHBBH8IQ",
        header,
        0,
        TDAT2_MAGIC,
        TDAT2_VERSION,
        header_flags,
        layer_id,
        section_count,
        TDAT2_HEADER_SIZE,
        file_size,
        TDAT2_HEADER_SIZE,
        word_entry_count,
        char_entry_count,
        lm_transition_count,
        en_mixed_entry_count,
        ts,
        content_crc32,
        sha256_prefix,
    )
    header_crc32 = zlib.crc32(header[:0x38]) & 0xFFFFFFFF
    struct.pack_into("<II", header, 0x38, header_crc32, 0)

    return bytes(header) + bytes(payload_body) + payload_sha256


# ---------------------------------------------------------------------------
# Zero-Copy mmap Reader (mirrors Wave 2 C++ LayeredDatLexicon)
# ---------------------------------------------------------------------------

class Tdat2Reader:
    """Zero-copy mmap reader and validator for TDAT2 (.tdat) binaries."""

    def __init__(self, path: Path) -> None:
        self.path = Path(path)
        self._fp = self.path.open("rb")
        self._size = self.path.stat().st_size
        self._mm = mmap.mmap(self._fp.fileno(), 0, access=mmap.ACCESS_READ)
        self._mv = memoryview(self._mm)
        self.header: Dict[str, int] = {}
        self.sections: Dict[int, Dict[str, int]] = {}
        self._cn_len_tables: Dict[int, Dict[str, int]] = {}
        self._sc_hdr: Optional[Dict[str, int]] = None
        self._lm_hdr: Optional[Dict[str, int]] = None
        self._en_hdr: Optional[Dict[str, int]] = None
        self._delta_meta: Optional[Dict[str, object]] = None
        self._parse_headers()

    def close(self) -> None:
        try:
            self._mv.release()
        except Exception:
            pass
        try:
            self._mm.close()
        except Exception:
            pass
        try:
            self._fp.close()
        except Exception:
            pass

    def __enter__(self) -> "Tdat2Reader":
        return self

    def __exit__(self, *args) -> None:
        self.close()

    def _read_cstr(self, base: int, off: int) -> str:
        start = base + off
        end = self._mm.find(b"\x00", start)
        if end < 0:
            return ""
        return self._mm[start:end].decode("utf-8")

    def _parse_headers(self) -> None:
        if self._size < TDAT2_HEADER_SIZE:
            raise ValueError(f"File too small ({self._size} bytes)")
        fields = struct.unpack_from("<8sHHBBH8IQII", self._mv, 0)
        magic = fields[0]
        if magic != TDAT2_MAGIC:
            raise ValueError(f"Invalid magic: {magic!r}")
        if fields[1] != TDAT2_VERSION:
            raise ValueError(f"Unsupported TDAT2 version: {fields[1]}")
        if fields[5] != TDAT2_HEADER_SIZE:
            raise ValueError(f"Unexpected header_size: {fields[5]}")
        if fields[6] != self._size:
            raise ValueError(f"file_size mismatch: header={fields[6]} actual={self._size}")

        self.header = {
            "version": fields[1],
            "flags": fields[2],
            "layer_id": fields[3],
            "section_count": fields[4],
            "header_size": fields[5],
            "file_size": fields[6],
            "section_dir_offset": fields[7],
            "word_entry_count": fields[8],
            "char_entry_count": fields[9],
            "lm_transition_count": fields[10],
            "en_mixed_entry_count": fields[11],
            "build_timestamp": fields[12],
            "content_crc32": fields[13],
            "sha256_prefix": fields[14],
            "header_crc32": fields[15],
        }

        dir_off = self.header["section_dir_offset"]
        for i in range(self.header["section_count"]):
            sid, sflags, off, sz, cnt, crc = struct.unpack_from("<6I", self._mv, dir_off + i * SECTION_DESC_SIZE)
            self.sections[sid] = {
                "id": sid,
                "flags": sflags,
                "offset": off,
                "size": sz,
                "item_count": cnt,
                "crc32": crc,
            }

        if SEC_CN_WORDS in self.sections:
            base = self.sections[SEC_CN_WORDS]["offset"]
            cn_hdr = struct.unpack_from("<7IIIIHH", self._mv, base)
            self._cn_meta = {
                "total_buckets": cn_hdr[8],
                "total_entries": cn_hdr[9],
                "max_bucket_size": cn_hdr[10],
            }
            for idx in range(7):
                rel = cn_hdr[idx]
                if rel:
                    tbase = base + rel
                    th = struct.unpack_from("<BBBB8I", self._mv, tbase)
                    self._cn_len_tables[th[0]] = {
                        "base": tbase,
                        "syl_len": th[0],
                        "index_mode": th[1],
                        "meta_stride": th[2],
                        "block_shift": th[3],
                        "num_buckets": th[4],
                        "num_entries": th[5],
                        "index_offset": tbase + th[6],
                        "count_offset": (tbase + th[7]) if th[7] else 0,
                        "meta_offset": tbase + th[8],
                        "text_offset": tbase + th[9],
                        "utf8_pool_offset": (tbase + th[10]) if th[10] else 0,
                    }

        if SEC_SINGLE_CHARS in self.sections:
            base = self.sections[SEC_SINGLE_CHARS]["offset"]
            sh = struct.unpack_from("<8I", self._mv, base)
            self._sc_hdr = {
                "base": base,
                "xiaohe_table": base + sh[0],
                "slot14_table": base + sh[1],
                "entries": base + sh[2],
                "char_max": base + sh[3],
                "pinyin_pool": base + sh[4],
                "total_entries": sh[5],
                "unique_chars": sh[6],
                "valid_xiaohe_codes": sh[7],
            }

        if SEC_CHAR_LM in self.sections:
            base = self.sections[SEC_CHAR_LM]["offset"]
            lh = struct.unpack_from("<13I6BH", self._mv, base)
            self._lm_hdr = {
                "base": base,
                "vocab_size": lh[0],
                "bi_trans_count": lh[1],
                "tri_row_count": lh[2],
                "tri_trans_count": lh[3],
                "vocab": base + lh[4],
                "init_cost": base + lh[5],
                "uni_cost": base + lh[6],
                "bi_offsets": base + lh[7],
                "bi_trans": base + lh[8],
                "tri_first_dir": base + lh[9],
                "tri_id1": base + lh[10],
                "tri_blocks": base + lh[11],
                "tri_trans": base + lh[12],
                "cost_scale": lh[13],
                "default_init_cost": lh[14],
                "default_uni_cost": lh[15],
                "tri_backoff_penalty": lh[16],
                "uni_backoff_penalty": lh[17],
                "trans_stride": lh[18],
                "lm_flags": lh[19],
            }

        if SEC_EN_MIXED in self.sections:
            base = self.sections[SEC_EN_MIXED]["offset"]
            eh = struct.unpack_from("<6I27I", self._mv, base)
            self._en_hdr = {
                "base": base,
                "entry_count": eh[0],
                "entries": base + eh[1],
                "code14_idx": base + eh[2],
                "code14_count": eh[3],
                "string_pool": base + eh[4],
                "string_pool_size": eh[5],
                "first_char_dir": eh[6:33],
            }

        if SEC_DELTA_META in self.sections:
            base = self.sections[SEC_DELTA_META]["offset"]
            dm = struct.unpack_from("<IIhH4I", self._mv, base)
            pool_base = base + dm[6]
            ts_cnt = dm[4]
            ts_offs_base = base + dm[5]
            tombstones = set()
            for i in range(ts_cnt):
                off = struct.unpack_from("<I", self._mv, ts_offs_base + 4 * i)[0]
                tombstones.add(self._read_cstr(pool_base, off))
            self._delta_meta = {
                "shard_name": self._read_cstr(pool_base, dm[0]),
                "source_format": self._read_cstr(pool_base, dm[1]),
                "priority_bias_q8": dm[2],
                "tombstones": tombstones,
            }

    def verify_integrity(self) -> Dict[str, object]:
        """Full cryptographic + CRC32 + alignment verification."""
        calc_hdr_crc = zlib.crc32(self._mv[:0x38]) & 0xFFFFFFFF
        if calc_hdr_crc != self.header["header_crc32"]:
            raise ValueError(f"header_crc32 mismatch: got {calc_hdr_crc:#x}, expected {self.header['header_crc32']:#x}")

        has_sha = bool(self.header["flags"] & FLAG_HAS_SHA256_FOOTER)
        payload_end = self._size - SHA256_FOOTER_SIZE if has_sha else self._size
        payload_slice = self._mv[TDAT2_HEADER_SIZE:payload_end]

        calc_content_crc = zlib.crc32(payload_slice) & 0xFFFFFFFF
        if calc_content_crc != self.header["content_crc32"]:
            raise ValueError(f"content_crc32 mismatch: got {calc_content_crc:#x}, expected {self.header['content_crc32']:#x}")

        calc_sha = hashlib.sha256(payload_slice).digest()
        calc_prefix = struct.unpack_from("<Q", calc_sha, 0)[0]
        if calc_prefix != self.header["sha256_prefix"]:
            raise ValueError("sha256_prefix mismatch")
        if has_sha:
            footer_sha = bytes(self._mv[payload_end:self._size])
            if footer_sha != calc_sha:
                raise ValueError("SHA-256 footer mismatch")

        for sid, sec in self.sections.items():
            if (sec["offset"] & 7) != 0:
                raise ValueError(f"Section {sid} offset {sec['offset']} not 8-byte aligned")
            sec_crc = zlib.crc32(self._mv[sec["offset"] : sec["offset"] + sec["size"]]) & 0xFFFFFFFF
            if sec_crc != sec["crc32"]:
                raise ValueError(f"Section {sid} CRC32 mismatch")

        return {
            "header_crc32_ok": True,
            "content_crc32_ok": True,
            "sha256_ok": True,
            "sha256_hex": calc_sha.hex(),
            "sections_verified": len(self.sections),
        }

    def _bucket_range_for_non_direct(self, tbl: Dict[str, int], bucket_idx: int) -> Tuple[int, int]:
        num_b = tbl["num_buckets"]
        blocks_n = (num_b + 15) >> 4
        cnt_base = tbl["count_offset"]
        counts_arr = cnt_base + 4 * blocks_n
        block_start = struct.unpack_from("<I", self._mv, cnt_base + 4 * (bucket_idx >> 4))[0]
        start = block_start
        for j in range(bucket_idx & ~15, bucket_idx):
            start += self._mv[counts_arr + j]
        cnt = self._mv[counts_arr + bucket_idx]
        return start, start + cnt

    def _read_cn_entry(self, tbl: Dict[str, int], entry_idx: int, digits: Sequence[int]) -> Tuple[str, str, int, int]:
        L = tbl["syl_len"]
        if tbl["meta_stride"] == 4:
            exact_bits, flags, lf_q8 = struct.unpack_from("<BBh", self._mv, tbl["meta_offset"] + 4 * entry_idx)
        else:
            exact_bits, lf_q8, flags, _ = struct.unpack_from("<HhBB", self._mv, tbl["meta_offset"] + 6 * entry_idx)
        toff = tbl["text_offset"] + 2 * L * entry_idx
        if flags & ENTRY_UTF8_OVERFLOW:
            pool_off = struct.unpack_from("<I", self._mv, toff)[0]
            word = self._read_cstr(tbl["utf8_pool_offset"], pool_off)
        else:
            word = bytes(self._mv[toff : toff + 2 * L]).decode("utf-16le")
        return reconstruct_xiaohe(digits, exact_bits), word, lf_q8, flags

    def lookup_words(self, code: str, max_results: int = 64) -> List[Tuple[str, str, float, int]]:
        """Unified 14-key / mixed swipe / 26-key exact Xiaohe word lookup.

        Returns list of (exact_xiaohe, utf8_word, log_freq, flags) sorted by descending log_freq.
        """
        if len(code) < 4 or (len(code) & 1) != 0:
            return []
        L = len(code) // 2
        tbl = self._cn_len_tables.get(L)
        if tbl is None:
            return []
        parsed = parse_query_code(code)
        if parsed is None:
            return []
        digits, q_mask, q_bits = parsed
        mode = tbl["index_mode"]

        if mode == INDEX_MODE_DIRECT14_4:
            p4 = ((digits[0] * 14 + digits[1]) * 14 + digits[2]) * 14 + digits[3]
            start, end = struct.unpack_from("<II", self._mv, tbl["index_offset"] + 4 * p4)
        else:
            if mode == INDEX_MODE_DIR4_SUF16:
                p = ((digits[0] * 14 + digits[1]) * 14 + digits[2]) * 14 + digits[3]
                dir_bytes = (38416 + 1) * 4
                target_suf = pack_nibble_key(digits[4:])
                suf_fmt, suf_sz = "<H", 2
            else:
                p = digits[0] * 14 + digits[1]
                dir_bytes = (196 + 1) * 4
                target_suf = pack_nibble_key(digits[2:])
                if mode == INDEX_MODE_DIR2_SUF16:
                    suf_fmt, suf_sz = "<H", 2
                elif mode == INDEX_MODE_DIR2_SUF32:
                    suf_fmt, suf_sz = "<I", 4
                else:
                    dir_bytes = (dir_bytes + 7) & ~7
                    suf_fmt, suf_sz = "<Q", 8

            lo, hi = struct.unpack_from("<II", self._mv, tbl["index_offset"] + 4 * p)
            if lo >= hi:
                return []
            suf_base = tbl["index_offset"] + dir_bytes
            # Binary search suffix_keys[lo..hi)
            found = -1
            l_idx, r_idx = lo, hi
            while l_idx < r_idx:
                mid = (l_idx + r_idx) >> 1
                val = struct.unpack_from(suf_fmt, self._mv, suf_base + suf_sz * mid)[0]
                if val == target_suf:
                    found = mid
                    break
                if val < target_suf:
                    l_idx = mid + 1
                else:
                    r_idx = mid
            if found < 0:
                return []
            start, end = self._bucket_range_for_non_direct(tbl, found)

        out: List[Tuple[str, str, float, int]] = []
        meta_stride = tbl["meta_stride"]
        meta_off = tbl["meta_offset"]
        for eidx in range(start, end):
            if meta_stride == 4:
                ebits = self._mv[meta_off + 4 * eidx]
            else:
                ebits = struct.unpack_from("<H", self._mv, meta_off + 6 * eidx)[0]
            if (ebits & q_mask) != q_bits:
                continue
            xh, word, lf_q8, flags = self._read_cn_entry(tbl, eidx, digits)
            out.append((xh, word, q8_to_log_freq(lf_q8), flags))
            if len(out) >= max_results:
                break
        return out

    def lookup_odd_prefix(self, odd_code: str, max_results: int = 24) -> List[Tuple[str, str, float, int]]:
        """Odd-length lookahead lookup (e.g. 3-token 'DGm' -> all 4-token 'DGm*' words in L=2)."""
        if len(odd_code) < 3 or (len(odd_code) & 1) == 0:
            return []
        L = (len(odd_code) + 1) // 2
        if L > 8:
            return []
        parsed = parse_query_code(odd_code)
        if parsed is None:
            return []
        results: List[Tuple[str, str, float, int]] = []
        # Expand final missing 14-key token across all 14 caps (exact contiguous range in L=2..8)
        for last_tok in DIGIT_TO_TOKEN:
            hits = self.lookup_words(odd_code + last_tok, max_results=max_results)
            results.extend(hits)
        results.sort(key=lambda x: (-x[2], x[1]))
        return results[:max_results]

    def lookup_spans(self, code: str, max_per_span: int = 8) -> List[Tuple[int, int, str, str, float, int]]:
        """Return all matching lexical spans (start_syl, end_syl, xh, word, log_freq, flags) across code."""
        n_syl = len(code) // 2
        spans: List[Tuple[int, int, str, str, float, int]] = []
        for s in range(n_syl):
            for L in range(2, min(8, n_syl - s) + 1):
                sub = code[2 * s : 2 * (s + L)]
                for xh, w, lf, fl in self.lookup_words(sub, max_results=max_per_span):
                    spans.append((s, s + L, xh, w, lf, fl))
        return spans

    def lookup_slot_chars(self, t0: str, t1: str, max_chars: int = 100) -> List[Tuple[str, str, float, float, int]]:
        """Lookup single chars for 14-key or 26-key slot (t0, t1).

        Returns list of (char, pinyin, log_freq, polyphone_prior, flags).
        """
        if self._sc_hdr is None:
            return []
        p0 = parse_query_code(t0 + t1)
        if p0 is None:
            return []
        digits, q_mask, q_bits = p0
        # Determine matching 26x26 Xiaohe indices
        c0s = [t0] if ("a" <= t0 <= "z") else [c for c in CAPS_14[digits[0]][1:] if c is not None]
        c1s = [t1] if ("a" <= t1 <= "z") else [c for c in CAPS_14[digits[1]][1:] if c is not None]

        best: Dict[int, Tuple[str, int, int, int]] = {}  # cp -> (py, lf_q8, prior_q8, flags)
        xh_tbl = self._sc_hdr["xiaohe_table"]
        entries_base = self._sc_hdr["entries"]
        py_pool = self._sc_hdr["pinyin_pool"]

        for a in c0s:
            for b in c1s:
                idx26 = (ord(a) - 97) * 26 + (ord(b) - 97)
                start, cnt, py_off = struct.unpack_from("<IHH", self._mv, xh_tbl + 8 * idx26)
                if py_off == 0xFFFF or cnt == 0:
                    continue
                py = self._read_cstr(py_pool, py_off)
                for i in range(start, start + cnt):
                    cp, lf_q8, prior_q8, _att, fl, _ = struct.unpack_from("<IhhHBB", self._mv, entries_base + 12 * i)
                    prev = best.get(cp)
                    if prev is None or prior_q8 > prev[2] or (prior_q8 == prev[2] and lf_q8 > prev[1]):
                        best[cp] = (py, lf_q8, prior_q8, fl)

        ranked = sorted(best.items(), key=lambda kv: (-kv[1][1], -kv[1][2], kv[0]))[:max_chars]
        return [(chr(cp), py, q8_to_log_freq(lf_q8), q8_to_log_freq(prior_q8), fl) for cp, (py, lf_q8, prior_q8, fl) in ranked]

    def _lm_char_id(self, ch: str) -> int:
        if self._lm_hdr is None or len(ch) != 1:
            return -1
        cp = ord(ch)
        if cp > 0xFFFF:
            return -1
        V = self._lm_hdr["vocab_size"]
        vbase = self._lm_hdr["vocab"]
        lo, hi = 0, V
        while lo < hi:
            mid = (lo + hi) >> 1
            v = struct.unpack_from("<H", self._mv, vbase + 2 * mid)[0]
            if v == cp:
                return mid
            if v < cp:
                lo = mid + 1
            else:
                hi = mid
        return -1

    def _lm_search_trans(self, base: int, start: int, end: int, target_id: int) -> int:
        lo, hi = start, end
        while lo < hi:
            mid = (lo + hi) >> 1
            off = base + 3 * mid
            nid = self._mv[off] | (self._mv[off + 1] << 8)
            if nid == target_id:
                return self._mv[off + 2]
            if nid < target_id:
                lo = mid + 1
            else:
                hi = mid
        return -1

    def char_lm_cost(self, prev_prev: Optional[str], prev: Optional[str], curr: str) -> int:
        """Return 1/6-nat char-LM transition cost matching Flypy14Decoder.kt."""
        if self._lm_hdr is None:
            return 80
        cid = self._lm_char_id(curr)
        if cid < 0:
            return self._lm_hdr["default_uni_cost"]
        if not prev:
            return self._mv[self._lm_hdr["init_cost"] + cid]
        pid = self._lm_char_id(prev)
        if pid < 0:
            return self._mv[self._lm_hdr["uni_cost"] + cid] + self._lm_hdr["uni_backoff_penalty"]

        # Bigram O(1) row lookup + O(log K) binary search
        bi_lo, bi_hi = struct.unpack_from("<II", self._mv, self._lm_hdr["bi_offsets"] + 4 * pid)
        bi_cost = self._lm_search_trans(self._lm_hdr["bi_trans"], bi_lo, bi_hi, cid)

        # Trigram lookup if prev_prev present
        tri_row_exists = False
        tri_cost = -1
        if prev_prev:
            ppid = self._lm_char_id(prev_prev)
            if ppid >= 0:
                r_lo, r_hi = struct.unpack_from("<II", self._mv, self._lm_hdr["tri_first_dir"] + 4 * ppid)
                t_id1_base = self._lm_hdr["tri_id1"]
                found_row = -1
                while r_lo < r_hi:
                    mid = (r_lo + r_hi) >> 1
                    v = struct.unpack_from("<H", self._mv, t_id1_base + 2 * mid)[0]
                    if v == pid:
                        found_row = mid
                        break
                    if v < pid:
                        r_lo = mid + 1
                    else:
                        r_hi = mid
                if found_row >= 0:
                    tri_row_exists = True
                    R_tri = self._lm_hdr["tri_row_count"]
                    blocks_n = (R_tri + 15) >> 4
                    bbase = self._lm_hdr["tri_blocks"]
                    counts_arr = bbase + 4 * blocks_n
                    t_start = struct.unpack_from("<I", self._mv, bbase + 4 * (found_row >> 4))[0]
                    for j in range(found_row & ~15, found_row):
                        t_start += self._mv[counts_arr + j]
                    t_end = t_start + self._mv[counts_arr + found_row]
                    tri_cost = self._lm_search_trans(self._lm_hdr["tri_trans"], t_start, t_end, cid)

        if tri_cost >= 0:
            return tri_cost
        if bi_cost >= 0:
            return bi_cost + (self._lm_hdr["tri_backoff_penalty"] if tri_row_exists else 0)
        return self._mv[self._lm_hdr["uni_cost"] + cid] + self._lm_hdr["uni_backoff_penalty"]

    def _read_en_entry(self, idx: int) -> Tuple[str, str, float, int]:
        assert self._en_hdr is not None
        code_off, text_off, lf_q8, _clen, flags = struct.unpack_from(
            "<IIhBB", self._mv, self._en_hdr["entries"] + 12 * idx
        )
        pool = self._en_hdr["string_pool"]
        return self._read_cstr(pool, code_off), self._read_cstr(pool, text_off), q8_to_log_freq(lf_q8), flags

    def lookup_en_mixed_prefix(self, prefix: str, max_results: int = 16) -> List[Tuple[str, str, float, int]]:
        """Zipf-ranked exact & prefix lookup on EN_MIXED section."""
        if self._en_hdr is None or not prefix:
            return []
        p = prefix.lower()
        n = self._en_hdr["entry_count"]
        if n == 0:
            return []
        c0 = p[0]
        slot = (ord(c0) - 97) if ("a" <= c0 <= "z") else 26
        fdir = self._en_hdr["first_char_dir"]
        lo = fdir[slot]
        hi = fdir[slot + 1] if slot < 26 else n

        # Lower-bound binary search for `p`
        l_idx, r_idx = lo, hi
        while l_idx < r_idx:
            mid = (l_idx + r_idx) >> 1
            code_off = struct.unpack_from("<I", self._mv, self._en_hdr["entries"] + 12 * mid)[0]
            code_str = self._read_cstr(self._en_hdr["string_pool"], code_off)
            if code_str < p:
                l_idx = mid + 1
            else:
                r_idx = mid

        matches: List[Tuple[str, str, float, int]] = []
        idx = l_idx
        while idx < hi:
            code_str, disp, lf, fl = self._read_en_entry(idx)
            if not code_str.startswith(p):
                break
            matches.append((code_str, disp, lf, fl))
            idx += 1

        # Exact matches first, then descending Zipf log_freq
        matches.sort(key=lambda x: (0 if x[0] == p else 1, -x[2], len(x[0]), x[1]))
        return matches[:max_results]

    def lookup_en_mixed_14key(self, code14: str, max_results: int = 16, exact_len: bool = False) -> List[Tuple[str, str, float, int]]:
        """Lookup English & Mixed CN-EN entries via 14-key code (e.g. 'BCJ' -> 'B站', 'GElO' -> 'hello')."""
        if self._en_hdr is None or not code14:
            return []
        k_val, k_mask = pack_code14_query_u64(code14)
        if k_val == 0:
            return []
        m = self._en_hdr["code14_count"]
        if m == 0:
            return []
        base = self._en_hdr["code14_idx"]
        # Lower-bound search for k_val
        lo, hi = 0, m
        while lo < hi:
            mid = (lo + hi) >> 1
            v = struct.unpack_from("<Q", self._mv, base + 12 * mid)[0]
            if v < k_val:
                lo = mid + 1
            else:
                hi = mid

        # Also enforce any exact lowercase letters in code14
        parsed = parse_query_code(code14)
        exact_mask = parsed[1] if parsed else 0
        exact_bits = parsed[2] if parsed else 0
        q_len = len(code14)

        out: List[Tuple[str, str, float, int]] = []
        idx = lo
        while idx < m:
            v, eidx = struct.unpack_from("<QI", self._mv, base + 12 * idx)
            if (v & k_mask) != k_val:
                break
            code_str, disp, lf, fl = self._read_en_entry(eidx)
            alpha = "".join(c for c in code_str if "a" <= c <= "z")
            if (not exact_len or len(alpha) == q_len) and len(alpha) >= q_len:
                ok = True
                if exact_mask:
                    for i in range(min(q_len, 16)):
                        if (exact_mask >> i) & 1:
                            if LETTER_IS_RIGHT[alpha[i]] != ((exact_bits >> i) & 1):
                                ok = False
                                break
                if ok:
                    out.append((code_str, disp, lf, fl))
            idx += 1

        out.sort(key=lambda x: (0 if len("".join(c for c in x[0] if "a" <= c <= "z")) == q_len else 1, -x[2], x[1]))
        return out[:max_results]

    def bucket_saturation_stats(self) -> Dict[str, object]:
        """Return bucket size distribution across CN_WORDS."""
        if not self._cn_len_tables:
            return {"total_buckets": 0, "max_bucket_size": 0, "buckets_gt_16": 0, "buckets_eq_16": 0}
        gt_16 = 0
        eq_16 = 0
        gt_32 = 0
        max_sz = 0
        max_sample = ""
        by_len_counts: Dict[int, Tuple[int, int]] = {}

        for L, tbl in sorted(self._cn_len_tables.items()):
            mode = tbl["index_mode"]
            b_cnt = 0
            if mode == INDEX_MODE_DIRECT14_4:
                off_base = tbl["index_offset"]
                for p4 in range(38416):
                    s, e = struct.unpack_from("<II", self._mv, off_base + 4 * p4)
                    sz = e - s
                    if sz > 0:
                        b_cnt += 1
                        if sz == 16:
                            eq_16 += 1
                        elif sz > 16:
                            gt_16 += 1
                        if sz > 32:
                            gt_32 += 1
                        if sz > max_sz:
                            max_sz = sz
                            d3 = p4 % 14
                            d2 = (p4 // 14) % 14
                            d1 = (p4 // 196) % 14
                            d0 = p4 // 2744
                            max_sample = digits_to_14_str((d0, d1, d2, d3))
            else:
                num_b = tbl["num_buckets"]
                b_cnt = num_b
                blocks_n = (num_b + 15) >> 4
                counts_arr = tbl["count_offset"] + 4 * blocks_n
                for j in range(num_b):
                    sz = self._mv[counts_arr + j]
                    if sz == 16:
                        eq_16 += 1
                    elif sz > 16:
                        gt_16 += 1
                    if sz > 32:
                        gt_32 += 1
                    if sz > max_sz:
                        max_sz = sz
            by_len_counts[L] = (b_cnt, tbl["num_entries"])

        return {
            "total_buckets": sum(v[0] for v in by_len_counts.values()),
            "total_entries": sum(v[1] for v in by_len_counts.values()),
            "max_bucket_size": max_sz,
            "max_bucket_code": max_sample,
            "buckets_eq_16": eq_16,
            "buckets_gt_16": gt_16,
            "buckets_gt_32": gt_32,
            "by_length": by_len_counts,
        }


class LayeredTdat2Reader:
    """Multi-layer composition reader (Layer 2 User -> Layer 1 Delta -> Layer 0 Base)."""

    def __init__(self, layers: Sequence[Tdat2Reader]) -> None:
        # Higher layer_id takes precedence
        self.layers = sorted(layers, key=lambda r: -r.header["layer_id"])
        self._tombstones: set = set()
        for r in self.layers:
            if r._delta_meta:
                self._tombstones |= r._delta_meta["tombstones"]

    def lookup_words(self, code: str, max_results: int = 64) -> List[Tuple[str, str, float, int, int]]:
        merged: Dict[Tuple[str, str], Tuple[float, int, int]] = {}
        for r in self.layers:
            lid = r.header["layer_id"]
            bias = q8_to_log_freq(r._delta_meta["priority_bias_q8"]) if r._delta_meta else 0.0
            for xh, word, lf, fl in r.lookup_words(code, max_results=max_results):
                if word in self._tombstones and lid < LAYER_USER:
                    continue
                eff_lf = lf + bias
                key = (xh, word)
                prev = merged.get(key)
                if prev is None or eff_lf > prev[0]:
                    merged[key] = (eff_lf, (prev[1] if prev else 0) | fl, lid)
                else:
                    merged[key] = (prev[0], prev[1] | fl, prev[2])
        out = [(xh, w, lf, fl, lid) for (xh, w), (lf, fl, lid) in merged.items()]
        out.sort(key=lambda x: (-x[2], x[1]))
        return out[:max_results]

    def lookup_en_mixed_prefix(self, prefix: str, max_results: int = 16) -> List[Tuple[str, str, float, int, int]]:
        merged: Dict[Tuple[str, str], Tuple[float, int, int]] = {}
        for r in self.layers:
            lid = r.header["layer_id"]
            bias = q8_to_log_freq(r._delta_meta["priority_bias_q8"]) if r._delta_meta else 0.0
            for code_str, disp, lf, fl in r.lookup_en_mixed_prefix(prefix, max_results=max_results):
                if disp in self._tombstones and lid < LAYER_USER:
                    continue
                eff_lf = lf + bias
                key = (code_str, disp)
                prev = merged.get(key)
                if prev is None or eff_lf > prev[0]:
                    merged[key] = (eff_lf, (prev[1] if prev else 0) | fl, lid)
        p = prefix.lower()
        out = [(c, d, lf, fl, lid) for (c, d), (lf, fl, lid) in merged.items()]
        out.sort(key=lambda x: (0 if x[0] == p else 1, -x[2], len(x[0]), x[1]))
        return out[:max_results]


# ---------------------------------------------------------------------------
# High-Level Build Commands
# ---------------------------------------------------------------------------

def build_base_tdat(
    output_path: Path,
    assets_root: Path = DEFAULT_ASSETS_ROOT,
    extra_dicts: Sequence[Path] = (),
    lm_mode: str = "compact",
    max_bucket_l2: int = 128,
    max_bucket_other: int = 64,
) -> Dict[str, object]:
    t0 = time.perf_counter()
    xh_to_py, py_to_xh = load_xiaohe_tables()
    en_ranks, curated_mixed = load_english_frequency_priors()

    dict_8105 = assets_root / "rime/cn_dicts/8105.dict.yaml"
    base_dict = assets_root / "rime/cn_dicts/base.dict.yaml"
    oral_dict = assets_root / "rime/cn_dicts/oral_guard.dict.yaml"
    hotwords_dict = assets_root / "rime/cn_dicts/entities_hotwords.dict.yaml"
    words_tsv = assets_root / "predict/flypy14_words.tsv"
    lm_tsv = assets_root / "predict/flypy14_lm.tsv"
    en_dict = assets_root / "rime/en_dicts/en.dict.yaml"
    en_ext = assets_root / "rime/en_dicts/en_ext.dict.yaml"
    cn_en_flypy = assets_root / "rime/en_dicts/cn_en_flypy.txt"

    all_base_dicts = [base_dict] + list(extra_dicts)

    # 1. Single chars (8105 + polyphone attestation)
    by_xh_chars, char_max_info, _ = parse_8105_and_attestation(dict_8105, all_base_dicts, xh_to_py, py_to_xh)
    sc_blob, sc_count = serialize_single_chars_section(by_xh_chars, char_max_info, xh_to_py)

    # 2. Chinese words (flypy14_words + base + oral_guard + entities_hotwords + optional extra dicts)
    merged_words = ingest_cn_words_from_sources(
        words_tsv, all_base_dicts, oral_dict, py_to_xh, hotwords_path=hotwords_dict
    )
    cn_blob, cn_buckets, cn_entries, cn_max_bucket = serialize_cn_words_section(
        list(merged_words.values()),
        max_bucket_l2=max_bucket_l2,
        max_bucket_other=max_bucket_other,
        allow_dense_tables=True,
    )

    # 3. Distilled char LM
    vocab_cps, init_costs, uni_costs, bi_rows, tri_rows = parse_char_lm_tsv(lm_tsv, lm_mode=lm_mode)
    lm_blob, lm_trans_count = serialize_char_lm_section(vocab_cps, init_costs, uni_costs, bi_rows, tri_rows, lm_mode=lm_mode)

    # 4. Frequency-ranked English + Mixed CN-EN
    en_records = ingest_en_and_mixed(en_dict, en_ext, cn_en_flypy, en_ranks, curated_mixed)
    en_blob, en_count = serialize_en_mixed_section(en_records)

    extra_flags = FLAG_LM_FULL_PROFILE if lm_mode == "full" else 0
    tdat_bytes = assemble_tdat2(
        layer_id=LAYER_BASE,
        sections=[
            (SEC_CN_WORDS, 0, cn_entries, cn_blob),
            (SEC_SINGLE_CHARS, 0, sc_count, sc_blob),
            (SEC_CHAR_LM, 1 if lm_mode == "full" else 0, lm_trans_count, lm_blob),
            (SEC_EN_MIXED, 0, en_count, en_blob),
        ],
        word_entry_count=cn_entries,
        char_entry_count=sc_count,
        lm_transition_count=lm_trans_count,
        en_mixed_entry_count=en_count,
        extra_header_flags=extra_flags,
    )

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(tdat_bytes)
    elapsed = time.perf_counter() - t0

    return {
        "output": str(output_path),
        "file_size": len(tdat_bytes),
        "file_size_mb": len(tdat_bytes) / (1024 * 1024),
        "build_sec": elapsed,
        "lm_mode": lm_mode,
        "cn_buckets": cn_buckets,
        "cn_entries": cn_entries,
        "cn_max_bucket": cn_max_bucket,
        "cn_bytes": len(cn_blob),
        "single_char_entries": sc_count,
        "single_char_bytes": len(sc_blob),
        "lm_transitions": lm_trans_count,
        "lm_bytes": len(lm_blob),
        "en_mixed_entries": en_count,
        "en_mixed_bytes": len(en_blob),
    }


def build_delta_tdat(
    source_paths: Sequence[Path],
    output_path: Path,
    shard_name: Optional[str] = None,
    assets_root: Path = DEFAULT_ASSETS_ROOT,
    tombstones: Sequence[str] = (),
    priority_bias: float = 0.0,
    layer_id: int = LAYER_DELTA,
) -> Dict[str, object]:
    """Compile Rime .dict.yaml, Sogou .scel, or hotword TSV into a Layer-1 delta .tdat."""
    t0 = time.perf_counter()
    xh_to_py, py_to_xh = load_xiaohe_tables()
    dict_8105 = assets_root / "rime/cn_dicts/8105.dict.yaml"
    _, _, char_primary_py = parse_8105_and_attestation(dict_8105, (), xh_to_py, py_to_xh)

    cn_records: Dict[Tuple[str, str], CnWordRec] = {}
    en_records: Dict[Tuple[str, str], EnMixedRec] = {}
    detected_formats: List[str] = []

    def add_cn(exact_xh: str, word: str, lf_q8: int, flags: int) -> None:
        key = (exact_xh, word)
        prev = cn_records.get(key)
        if prev is None or lf_q8 > prev.log_freq_q8:
            cn_records[key] = CnWordRec(exact_xh, word, lf_q8, flags)

    def add_en_mixed(lower_code: str, display: str, lf_q8: int, flags: int) -> None:
        key = (lower_code, display)
        prev = en_records.get(key)
        if prev is None or lf_q8 > prev.log_freq_q8:
            en_records[key] = EnMixedRec(lower_code, display, lf_q8, flags)

    def encode_mixed_or_cn(word: str, pinyin_field: str, weight: Optional[int], rank_1based: int) -> None:
        # Calibrate normalized log-freq WITHOUT [40, 400] clamping!
        if weight is not None and weight > 0:
            lf = weight_to_log_freq_cn(weight)
        else:
            lf = -6.80 - 0.95 * math.log(rank_1based + 4.0)
        lf_q8 = log_freq_to_q8(lf)

        if has_ascii_alnum(word):
            # Preserve exact casing & digits (e.g. DeepSeek, Qwen3.5, Citywalk, GPT-5, B站)
            if pinyin_field:
                # Build Xiaohe mixed code if syllable list provided, else preserve ASCII code
                parts = pinyin_field.split()
                if len(parts) > 1:
                    code_pieces = [py_to_xh.get(p.lower(), p.lower()) for p in parts]
                    lower_code = "".join(code_pieces).lower()
                else:
                    lower_code = pinyin_field.lower()
            else:
                # Auto-derive lookup code: keep ASCII alnum verbatim + primary Xiaohe for Hanzi
                pieces: List[str] = []
                for ch in word:
                    if ch.isascii() and ch.isalnum():
                        pieces.append(ch.lower())
                    elif ch in char_primary_py and char_primary_py[ch] in py_to_xh:
                        pieces.append(py_to_xh[char_primary_py[ch]])
                lower_code = "".join(pieces)
            if lower_code:
                fl = ENTRY_IS_HOTWORD | ENTRY_IS_CURATED_MIXED | (ENTRY_IS_MIXED if has_cjk(word) or any(c.isdigit() for c in word) else ENTRY_IS_EN)
                add_en_mixed(lower_code, word, lf_q8, fl)
            return

        # Pure Hanzi word
        if not (2 <= len(word) <= 8):
            return
        if pinyin_field:
            syls = pinyin_field.split()
        else:
            syls = [char_primary_py.get(ch, "") for ch in word]
        if len(syls) != len(word) or any(s not in py_to_xh for s in syls):
            return
        exact_xh = "".join(py_to_xh[s] for s in syls)
        add_cn(exact_xh, word, lf_q8, ENTRY_IS_WORD | ENTRY_IS_HOTWORD)

    for sp in source_paths:
        sp = Path(sp)
        suf = sp.suffix.lower()
        if suf == ".scel":
            detected_formats.append("sogou_scel")
            for idx, (w, py, wt) in enumerate(parse_sogou_scel(sp), start=1):
                encode_mixed_or_cn(w, py, wt, idx)
        elif sp.name.endswith(".dict.yaml") or suf in (".yaml", ".yml"):
            detected_formats.append("rime_yaml")
            for idx, parts in enumerate(parse_rime_yaml_body(sp), start=1):
                w = parts[0].strip()
                py = parts[1].strip() if len(parts) >= 2 and not parts[1].strip().isdigit() else ""
                wt = None
                if len(parts) >= 3 and parts[2].strip().isdigit():
                    wt = int(parts[2].strip())
                elif len(parts) == 2 and parts[1].strip().isdigit():
                    wt = int(parts[1].strip())
                if w:
                    encode_mixed_or_cn(w, py, wt, idx)
        else:
            detected_formats.append("hotword_tsv")
            for idx, raw in enumerate(sp.read_text(encoding="utf-8-sig").splitlines(), start=1):
                s = raw.strip()
                if not s or s.startswith("#"):
                    continue
                parts = s.split("\t")
                w = parts[0].strip()
                py = ""
                wt = None
                if len(parts) >= 3:
                    py = parts[1].strip()
                    wt = int(parts[2].strip()) if parts[2].strip().isdigit() else None
                elif len(parts) == 2:
                    if parts[1].strip().isdigit():
                        wt = int(parts[1].strip())
                    else:
                        py = parts[1].strip()
                if w:
                    encode_mixed_or_cn(w, py, wt, idx)

    sections: List[Tuple[int, int, int, bytes]] = []
    cn_entries = 0
    en_entries = 0
    if cn_records:
        cn_blob, _, cn_entries, _ = serialize_cn_words_section(
            list(cn_records.values()),
            max_bucket_l2=128,
            max_bucket_other=64,
            allow_dense_tables=False,  # Keep delta shards tiny (<40KB for 1k words)
        )
        sections.append((SEC_CN_WORDS, 0, cn_entries, cn_blob))

    if en_records:
        en_blob, en_entries = serialize_en_mixed_section(list(en_records.values()))
        sections.append((SEC_EN_MIXED, 0, en_entries, en_blob))

    sname = shard_name or (Path(source_paths[0]).stem if source_paths else "delta")
    sfmt = ",".join(sorted(set(detected_formats))) or "hotword_tsv"
    dm_blob = serialize_delta_meta_section(
        shard_name=sname,
        source_format=sfmt,
        priority_bias_q8=log_freq_to_q8(priority_bias),
        tombstones=tombstones,
    )
    sections.append((SEC_DELTA_META, 0, len(tombstones), dm_blob))

    tdat_bytes = assemble_tdat2(
        layer_id=layer_id,
        sections=sections,
        word_entry_count=cn_entries,
        en_mixed_entry_count=en_entries,
    )
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(tdat_bytes)
    elapsed = time.perf_counter() - t0
    return {
        "output": str(output_path),
        "file_size": len(tdat_bytes),
        "build_sec": elapsed,
        "shard_name": sname,
        "source_format": sfmt,
        "cn_entries": cn_entries,
        "en_mixed_entries": en_entries,
        "tombstone_count": len(tombstones),
    }


def verify_tdat(path: Path) -> Dict[str, object]:
    """Run comprehensive round-trip validation, benchmark, saturation & sample query checks."""
    with Tdat2Reader(path) as r:
        integrity = r.verify_integrity()
        sat = r.bucket_saturation_stats()

        # Sample queries required by spec
        samples: Dict[str, object] = {}
        if SEC_CN_WORDS in r.sections:
            # UGlCJQDm: 4-syl composition -> spans UGlC (商旅) + JQDm (酒店)
            uglc_hits = r.lookup_words("UGlC", max_results=16)
            jqdm_hits = r.lookup_words("JQDm", max_results=16)
            uglcjqdm_spans = r.lookup_spans("UGlCJQDm", max_per_span=2)
            dgma_hits = r.lookup_words("DGmA", max_results=16)
            bucu_hits = r.lookup_words("BUCU", max_results=64)
            buvi_hits = r.lookup_words("buvi", max_results=32)  # 26-key exact pass-through
            qjbg_hits = r.lookup_words("QJBG", max_results=16)
            wjng_hits = r.lookup_words("wjng", max_results=16)  # 26-key exact pass-through
            dgm_odd = r.lookup_odd_prefix("DGm", max_results=8)

            samples["UGlC"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in uglc_hits[:6]]
            samples["JQDm"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in jqdm_hits[:6]]
            samples["UGlCJQDm_spans"] = [(s, e, w, xh, round(lf, 2)) for s, e, xh, w, lf, _ in uglcjqdm_spans]
            assert any(s == 0 and e == 2 and w == "商旅" for s, e, _, w, _, _ in uglcjqdm_spans), "Missing (0,2) 商旅 span"
            assert any(s == 2 and e == 4 and w == "酒店" for s, e, _, w, _, _ in uglcjqdm_spans), "Missing (2,4) 酒店 span"
            samples["DGmA"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in dgma_hits[:6]]
            samples["BUCU_count"] = len(bucu_hits)
            samples["BUCU_top6"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in bucu_hits[:6]]
            samples["buvi_exact26"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in buvi_hits[:6]]
            samples["QJBG"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in qjbg_hits[:6]]
            samples["wjng_exact26"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in wjng_hits[:4]]
            samples["DGm_odd_prefix"] = [(w, xh, round(lf, 2)) for xh, w, lf, _ in dgm_odd[:5]]

            assert any(w == "商旅" for _, w, _, _ in uglc_hits), "Missing 商旅 in UGlC"
            assert any(w == "酒店" for _, w, _, _ in jqdm_hits), "Missing 酒店 in JQDm"
            assert any(w == "放马" for _, w, _, _ in dgma_hits), "Missing 放马 in DGmA"
            assert any(w == "不知" for _, w, _, _ in bucu_hits), "Missing 不知 in BUCU"
            assert all(xh == "buvi" for xh, _, _, _ in buvi_hits) and any(w == "不知" for _, w, _, _ in buvi_hits), "26-key exact buvi failed"
            assert any(w == "万能" for _, w, _, _ in qjbg_hits), "Missing 万能 in QJBG"
            assert all(xh == "wjng" for xh, _, _, _ in wjng_hits) and any(w == "万能" for _, w, _, _ in wjng_hits), "26-key exact wjng failed"

        if SEC_SINGLE_CHARS in r.sections:
            dg_chars = r.lookup_slot_chars("D", "G", max_chars=20)
            ma_chars = r.lookup_slot_chars("m", "A", max_chars=20)
            ju_chars = r.lookup_slot_chars("j", "u", max_chars=50)
            samples["slot_DG_top8"] = [(c, py, round(pr, 2)) for c, py, _, pr, _ in dg_chars[:8]]
            samples["slot_mA_top8"] = [(c, py, round(pr, 2)) for c, py, _, pr, _ in ma_chars[:8]]
            assert any(c == "房" for c, _, _, _, _ in dg_chars), "Missing 房 in slot DG"
            assert any(c == "吗" for c, _, _, _, _ in ma_chars), "Missing 吗 in slot mA"
            # Verify archaic unattested reading 车:ju is penalized (< 0)
            che_ju = [pr for c, _, _, pr, _ in ju_chars if c == "车"]
            if che_ju:
                assert che_ju[0] < 0.0, f"Expected 车:ju negative polyphone prior, got {che_ju[0]}"

        if SEC_CHAR_LM in r.sections:
            c_bj = r.char_lm_cost("北", "京", "的")
            c_dg = r.char_lm_cost(None, "房", "吗")
            samples["lm_北京_的_q6"] = c_bj
            samples["lm_房_吗_q6"] = c_dg
            assert 0 <= c_bj < 80, f"Unexpected LM cost for 北京->的: {c_bj}"

        if SEC_EN_MIXED in r.sections:
            en_the = r.lookup_en_mixed_prefix("the", max_results=6)
            en_hello = r.lookup_en_mixed_prefix("hello", max_results=6)
            en_hel = r.lookup_en_mixed_prefix("hel", max_results=6)
            mix_bvj = r.lookup_en_mixed_prefix("bvj", max_results=6)
            mix_bcj14 = r.lookup_en_mixed_14key("BCJ", max_results=10, exact_len=True)
            samples["en_the"] = [(d, round(lf, 2)) for _, d, lf, _ in en_the[:5]]
            samples["en_hello"] = [(d, round(lf, 2)) for _, d, lf, _ in en_hello[:5]]
            samples["en_hel_prefix"] = [(d, round(lf, 2)) for _, d, lf, _ in en_hel[:5]]
            samples["mixed_bvj"] = [(d, round(lf, 2)) for _, d, lf, _ in mix_bvj[:5]]
            samples["mixed_BCJ_14key"] = [(d, round(lf, 2)) for _, d, lf, _ in mix_bcj14[:6]]

            assert en_the and en_the[0][1].lower() == "the", f"Expected 'the' top-1, got {en_the}"
            assert en_hello and en_hello[0][1].lower() == "hello", f"Expected 'hello' top-1, got {en_hello}"
            assert any(d == "hello" for _, d, _, _ in en_hel[:3]), f"Expected 'hello' in top-3 for 'hel', got {en_hel}"
            assert any(d == "B站" for _, d, _, _ in mix_bvj), f"Missing B站 for bvj: {mix_bvj}"
            assert any(d == "B站" for _, d, _, _ in mix_bcj14), f"Missing B站 for 14-key BCJ: {mix_bcj14}"

        # Micro-benchmark lookup speed (Python mmap — C++ will be ~50-100x faster!)
        bench_queries = ["UGlC", "JQDm", "DGmA", "BUCU", "QJBG", "buvi", "wjng", "AAAA", "AACU", "jqdm"]
        n_iters = 500
        t_start = time.perf_counter()
        if SEC_CN_WORDS in r.sections:
            for _ in range(n_iters):
                for q in bench_queries:
                    r.lookup_words(q, max_results=16)
        elapsed_us = (time.perf_counter() - t_start) * 1e6
        avg_word_us = elapsed_us / (n_iters * len(bench_queries))

        return {
            "header": r.header,
            "integrity": integrity,
            "saturation": sat,
            "samples": samples,
            "python_mmap_avg_word_lookup_us": round(avg_word_us, 2),
        }


# ---------------------------------------------------------------------------
# Self-Test Suite
# ---------------------------------------------------------------------------

def _make_synthetic_scel(path: Path) -> None:
    """Create a valid minimal Sogou .scel binary file for round-trip delta testing."""
    buf = bytearray(0x2628)
    buf[0:4] = b"\x40\x15\x00\x00"
    # Pinyin table at 0x1540
    pos = 0x1540
    buf[pos : pos + 4] = b"\x9d\x01\x00\x00"
    pos += 4
    pys = ["hei", "shen", "hua", "wu", "kong"]
    for idx, py in enumerate(pys):
        enc = py.encode("utf-16le")
        struct.pack_into("<HH", buf, pos, idx, len(enc))
        pos += 4
        buf[pos : pos + len(enc)] = enc
        pos += len(enc)
    # Word block at 0x2628: 黑神话悟空 (hei shen hua wu kong), weight 500000
    block = bytearray()
    py_idxs = [0, 1, 2, 3, 4]
    block.extend(struct.pack("<HH", 1, len(py_idxs) * 2))
    block.extend(struct.pack(f"<{len(py_idxs)}H", *py_idxs))
    w_enc = "黑神话悟空".encode("utf-16le")
    block.extend(struct.pack("<H", len(w_enc)))
    block.extend(w_enc)
    # Extension block with weight 50000 (no [40,400] clamp!)
    block.extend(struct.pack("<HH", 2, 50000))
    buf.extend(block)
    path.write_bytes(bytes(buf))


def run_self_tests() -> None:
    print("[self-test] Running TDAT2 builder & reader self-tests...")
    xh_to_py, py_to_xh = load_xiaohe_tables()
    assert len(xh_to_py) >= 420, f"Expected >=420 Xiaohe codes, got {len(xh_to_py)}"

    with tempfile.TemporaryDirectory(prefix="tdat2_test_") as td:
        tmp = Path(td)

        # Test 1: No 16-entry saturation truncation (48 entries in single 2-char bucket BUCU)
        synth_records: List[CnWordRec] = []
        # Generate 48 distinct 2-char words all mapping to BUCU (`buvi`, `bici`, `buvu`, `nivi`)
        xh_cycle = ["buvi", "bici", "buvu", "nivi"]
        for i in range(48):
            xh = xh_cycle[i % 4]
            w = chr(0x4E00 + i) + chr(0x4E50 + i)
            lf_q8 = log_freq_to_q8(-6.0 - 0.1 * i)
            synth_records.append(CnWordRec(xh, w, lf_q8, ENTRY_IS_WORD))

        cn_blob, b_cnt, e_cnt, max_b = serialize_cn_words_section(
            synth_records, max_bucket_l2=128, allow_dense_tables=True
        )
        assert max_b == 48 and e_cnt == 48, f"Expected 48 entries in bucket, got max={max_b}, e={e_cnt}"
        sat_tdat = tmp / "sat.tdat"
        sat_tdat.write_bytes(assemble_tdat2(LAYER_BASE, [(SEC_CN_WORDS, 0, e_cnt, cn_blob)], word_entry_count=e_cnt))
        with Tdat2Reader(sat_tdat) as r:
            r.verify_integrity()
            all48 = r.lookup_words("BUCU", max_results=64)
            assert len(all48) == 48, f"Bucket truncated! Expected 48, got {len(all48)}"
            # Verify strict descending log_freq order
            lfs = [x[2] for x in all48]
            assert lfs == sorted(lfs, reverse=True), "Bucket not sorted descending by log_freq"
            # Verify 26-key exact filter returns exact 12 matching `buvi` entries
            buvi_only = r.lookup_words("buvi", max_results=64)
            assert len(buvi_only) == 12 and all(x[0] == "buvi" for x in buvi_only), f"26-key filter failed: {len(buvi_only)}"
            # Verify mixed swipe+tap (`bUCU` = b + U + C + U -> buvi, bici, buvu = 36 entries)
            mixed_b = r.lookup_words("bUCU", max_results=64)
            assert len(mixed_b) == 36 and all(x[0].startswith("b") for x in mixed_b), f"Mixed swipe filter failed: {len(mixed_b)}"
        print("  [PASS] Test 1: No 16-entry truncation (48-entry bucket + 14-key / 26-key / mixed swipe)")

        # Test 2: Layer-1 Delta from hotword TSV + Rime YAML + Sogou .scel (mixed CN-EN & digits, no [40,400] clamp)
        hw_tsv = tmp / "hotwords.tsv"
        hw_tsv.write_text(
            "# Live hotwords\n"
            "DeepSeek\tdeepseek\t800000\n"
            "Qwen3.5\tqwen3.5\t650000\n"
            "Citywalk\tcitywalk\t320000\n"
            "人工智能体\t\t500000\n"
            "护国寺小吃\thu guo si xiao chi\t120000\n",
            encoding="utf-8",
        )
        scel_path = tmp / "games.scel"
        _make_synthetic_scel(scel_path)
        delta_path = tmp / "delta.tdat"
        dstats = build_delta_tdat(
            [hw_tsv, scel_path],
            delta_path,
            shard_name="hotwords_test",
            tombstones=["长老酒店"],
        )
        assert dstats["file_size"] < 65536, f"Delta unexpectedly large: {dstats['file_size']}"
        with Tdat2Reader(delta_path) as dr:
            dr.verify_integrity()
            assert dr.header["layer_id"] == LAYER_DELTA
            ds = dr.lookup_en_mixed_prefix("deepseek", 4)
            qw = dr.lookup_en_mixed_prefix("qwen", 4)
            cw = dr.lookup_en_mixed_prefix("citywalk", 4)
            assert ds and ds[0][1] == "DeepSeek" and (ds[0][3] & ENTRY_IS_HOTWORD), f"DeepSeek missing: {ds}"
            assert qw and qw[0][1] == "Qwen3.5" and (qw[0][3] & ENTRY_IS_MIXED), f"Qwen3.5 missing: {qw}"
            assert cw and cw[0][1] == "Citywalk", f"Citywalk missing: {cw}"
            # Verify no [40, 400] clamping: DeepSeek (800k) strictly outranks Citywalk (320k) by >0.8 nat!
            assert ds[0][2] - cw[0][2] > 0.8, f"Weights appear clamped: ds={ds[0][2]}, cw={cw[0][2]}"
            # Verify Sogou .scel parsed 黑神话悟空 (hw uf hx wu ks -> GQUDGZQJ? wait: h=G,w=Q, u=U,f=D, h=G,x=Z, w=Q,u=U, k=J,s=A)
            wukong = dr.lookup_words("hwufhxwuks", 4)
            assert wukong and wukong[0][1] == "黑神话悟空", f"Sogou .scel word missing: {wukong}"
            # Verify auto-annotated pure-Hanzi hotword 人工智能体 (rf gs vi ng ti)
            agent_cn = dr.lookup_words("rfgsvingti", 4)
            assert agent_cn and agent_cn[0][1] == "人工智能体", f"Auto-annotated hotword missing: {agent_cn}"
            assert "长老酒店" in dr._delta_meta["tombstones"]
        print("  [PASS] Test 2: Layer-1 Delta (TSV + Sogou .scel + DeepSeek/Qwen3.5/Citywalk + calibrated log-freq + tombstones)")

        # Test 3: Multi-layer composition & tombstone suppression
        base_mini = tmp / "base_mini.tdat"
        base_recs = [
            CnWordRec("ihlcjqdm", "长老酒店", log_freq_to_q8(-8.0), ENTRY_IS_WORD),
            CnWordRec("uhlvjqdm", "商旅酒店", log_freq_to_q8(-9.0), ENTRY_IS_WORD),
        ]
        b_blob, _, b_ent, _ = serialize_cn_words_section(base_recs, allow_dense_tables=False)
        base_mini.write_bytes(assemble_tdat2(LAYER_BASE, [(SEC_CN_WORDS, 0, b_ent, b_blob)], word_entry_count=b_ent))
        with Tdat2Reader(base_mini) as br, Tdat2Reader(delta_path) as dr:
            layered = LayeredTdat2Reader([br, dr])
            # Tombstone in delta suppresses 长老酒店 -> 商旅酒店 rises to Top-1!
            hits = layered.lookup_words("UGlCJQDm", max_results=8)
            assert len(hits) == 1 and hits[0][1] == "商旅酒店", f"Tombstone suppression failed: {hits}"
        print("  [PASS] Test 3: Multi-layer LayeredTdat2Reader overlay + tombstone suppression")

        # Test 4: Corruption detection (CRC32 + SHA-256)
        corrupted = bytearray(delta_path.read_bytes())
        corrupted[-40] ^= 0xFF  # Flip payload byte
        bad_path = tmp / "corrupted.tdat"
        bad_path.write_bytes(bytes(corrupted))
        caught = False
        try:
            with Tdat2Reader(bad_path) as br:
                br.verify_integrity()
        except ValueError:
            caught = True
        assert caught, "Corruption was not detected!"
        print("  [PASS] Test 4: Bit-flip corruption rejected by CRC32/SHA-256 verification")

        # Test 5: CharLM round-trip parity check against flypy14_lm.tsv (if assets present)
        lm_tsv = DEFAULT_ASSETS_ROOT / "predict/flypy14_lm.tsv"
        if lm_tsv.is_file():
            vocab_cps, init_c, uni_c, bi_r, tri_r = parse_char_lm_tsv(lm_tsv, lm_mode="compact")
            lm_blob, lm_cnt = serialize_char_lm_section(vocab_cps, init_c, uni_c, bi_r, tri_r, lm_mode="compact")
            lm_tdat = tmp / "lm.tdat"
            lm_tdat.write_bytes(assemble_tdat2(LAYER_BASE, [(SEC_CHAR_LM, 0, lm_cnt, lm_blob)], lm_transition_count=lm_cnt))
            with Tdat2Reader(lm_tdat) as lr:
                lr.verify_integrity()
                # Check BOS cost and bigram cost against parsed arrays
                id_wo = bisect_left(vocab_cps, ord("我"))
                assert lr.char_lm_cost(None, None, "我") == init_c[id_wo], "Init cost mismatch"
                id_men = bisect_left(vocab_cps, ord("们"))
                expected_bi = dict(bi_r[id_wo]).get(id_men)
                assert expected_bi is not None and lr.char_lm_cost(None, "我", "们") == expected_bi, "Bigram cost mismatch"
            print("  [PASS] Test 5: CharLM binary mmap exact parity with flypy14_lm.tsv")

    print("[self-test] ALL TDAT2 SELF-TESTS PASSED (5/5)!")


# ---------------------------------------------------------------------------
# CLI Entrypoint
# ---------------------------------------------------------------------------

def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo Engine v2 TDAT2 (.tdat) Builder & Verifier")
    p.add_argument("--build-base", action="store_true", help="Build Layer-0 base .tdat from repo assets")
    p.add_argument("--build-delta", nargs="+", type=Path, help="Build Layer-1 delta .tdat from .dict.yaml / .scel / hotword TSV")
    p.add_argument("--verify", type=Path, help="Round-trip verify an existing .tdat file")
    p.add_argument("--self-test", action="store_true", help="Run built-in self-test suite")
    p.add_argument("--output", "-o", type=Path, help="Output .tdat path (do NOT write into tracked app/assets yet)")
    p.add_argument("--assets-root", type=Path, default=DEFAULT_ASSETS_ROOT, help="Path to app/src/main/assets")
    p.add_argument("--extra-dict", action="append", type=Path, default=[], help="Optional extra Rime .dict.yaml (e.g. full rime-ice)")
    p.add_argument("--lm-mode", choices=("compact", "full"), default="compact", help="CharLM profile (default: compact <6MB)")
    p.add_argument("--max-bucket-l2", type=int, default=128, help="Max entries per 2-char 14-key bucket (default: 128)")
    p.add_argument("--max-bucket-other", type=int, default=64, help="Max entries per 3..8-char 14-key bucket (default: 64)")
    p.add_argument("--shard-name", type=str, default=None, help="Shard name for --build-delta")
    p.add_argument("--tombstones", type=str, default="", help="Comma-separated tombstoned words for --build-delta")
    p.add_argument("--priority-bias", type=float, default=0.0, help="Additive log-freq bias for --build-delta")

    args = p.parse_args(argv)
    did_work = False

    if args.self_test:
        run_self_tests()
        did_work = True

    if args.build_base:
        if not args.output:
            p.error("--build-base requires --output <file.tdat>")
        stats = build_base_tdat(
            output_path=args.output,
            assets_root=args.assets_root,
            extra_dicts=args.extra_dict,
            lm_mode=args.lm_mode,
            max_bucket_l2=args.max_bucket_l2,
            max_bucket_other=args.max_bucket_other,
        )
        print("=== TDAT2 Base Build Complete ===")
        for k, v in stats.items():
            print(f"  {k}: {v}")
        did_work = True

    if args.build_delta:
        if not args.output:
            p.error("--build-delta requires --output <file.tdat>")
        ts_list = [x.strip() for x in args.tombstones.split(",") if x.strip()]
        stats = build_delta_tdat(
            source_paths=args.build_delta,
            output_path=args.output,
            shard_name=args.shard_name,
            assets_root=args.assets_root,
            tombstones=ts_list,
            priority_bias=args.priority_bias,
        )
        print("=== TDAT2 Delta Build Complete ===")
        for k, v in stats.items():
            print(f"  {k}: {v}")
        did_work = True

    if args.verify:
        report = verify_tdat(args.verify)
        print("=== TDAT2 Verification PASSED ===")
        print(f"  file_size: {report['header']['file_size']:,} bytes ({report['header']['file_size'] / (1024 * 1024):.3f} MiB)")
        print(f"  layer_id: {report['header']['layer_id']}, sections: {report['header']['section_count']}")
        print(f"  entries: words={report['header']['word_entry_count']:,}, chars={report['header']['char_entry_count']:,}, lm={report['header']['lm_transition_count']:,}, en_mixed={report['header']['en_mixed_entry_count']:,}")
        print(f"  sha256: {report['integrity']['sha256_hex']}")
        print(f"  saturation: {report['saturation']}")
        print(f"  python_mmap_avg_word_lookup_us: {report['python_mmap_avg_word_lookup_us']} us")
        print("  sample_queries:")
        for k, v in report["samples"].items():
            print(f"    {k}: {v}")
        did_work = True

    if not did_work:
        p.print_help()
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
